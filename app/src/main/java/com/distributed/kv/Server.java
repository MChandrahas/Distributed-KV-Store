package com.distributed.kv;

import com.distributed.kv.KVStoreProto.AppendRequest;
import com.distributed.kv.KVStoreProto.AppendResponse;
import com.distributed.kv.KVStoreProto.GetRequest;
import com.distributed.kv.KVStoreProto.GetResponse;
import com.distributed.kv.KVStoreProto.PutRequest;
import com.distributed.kv.KVStoreProto.PutResponse;
import com.distributed.kv.KVStoreProto.VoteRequest;
import com.distributed.kv.KVStoreProto.VoteResponse;
import com.sun.net.httpserver.HttpServer;
import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

/**
 * Runs one node: gRPC on port 9090 (clients and peers) and a JSON status page on port 8080.
 *
 * Environment: HOSTNAME is this node's name. PEERS lists every node in the cluster, this one
 * included, as host:port,host:port. All nodes get the same PEERS.
 */
public class Server {
    private static final int GRPC_PORT = 9090;
    private static final int STATUS_PORT = 8080;
    private static final int ELECTION_MILLIS = 1000;
    private static final int REQUEST_MILLIS = 5000;
    private static final int MAX_KEY_BYTES = 1024;
    private static final int MAX_VALUE_BYTES = 1 << 20;

    public static void main(String[] args) throws Exception {
        String hostname = System.getenv().getOrDefault("HOSTNAME", "localhost");
        List<String> peers = new ArrayList<>();
        String self = splitPeers(hostname, System.getenv().getOrDefault("PEERS", ""), peers);

        RaftNode raft = new RaftNode(self, peers, Path.of("kv-data"), new GrpcTransport(peers),
                ELECTION_MILLIS, REQUEST_MILLIS);
        io.grpc.Server grpc = NettyServerBuilder.forPort(GRPC_PORT)
                .permitKeepAliveTime(1, TimeUnit.SECONDS)
                .addService(new KVService(raft))
                .build().start();
        HttpServer http = startStatusPage(raft);
        System.out.println("Server " + self + " started, cluster of " + (peers.size() + 1));

        Runtime.getRuntime().addShutdownHook(new Thread(raft::close));
        raft.awaitStopped(); // Returns on shutdown, or if the disk failed
        grpc.shutdownNow();
        http.stop(0);
        System.exit(1); // Ignored during a normal shutdown, which has already set the exit code
    }

    /** Puts the other nodes into others and returns this node's own address. */
    static String splitPeers(String hostname, String all, List<String> others) {
        if (all.isBlank()) return hostname + ":" + GRPC_PORT; // Cluster of one
        String self = null;
        for (String address : all.split(",")) {
            String a = address.trim();
            // Kubernetes pods are "kv-0" to themselves and "kv-0.kv:9090" to others.
            if (a.split("[.:]")[0].equals(hostname)) self = a;
            else others.add(a);
        }
        // Counting ourselves as a fourth node would change what a majority is.
        if (self == null) throw new IllegalArgumentException("PEERS=" + all + " does not include " + hostname);
        return self;
    }

    private static HttpServer startStatusPage(RaftNode raft) throws Exception {
        HttpServer http = HttpServer.create(new InetSocketAddress(STATUS_PORT), 0);
        http.createContext("/status", exchange -> {
            RaftNode.Status s = raft.status();
            byte[] body = String.format(Locale.ROOT,
                    "{\"leader\":%b,\"leaderId\":\"%s\",\"term\":%d,\"commitIndex\":%d,\"lastLogIndex\":%d,"
                            + "\"writes\":%d,\"writeSeconds\":%.6f}%n",
                    s.leader(), s.leaderId(), s.term(), s.commitIndex(), s.lastLogIndex(),
                    s.writes(), s.writeSeconds()).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        http.start();
        return http;
    }

    // --- OUTGOING RAFT MESSAGES ---

    private static final class GrpcTransport implements RaftNode.Transport {
        private final Map<String, ManagedChannel> channels = new HashMap<>();

        GrpcTransport(List<String> peers) {
            for (String p : peers) {
                channels.put(p, NettyChannelBuilder.forTarget(p).usePlaintext()
                        // Notice a dead connection in seconds, not when TCP gives up.
                        .keepAliveTime(2, TimeUnit.SECONDS).keepAliveTimeout(2, TimeUnit.SECONDS)
                        .build());
            }
        }

        private KVStoreGrpc.KVStoreBlockingStub stub(String peer) {
            ManagedChannel c = channels.get(peer);
            // gRPC waits up to two minutes between reconnects. We already pace our own retries.
            if (c.getState(true) == ConnectivityState.TRANSIENT_FAILURE) c.resetConnectBackoff();
            return KVStoreGrpc.newBlockingStub(c).withDeadlineAfter(ELECTION_MILLIS / 2, TimeUnit.MILLISECONDS);
        }

        @Override
        public VoteResponse requestVote(String peer, VoteRequest req) {
            return stub(peer).requestVote(req);
        }

        @Override
        public AppendResponse appendEntries(String peer, AppendRequest req) {
            return stub(peer).appendEntries(req);
        }
    }

    // --- INCOMING REQUESTS ---

    private static final class KVService extends KVStoreGrpc.KVStoreImplBase {
        private final RaftNode raft;

        KVService(RaftNode raft) { this.raft = raft; }

        @Override
        public void put(PutRequest req, StreamObserver<PutResponse> out) {
            answer(out, () -> {
                checkSize("key", req.getKeyBytes().size(), 1, MAX_KEY_BYTES);
                checkSize("value", req.getValueBytes().size(), 0, MAX_VALUE_BYTES);
                raft.put(req.getKey(), req.getValue());
                return PutResponse.getDefaultInstance();
            });
        }

        @Override
        public void get(GetRequest req, StreamObserver<GetResponse> out) {
            answer(out, () -> {
                String value = raft.get(req.getKey());
                return value == null ? GetResponse.getDefaultInstance()
                        : GetResponse.newBuilder().setFound(true).setValue(value).build();
            });
        }

        @Override
        public void requestVote(VoteRequest req, StreamObserver<VoteResponse> out) {
            answer(out, () -> raft.onRequestVote(req));
        }

        @Override
        public void appendEntries(AppendRequest req, StreamObserver<AppendResponse> out) {
            answer(out, () -> raft.onAppendEntries(req));
        }

        private static void checkSize(String what, int bytes, int min, int max) {
            if (bytes < min || bytes > max) {
                throw new IllegalArgumentException(what + " must be " + min + " to " + max + " bytes");
            }
        }

        private static <T> void answer(StreamObserver<T> out, Callable<T> work) {
            T result;
            try {
                result = work.call();
            } catch (Exception e) {
                Status status = e instanceof RaftNode.NotLeaderException ? Status.FAILED_PRECONDITION
                        : e instanceof RaftNode.UnknownOutcomeException ? Status.UNKNOWN
                        : e instanceof IllegalArgumentException ? Status.INVALID_ARGUMENT
                        : Status.INTERNAL;
                if (status == Status.INTERNAL) System.err.println("Request failed: " + e);
                out.onError(status.withDescription(e.getMessage()).asException());
                return;
            }
            out.onNext(result);
            out.onCompleted();
        }
    }
}
