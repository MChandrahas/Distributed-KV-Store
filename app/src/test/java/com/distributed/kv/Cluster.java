package com.distributed.kv;

import com.distributed.kv.KVStoreProto.AppendRequest;
import com.distributed.kv.KVStoreProto.AppendResponse;
import com.distributed.kv.KVStoreProto.VoteRequest;
import com.distributed.kv.KVStoreProto.VoteResponse;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Real RaftNodes with real files, joined by a fake network that tests can break. */
class Cluster implements AutoCloseable {
    static final int ELECTION_MILLIS = 150;
    static final int REQUEST_MILLIS = 600;

    final List<String> ids;
    final Map<String, RaftNode> nodes = new ConcurrentHashMap<>();
    private final Path dir;
    private final Set<String> cut = ConcurrentHashMap.newKeySet(); // "a>b": messages from a to b are lost
    volatile boolean lossy = false; // Also lose, delay and repeat messages at random

    Cluster(Path dir, String... ids) throws IOException {
        this.dir = dir;
        this.ids = List.of(ids);
        for (String id : ids) start(id);
    }

    void start(String id) throws IOException {
        List<String> peers = ids.stream().filter(p -> !p.equals(id)).toList();
        nodes.put(id, new RaftNode(id, peers, dir.resolve(id), new RaftNode.Transport() {
            @Override
            public VoteResponse requestVote(String peer, VoteRequest req) throws Exception {
                return deliver(id, peer, n -> n.onRequestVote(req));
            }

            @Override
            public AppendResponse appendEntries(String peer, AppendRequest req) throws Exception {
                return deliver(id, peer, n -> n.onAppendEntries(req));
            }
        }, ELECTION_MILLIS, REQUEST_MILLIS));
    }

    /** Stops the node where it stands. Only what it had already written to disk is left. */
    void crash(String id) {
        nodes.remove(id).close();
    }

    void cutLink(String from, String to) { cut.add(from + ">" + to); }

    void isolate(String id) {
        for (String other : ids) {
            cutLink(id, other);
            cutLink(other, id);
        }
    }

    void heal() { cut.clear(); }

    private <T> T deliver(String from, String to, Function<RaftNode, T> message) throws Exception {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        if (lossy) {
            if (random.nextInt(100) < 5) throw new IOException("request lost");
            if (random.nextInt(100) < 20) Thread.sleep(random.nextInt(15));
        }
        T reply = receive(from, to, message);
        if (lossy) {
            if (random.nextInt(100) < 5) { // The same message turns up again later
                Thread late = new Thread(() -> {
                    try {
                        Thread.sleep(ThreadLocalRandom.current().nextInt(200));
                        receive(from, to, message);
                    } catch (Exception ignored) {
                        // Nobody is waiting for this reply
                    }
                });
                late.setDaemon(true);
                late.start();
            }
            if (random.nextInt(100) < 5) throw new IOException("reply lost");
        }
        if (cut.contains(to + ">" + from)) throw new IOException("reply lost");
        return reply;
    }

    private <T> T receive(String from, String to, Function<RaftNode, T> message) throws IOException {
        RaftNode node = nodes.get(to);
        if (node == null || cut.contains(from + ">" + to)) throw new IOException(to + " unreachable");
        return message.apply(node);
    }

    /** Waits until exactly one of the given nodes leads and the rest follow it. */
    String awaitLeader(List<String> among) throws InterruptedException {
        String[] leader = new String[1];
        eventually("one leader among " + among, () -> {
            List<String> leaders = among.stream().filter(id -> nodes.get(id).status().leader()).toList();
            if (leaders.size() != 1) return false;
            leader[0] = leaders.get(0);
            return among.stream().allMatch(id -> nodes.get(id).status().leaderId().equals(leader[0]));
        });
        return leader[0];
    }

    String awaitLeader() throws InterruptedException { return awaitLeader(ids); }

    List<String> others(String id) { return ids.stream().filter(o -> !o.equals(id)).toList(); }

    /** Retries on whichever node leads. For tests where the write must go through. */
    void put(String key, String value) throws Exception {
        long giveUp = System.nanoTime() + 10_000_000_000L;
        while (true) {
            for (RaftNode n : nodes.values()) {
                try {
                    n.put(key, value);
                    return;
                } catch (RaftNode.NotLeaderException | RaftNode.UnknownOutcomeException e) {
                    // Try the next one. Writing the same value twice does no harm here.
                }
            }
            if (System.nanoTime() > giveUp) throw new AssertionError("no leader took the write");
            Thread.sleep(10);
        }
    }

    String get(String key) throws Exception {
        long giveUp = System.nanoTime() + 10_000_000_000L;
        while (true) {
            for (RaftNode n : nodes.values()) {
                try {
                    return n.get(key);
                } catch (RaftNode.NotLeaderException e) {
                    // Try the next one
                }
            }
            if (System.nanoTime() > giveUp) throw new AssertionError("no leader answered the read");
            Thread.sleep(10);
        }
    }

    static void eventually(String what, BooleanSupplier check) throws InterruptedException {
        long giveUp = System.nanoTime() + 10_000_000_000L;
        while (!check.getAsBoolean()) {
            if (System.nanoTime() > giveUp) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(5);
        }
    }

    @Override
    public void close() {
        nodes.values().forEach(RaftNode::close);
    }
}
