package com.distributed.kv;

import static org.junit.jupiter.api.Assertions.*;

import com.distributed.kv.KVStoreProto.AppendRequest;
import com.distributed.kv.KVStoreProto.AppendResponse;
import com.distributed.kv.KVStoreProto.LogEntry;
import com.distributed.kv.KVStoreProto.VoteRequest;
import com.distributed.kv.KVStoreProto.VoteResponse;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
class RaftNodeTest {
    @TempDir Path dir;

    private Cluster cluster() throws IOException { return new Cluster(dir, "n1", "n2", "n3"); }

    @Test
    void writesReachEveryNode() throws Exception {
        try (Cluster c = cluster()) {
            RaftNode leader = c.nodes.get(c.awaitLeader());
            leader.put("a", "1");
            leader.put("a", "2");
            assertEquals("2", leader.get("a"));
            assertNull(leader.get("missing"));
            long index = leader.status().commitIndex();
            Cluster.eventually("followers to commit", () ->
                    c.nodes.values().stream().allMatch(n -> n.status().commitIndex() == index));
        }
    }

    @Test
    void followersRefuseClientsAndNameTheLeader() throws Exception {
        try (Cluster c = cluster()) {
            String leader = c.awaitLeader();
            RaftNode follower = c.nodes.get(c.others(leader).get(0));
            assertEquals(leader, assertThrows(RaftNode.NotLeaderException.class, () -> follower.get("a")).leader);
            assertEquals(leader, assertThrows(RaftNode.NotLeaderException.class, () -> follower.put("a", "1")).leader);
        }
    }

    @Test
    void confirmedWritesSurviveLosingTheLeader() throws Exception {
        try (Cluster c = cluster()) {
            String old = c.awaitLeader();
            for (int i = 0; i < 20; i++) c.nodes.get(old).put("k" + i, "v" + i);
            c.crash(old);
            c.awaitLeader(c.others(old));
            for (int i = 0; i < 20; i++) assertEquals("v" + i, c.get("k" + i));
        }
    }

    @Test
    void writesSurviveRestartingTheWholeCluster() throws Exception {
        try (Cluster c = cluster()) {
            c.awaitLeader();
            c.put("a", "1");
            for (String id : c.ids) c.crash(id);
            for (String id : c.ids) c.start(id);
            assertEquals("1", c.get("a"));
        }
    }

    @Test
    void aMinorityCannotConfirmWritesOrServeReads() throws Exception {
        try (Cluster c = cluster()) {
            String old = c.awaitLeader();
            RaftNode oldLeader = c.nodes.get(old);
            oldLeader.put("a", "before");

            c.isolate(old);
            assertThrows(RaftNode.UnknownOutcomeException.class, () -> oldLeader.put("a", "lost"));

            c.awaitLeader(c.others(old));
            for (String id : c.others(old)) {
                if (c.nodes.get(id).status().leader()) c.nodes.get(id).put("a", "after");
            }
            // It still believes it leads, but must not hand out its stale value.
            assertTrue(oldLeader.status().leader());
            assertThrows(RaftNode.NotLeaderException.class, () -> oldLeader.get("a"));

            c.heal();
            c.awaitLeader();
            assertEquals("after", c.get("a"));
            long index = c.nodes.get(c.awaitLeader()).status().commitIndex();
            Cluster.eventually("the old leader to catch up", () -> oldLeader.status().commitIndex() >= index);
        }
    }

    @Test
    void aNodeThatWasDownCatchesUp() throws Exception {
        try (Cluster c = cluster()) {
            String down = c.others(c.awaitLeader()).get(0);
            c.crash(down);
            for (int i = 0; i < 50; i++) c.put("k" + i, "v" + i);
            c.start(down);
            long index = c.nodes.get(c.awaitLeader()).status().commitIndex();
            Cluster.eventually("the restarted node to catch up", () ->
                    c.nodes.get(down).status().commitIndex() >= index);
            // Now it holds a full copy, so the cluster can lose another node.
            c.crash(c.others(down).get(0));
            assertEquals("v49", c.get("k49"));
        }
    }

    @Test
    void aClusterOfOneWorks() throws Exception {
        try (Cluster c = new Cluster(dir, "n1")) {
            c.put("a", "1");
            assertEquals("1", c.get("a"));
        }
    }

    // --- Single node, driven by hand. The long election time keeps it a quiet follower. ---

    private RaftNode quietNode() throws IOException {
        return new RaftNode("n1", List.of("n2", "n3"), dir, new RaftNode.Transport() {
            @Override
            public VoteResponse requestVote(String peer, VoteRequest req) throws IOException {
                throw new IOException("no network");
            }

            @Override
            public AppendResponse appendEntries(String peer, AppendRequest req) throws IOException {
                throw new IOException("no network");
            }
        }, 60_000, 100);
    }

    private static VoteRequest vote(long term, String candidate, long lastIndex, long lastTerm) {
        return VoteRequest.newBuilder().setTerm(term).setCandidateId(candidate)
                .setLastLogIndex(lastIndex).setLastLogTerm(lastTerm).build();
    }

    private static AppendRequest append(long term, long prevIndex, long prevTerm, long commit, long... entryTerms) {
        AppendRequest.Builder b = AppendRequest.newBuilder().setTerm(term).setLeaderId("n2")
                .setPrevLogIndex(prevIndex).setPrevLogTerm(prevTerm).setLeaderCommit(commit);
        for (long t : entryTerms) b.addEntries(LogEntry.newBuilder().setTerm(t).setKey("k").setValue("t" + t));
        return b.build();
    }

    @Test
    void votesOncePerTermEvenAfterARestart() throws Exception {
        try (RaftNode n = quietNode()) {
            assertTrue(n.onRequestVote(vote(5, "n2", 0, 0)).getVoteGranted());
            assertTrue(n.onRequestVote(vote(5, "n2", 0, 0)).getVoteGranted()); // Same candidate asking again
            assertFalse(n.onRequestVote(vote(5, "n3", 0, 0)).getVoteGranted());
        }
        try (RaftNode n = quietNode()) {
            assertFalse(n.onRequestVote(vote(5, "n3", 0, 0)).getVoteGranted());
            assertFalse(n.onRequestVote(vote(4, "n3", 0, 0)).getVoteGranted());
            assertTrue(n.onRequestVote(vote(6, "n3", 0, 0)).getVoteGranted());
        }
    }

    @Test
    void refusesToVoteForACandidateMissingEntries() throws Exception {
        try (RaftNode n = quietNode()) {
            n.onAppendEntries(append(2, 0, 0, 0, 1, 2)); // Our log: terms 1, 2
            assertFalse(n.onRequestVote(vote(3, "n3", 1, 1)).getVoteGranted()); // Shorter
            assertFalse(n.onRequestVote(vote(4, "n3", 9, 1)).getVoteGranted()); // Longer, but older term
            assertTrue(n.onRequestVote(vote(5, "n3", 2, 2)).getVoteGranted());
        }
    }

    @Test
    void ignoresAnOldLeader() throws Exception {
        try (RaftNode n = quietNode()) {
            n.onAppendEntries(append(3, 0, 0, 0));
            AppendResponse r = n.onAppendEntries(append(2, 0, 0, 1, 2));
            assertFalse(r.getSuccess());
            assertEquals(3, r.getTerm());
            assertEquals(0, n.status().lastLogIndex());
        }
    }

    @Test
    void replacesConflictingEntriesButNotOnADelayedMessage() throws Exception {
        try (RaftNode n = quietNode()) {
            assertTrue(n.onAppendEntries(append(1, 0, 0, 1, 1, 1, 1)).getSuccess()); // Log: 1 1 1
            assertTrue(n.onAppendEntries(append(1, 0, 0, 1, 1)).getSuccess());       // Old copy of the first
            assertEquals(3, n.status().lastLogIndex());

            AppendResponse gap = n.onAppendEntries(append(4, 7, 4, 1, 4));
            assertFalse(gap.getSuccess());
            assertEquals(4, gap.getConflictIndex());
            AppendResponse mismatch = n.onAppendEntries(append(4, 3, 3, 1, 4));
            assertFalse(mismatch.getSuccess());
            assertEquals(1, mismatch.getConflictIndex());

            assertTrue(n.onAppendEntries(append(4, 1, 1, 2, 4)).getSuccess());       // Log: 1 4
            assertEquals(2, n.status().lastLogIndex());
            assertEquals(2, n.status().commitIndex());
        }
    }

    /**
     * Figure 8 of the Raft paper. A new leader inherits an entry from an older term. Even with a copy on
     * a majority, that entry can still be overwritten, so it must not count as committed yet. Reads have
     * to wait too: this leader does not know what is committed until an entry of its own term is.
     */
    @Test
    void anInheritedEntryIsNotCommittedByCountingCopies() throws Exception {
        try (RaftNode n = quietNode()) {
            n.onAppendEntries(AppendRequest.newBuilder().setTerm(1).setLeaderId("n2")
                    // Over the batch limit, so the leader sends it alone, without its own entry
                    .addEntries(LogEntry.newBuilder().setTerm(1).setKey("k").setValue("x".repeat(1 << 20)))
                    .build());
        }
        AtomicInteger copies = new AtomicInteger();
        RaftNode.Transport acceptsOnlyTheFirstEntry = new RaftNode.Transport() {
            @Override
            public VoteResponse requestVote(String peer, VoteRequest req) {
                return VoteResponse.newBuilder().setTerm(req.getTerm()).setVoteGranted(true).build();
            }

            @Override
            public AppendResponse appendEntries(String peer, AppendRequest req) throws Exception {
                Thread.sleep(2);
                boolean first = req.getPrevLogIndex() == 0 && req.getEntriesCount() == 1;
                if (first) copies.incrementAndGet();
                return AppendResponse.newBuilder().setTerm(req.getTerm()).setSuccess(first)
                        .setConflictIndex(1).build();
            }
        };
        try (RaftNode n = new RaftNode("n1", List.of("n2", "n3"), dir, acceptsOnlyTheFirstEntry, 50, 200)) {
            Cluster.eventually("both peers to hold the old entry", () -> copies.get() >= 4);
            assertTrue(n.status().leader());
            assertThrows(RaftNode.NotLeaderException.class, () -> n.get("k"));
            assertEquals(0, n.status().commitIndex());
        }
    }
}
