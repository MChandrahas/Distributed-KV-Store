package com.distributed.kv;

import com.distributed.kv.KVStoreProto.GetRequest;
import com.distributed.kv.KVStoreProto.GetResponse;
import com.distributed.kv.KVStoreProto.PutRequest;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Command line client. The first argument lists the nodes, as ports on localhost or host:port.
 * It tries them in turn until it finds the leader.
 *
 *   9091,9092,9093 PUT name Alice
 *   9091,9092,9093 GET name
 *   9091,9092,9093 BENCHMARK 1000
 */
public class Client {
    private static final int GIVE_UP_SECONDS = 20;

    private final List<ManagedChannel> nodes = new ArrayList<>();
    private int current = 0; // The node that answered last

    Client(String addresses) {
        for (String a : addresses.split(",")) {
            nodes.add(ManagedChannelBuilder.forTarget(a.contains(":") ? a : "localhost:" + a).usePlaintext().build());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: <nodes> PUT <key> <value> | GET <key> | BENCHMARK [requests]");
            System.exit(2);
        }
        Client client = new Client(args[0]);
        try {
            switch (args[1]) {
                case "PUT" -> {
                    client.put(args[2], args[3]);
                    System.out.println("OK");
                }
                case "GET" -> {
                    GetResponse r = client.get(args[2]);
                    System.out.println(r.getFound() ? r.getValue() : "(not found)");
                }
                case "BENCHMARK" -> client.benchmark(args.length > 2 ? Integer.parseInt(args[2]) : 1000);
                default -> throw new IllegalArgumentException("unknown command " + args[1]);
            }
        } finally {
            client.nodes.forEach(ManagedChannel::shutdownNow);
        }
    }

    void put(String key, String value) throws InterruptedException {
        PutRequest req = PutRequest.newBuilder().setKey(key).setValue(value).build();
        onLeader(stub -> stub.put(req));
    }

    GetResponse get(String key) throws InterruptedException {
        GetRequest req = GetRequest.newBuilder().setKey(key).build();
        return onLeader(stub -> stub.get(req));
    }

    /**
     * Retries only when the request had no effect (not the leader) or the node could not be reached.
     * If a connection drops mid-write, the retry can apply the same PUT twice.
     */
    private <T> T onLeader(Function<KVStoreGrpc.KVStoreBlockingStub, T> call) throws InterruptedException {
        long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(GIVE_UP_SECONDS);
        for (int tries = 1; ; tries++) {
            try {
                return call.apply(KVStoreGrpc.newBlockingStub(nodes.get(current))
                        .withDeadlineAfter(10, TimeUnit.SECONDS));
            } catch (StatusRuntimeException e) {
                Status.Code code = e.getStatus().getCode();
                boolean retry = code == Status.Code.FAILED_PRECONDITION || code == Status.Code.UNAVAILABLE;
                if (!retry || System.nanoTime() > giveUp) throw e;
                current = (current + 1) % nodes.size();
                if (tries % nodes.size() == 0) Thread.sleep(100); // Asked everyone; an election may be running
            }
        }
    }

    /** One request at a time, so this measures latency. A failed request ends the run. */
    private void benchmark(int requests) throws InterruptedException {
        String value = "x".repeat(100);
        for (int i = 0; i < 200; i++) put("bench-" + i, value); // Warm up the JVMs first
        long[] writes = new long[requests];
        long[] reads = new long[requests];
        for (int i = 0; i < requests; i++) {
            long t = System.nanoTime();
            put("bench-" + i, value);
            writes[i] = System.nanoTime() - t;
        }
        for (int i = 0; i < requests; i++) {
            long t = System.nanoTime();
            if (!get("bench-" + i).getValue().equals(value)) throw new IllegalStateException("wrong value read");
            reads[i] = System.nanoTime() - t;
        }
        report("PUT", writes);
        report("GET", reads);
    }

    private static void report(String name, long[] nanos) {
        Arrays.sort(nanos);
        double mean = Arrays.stream(nanos).average().orElse(0) / 1e6;
        System.out.printf("%s  requests=%d  mean=%.2f ms  p50=%.2f ms  p99=%.2f ms  %.0f per second%n",
                name, nanos.length, mean, nanos[nanos.length / 2] / 1e6, nanos[nanos.length * 99 / 100] / 1e6,
                1000 / mean);
    }
}
