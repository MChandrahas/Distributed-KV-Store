package com.distributed.kv;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Clients read and write while nodes crash, links break, and messages get lost, delayed and repeated.
 * Afterwards, every answer they got must fit one single order of events that also respects real time.
 * That is linearizability, the strongest consistency a store like this can offer.
 */
class LinearizabilityTest {
    private static final int RUN_MILLIS = 8_000;

    /** value is what was written, or what a read returned. A write with an unknown result ends at MAX_VALUE. */
    record Op(String key, boolean write, String value, long start, long end) {}

    @RepeatedTest(2)
    @Timeout(60)
    void answersAreConsistentWhileThingsBreak(@TempDir Path dir) throws Exception {
        long seed = System.nanoTime();
        Collection<Op> history = new ConcurrentLinkedQueue<>();
        int faults = 0;
        try (Cluster c = new Cluster(dir, "n1", "n2", "n3")) {
            c.awaitLeader();
            c.lossy = true;
            long stop = System.nanoTime() + RUN_MILLIS * 1_000_000L;
            List<Thread> clients = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                int id = i;
                Thread t = new Thread(() -> runClient(c, id, new Random(seed + id), stop, history));
                t.start();
                clients.add(t);
            }
            Random random = new Random(seed);
            while (System.nanoTime() < stop) {
                Thread.sleep(200 + random.nextInt(300));
                breakSomething(c, random);
                faults++;
                Thread.sleep(300 + random.nextInt(600));
                c.heal();
                for (String id : c.ids) if (!c.nodes.containsKey(id)) c.start(id);
            }
            for (Thread t : clients) t.join();

            // Once the trouble is over, the cluster must recover and all nodes must agree.
            c.lossy = false;
            c.put("last", "write");
            long index = c.nodes.get(c.awaitLeader()).status().commitIndex();
            Cluster.eventually("all nodes to agree", () ->
                    c.nodes.values().stream().allMatch(n -> n.status().commitIndex() >= index));
        }
        long unknown = history.stream().filter(o -> o.end == Long.MAX_VALUE).count();
        long reads = history.stream().filter(o -> !o.write).count();
        System.out.printf("%d faults, %d reads, %d writes, %d of them with unknown result%n",
                faults, reads, history.size() - reads, unknown);
        assertTrue(reads > 200 && history.size() - reads > 200, "too little got through to prove anything");
        history.stream().collect(Collectors.groupingBy(Op::key)).forEach((key, ops) ->
                assertTrue(isLinearizable(ops), () -> "no valid order for key " + key + ": " + ops));
    }

    private static void breakSomething(Cluster c, Random random) throws Exception {
        List<String> leaders = c.ids.stream().filter(id -> c.nodes.get(id).status().leader()).toList();
        String anyone = c.ids.get(random.nextInt(c.ids.size()));
        String target = leaders.isEmpty() || random.nextInt(3) == 0 ? anyone : leaders.get(0);
        switch (random.nextInt(4)) {
            case 0 -> c.crash(target);
            case 1 -> c.isolate(target);
            case 2 -> c.cutLink(target, c.others(target).get(random.nextInt(2))); // One direction only
            default -> { // Everyone at once, like a power cut
                for (String id : c.ids) c.crash(id);
            }
        }
    }

    private static void runClient(Cluster c, int id, Random random, long stop, Collection<Op> history) {
        for (int n = 0; System.nanoTime() < stop; n++) {
            // A few clients share each key, and keys change twice a second to keep histories short.
            String key = "k" + System.nanoTime() / 500_000_000L + "-" + random.nextInt(2);
            RaftNode node = c.nodes.get(c.ids.get(random.nextInt(c.ids.size())));
            if (node == null) continue;
            boolean write = random.nextBoolean();
            String value = id + ":" + n;
            long start = System.nanoTime();
            try {
                if (write) node.put(key, value);
                else value = node.get(key);
                history.add(new Op(key, write, value, start, System.nanoTime()));
                Thread.sleep(random.nextInt(4));
            } catch (RaftNode.NotLeaderException e) {
                // Promises the request had no effect, so it is left out. If that is wrong, the check fails.
            } catch (Exception e) {
                if (write) history.add(new Op(key, true, value, start, Long.MAX_VALUE));
            }
        }
    }

    // --- The checker (Wing and Gong's algorithm, for a single value) ---

    static boolean isLinearizable(List<Op> ops) {
        return search(ops, new BitSet(), null, new HashSet<>());
    }

    /** Tries each operation that could have come next, given the current value, until all are placed. */
    private static boolean search(List<Op> ops, BitSet placed, String value, Set<List<Object>> seen) {
        if (!seen.add(List.of(placed.clone(), Objects.toString(value)))) return false; // Been here before
        long firstEnd = Long.MAX_VALUE;
        for (int i = placed.nextClearBit(0); i < ops.size(); i = placed.nextClearBit(i + 1)) {
            firstEnd = Math.min(firstEnd, ops.get(i).end);
        }
        if (firstEnd == Long.MAX_VALUE) return true; // Only unknown writes are left, and they may never happen
        for (int i = placed.nextClearBit(0); i < ops.size(); i = placed.nextClearBit(i + 1)) {
            Op op = ops.get(i);
            if (op.start > firstEnd) continue; // Another operation finished before this one began
            if (!op.write && !Objects.equals(op.value, value)) continue;
            placed.set(i);
            if (search(ops, placed, op.write ? op.value : value, seen)) return true;
            placed.clear(i);
        }
        return false;
    }

    @Test
    void theCheckerItselfWorks() {
        Op write1 = new Op("k", true, "1", 0, 10);
        Op write2 = new Op("k", true, "2", 20, 30);
        Op unknown = new Op("k", true, "3", 20, Long.MAX_VALUE);
        assertTrue(isLinearizable(List.of(write1, write2, new Op("k", false, "2", 40, 50))));
        assertFalse(isLinearizable(List.of(write1, write2, new Op("k", false, "1", 40, 50)))); // Stale read
        assertTrue(isLinearizable(List.of(write1, write2, new Op("k", false, "1", 25, 50))));  // Overlaps write2
        assertFalse(isLinearizable(List.of(write1, new Op("k", false, null, 11, 12))));        // Lost write
        assertTrue(isLinearizable(List.of(write1, unknown, new Op("k", false, "1", 40, 50),
                new Op("k", false, "3", 60, 70))));                                            // Took effect late
        assertFalse(isLinearizable(List.of(write1, unknown, new Op("k", false, "3", 40, 50),
                new Op("k", false, "1", 60, 70))));                                            // Went back in time
    }
}
