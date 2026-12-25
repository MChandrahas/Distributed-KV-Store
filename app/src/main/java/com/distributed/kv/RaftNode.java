package com.distributed.kv;

import com.distributed.kv.KVStoreProto.AppendRequest;
import com.distributed.kv.KVStoreProto.AppendResponse;
import com.distributed.kv.KVStoreProto.LogEntry;
import com.distributed.kv.KVStoreProto.VoteRequest;
import com.distributed.kv.KVStoreProto.VoteResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;

/**
 * One Raft server: leader election, log replication, and the key-value map the log builds.
 * Section numbers refer to the extended Raft paper (https://raft.github.io/raft.pdf).
 *
 * All state is guarded by this object's lock. Network calls are always made without it.
 *
 * ponytail: disk writes happen under that one lock, so writes are fsynced one at a time.
 * Batch concurrent writes into one fsync if throughput matters.
 */
public final class RaftNode implements AutoCloseable {
    public enum State { FOLLOWER, CANDIDATE, LEADER }

    /** Sends one message and waits for the reply. Throws if the peer cannot be reached. */
    public interface Transport {
        VoteResponse requestVote(String peer, VoteRequest req) throws Exception;
        AppendResponse appendEntries(String peer, AppendRequest req) throws Exception;
    }

    /** This node cannot serve the request, and the request had no effect. Safe to retry elsewhere. */
    public static final class NotLeaderException extends Exception {
        public final String leader; // Empty if unknown
        NotLeaderException(String leader) {
            super(leader.isEmpty() ? "not the leader; leader unknown" : "not the leader; leader=" + leader);
            this.leader = leader;
        }
    }

    /** A write was started but not confirmed. It may still take effect later. */
    public static final class UnknownOutcomeException extends Exception {
        UnknownOutcomeException(String why) { super(why); }
    }

    public record Status(boolean leader, String leaderId, long term, long commitIndex, long lastLogIndex,
                         long writes, double writeSeconds) {}

    private static final int MAX_BATCH_BYTES = 1 << 20;

    private static final class Peer {
        final String id;
        long next = 1;        // Next log index to send
        long match = 0;       // Highest index known to be on this peer
        long sendAt;          // When the next heartbeat (or retry) is due, in nanoTime
        boolean reachable;    // Did the last call get a reply? If not, wait for sendAt before retrying
        long sentRead = 0;    // Highest read number covered by a message we sent
        long ackedRead = 0;   // Highest read number covered by a message this peer answered
        Peer(String id) { this.id = id; }
    }

    private final String id;
    private final List<Peer> peers;
    private final Transport transport;
    private final long electionNanos;
    private final long requestNanos;
    private final WAL wal;
    private final BPlusTree storage = new BPlusTree(128);
    private final ExecutorService threads = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r);
        t.setDaemon(true);
        return t;
    });

    private State state = State.FOLLOWER;
    private String leaderId = "";
    private long commitIndex = 0; // Everything up to here is committed and applied to storage
    private long electionDeadline;
    private final Set<String> votes = new HashSet<>();
    private long readNumber = 0;
    private long writes = 0;
    private long writeNanos = 0;
    private boolean stopped = false;

    /**
     * @param electionMillis a node that hears nothing for 1x to 2x this long stands for election.
     *                       Heartbeats go out ten times as often.
     */
    public RaftNode(String id, List<String> peerIds, Path dir, Transport transport,
                    int electionMillis, int requestMillis) throws IOException {
        this.id = id;
        this.peers = peerIds.stream().map(Peer::new).toList();
        this.transport = transport;
        this.electionNanos = electionMillis * 1_000_000L;
        this.requestNanos = requestMillis * 1_000_000L;
        this.wal = new WAL(dir);
        resetElectionTimer();
        threads.execute(this::electionLoop);
        for (Peer p : peers) threads.execute(() -> replicationLoop(p));
    }

    // --- CLIENT REQUESTS ---

    /** Returns once the write is on disk on a majority of nodes and applied here. */
    public synchronized void put(String key, String value)
            throws NotLeaderException, UnknownOutcomeException, InterruptedException {
        if (key.isEmpty()) throw new IllegalArgumentException("key must not be empty");
        requireLeader();
        long start = System.nanoTime();
        long term = wal.term();
        append(List.of(LogEntry.newBuilder().setTerm(term).setKey(key).setValue(value).build()));
        long index = wal.lastIndex();
        advanceCommit(); // Commits at once in a cluster of one
        notifyAll();     // Wake the replication threads

        await(() -> commitIndex >= index || wal.term() != term);
        if (commitIndex < index) throw new UnknownOutcomeException("write not confirmed by a majority");
        // A later leader may have put a different entry in our slot, which proves ours was discarded.
        if (wal.termAt(index) != term) throw new NotLeaderException(leaderId);
        writes++;
        writeNanos += System.nanoTime() - start;
    }

    /**
     * Linearizable read without a log write (section 8, "ReadIndex"). Being leader a moment ago is not
     * enough: a cut-off leader does not know it has been replaced. So before answering, a majority must
     * reply to a message sent after this read began.
     */
    public synchronized String get(String key) throws NotLeaderException, InterruptedException {
        requireLeader();
        long term = wal.term();
        long read = ++readNumber;
        notifyAll();
        // A new leader also has to commit an entry of its own term to learn what is committed.
        BooleanSupplier confirmed = () -> wal.termAt(commitIndex) == term
                && majority(1 + peers.stream().filter(p -> p.ackedRead >= read).count());
        await(() -> wal.term() != term || confirmed.getAsBoolean());
        requireRunning();
        if (wal.term() != term) throw new NotLeaderException(leaderId);
        if (!confirmed.getAsBoolean()) throw new NotLeaderException(""); // Probably cut off from the others
        return storage.search(key);
    }

    public synchronized Status status() {
        return new Status(state == State.LEADER, leaderId, wal.term(), commitIndex, wal.lastIndex(),
                writes, writeNanos / 1e9);
    }

    // --- MESSAGES FROM OTHER NODES ---

    public synchronized VoteResponse onRequestVote(VoteRequest req) {
        requireRunning();
        if (req.getTerm() > wal.term()) stepDown(req.getTerm());

        // Only vote for a log at least as complete as ours, so a leader always has every
        // committed entry (section 5.4.1).
        long lastTerm = wal.termAt(wal.lastIndex());
        boolean upToDate = req.getLastLogTerm() > lastTerm
                || (req.getLastLogTerm() == lastTerm && req.getLastLogIndex() >= wal.lastIndex());
        boolean free = wal.votedFor().isEmpty() || wal.votedFor().equals(req.getCandidateId());
        boolean grant = req.getTerm() == wal.term() && free && upToDate;
        if (grant) {
            if (wal.votedFor().isEmpty()) saveVote(wal.term(), req.getCandidateId());
            resetElectionTimer();
        }
        return VoteResponse.newBuilder().setTerm(wal.term()).setVoteGranted(grant).build();
    }

    public synchronized AppendResponse onAppendEntries(AppendRequest req) {
        requireRunning();
        AppendResponse.Builder reply = AppendResponse.newBuilder();
        if (req.getTerm() < wal.term()) return reply.setTerm(wal.term()).build(); // From an old leader
        if (req.getTerm() > wal.term()) stepDown(req.getTerm());
        state = State.FOLLOWER; // A candidate that hears from the winner gives up
        leaderId = req.getLeaderId();
        resetElectionTimer();
        reply.setTerm(wal.term());

        // Accept only if our log matches the leader's up to the point where the new entries start.
        long prev = req.getPrevLogIndex();
        if (prev > wal.lastIndex()) return reply.setConflictIndex(wal.lastIndex() + 1).build();
        if (wal.termAt(prev) != req.getPrevLogTerm()) {
            long first = prev; // Skip the whole conflicting term at once, not one entry per round trip
            while (first > 1 && wal.termAt(first - 1) == wal.termAt(prev)) first--;
            return reply.setConflictIndex(first).build();
        }

        // Skip entries we already have. Delete ours only on a real conflict: this message may be an
        // old, delayed one, and cutting the log short could lose entries we already confirmed.
        List<LogEntry> entries = req.getEntriesList();
        int known = 0;
        while (known < entries.size() && prev + known + 1 <= wal.lastIndex()
                && wal.termAt(prev + known + 1) == entries.get(known).getTerm()) known++;
        if (known < entries.size()) {
            long firstNew = prev + known + 1;
            if (firstNew <= commitIndex) throw new IllegalStateException("would overwrite a committed entry");
            if (firstNew <= wal.lastIndex()) disk(() -> wal.truncateFrom(firstNew));
            append(entries.subList(known, entries.size()));
        }
        commitTo(Math.min(req.getLeaderCommit(), prev + entries.size()));
        return reply.setSuccess(true).build();
    }

    // --- ELECTIONS ---

    private void electionLoop() {
        while (true) {
            VoteRequest req;
            synchronized (this) {
                while (!stopped && (state == State.LEADER || System.nanoTime() - electionDeadline < 0)) {
                    sleepUntil(state == State.LEADER ? System.nanoTime() + electionNanos : electionDeadline);
                }
                if (stopped) return;
                state = State.CANDIDATE;
                leaderId = "";
                saveVote(wal.term() + 1, id); // Vote for ourselves, on disk before asking anyone
                votes.clear();
                votes.add(id);
                resetElectionTimer();
                req = VoteRequest.newBuilder().setTerm(wal.term()).setCandidateId(id)
                        .setLastLogIndex(wal.lastIndex()).setLastLogTerm(wal.termAt(wal.lastIndex())).build();
                if (majority(votes.size())) becomeLeader();
                // Ask everyone at once, so one dead node cannot hold up the election.
                for (Peer p : peers) threads.execute(() -> askForVote(p, req));
            }
        }
    }

    private void askForVote(Peer p, VoteRequest req) {
        VoteResponse resp;
        try {
            resp = transport.requestVote(p.id, req);
        } catch (Exception e) {
            return; // Unreachable: same as no vote
        }
        synchronized (this) {
            if (stopped) return;
            if (resp.getTerm() > wal.term()) stepDown(resp.getTerm());
            if (state != State.CANDIDATE || wal.term() != req.getTerm()) return; // Too late to matter
            if (resp.getVoteGranted() && votes.add(p.id) && majority(votes.size())) becomeLeader();
        }
    }

    private void becomeLeader() {
        state = State.LEADER;
        leaderId = id;
        for (Peer p : peers) {
            p.next = wal.lastIndex() + 1;
            p.match = 0;
            p.sendAt = System.nanoTime();
            p.reachable = true;
        }
        // Entries from earlier terms only become committed through one from our own (section 5.4.2),
        // so write an empty one now instead of waiting for a client.
        append(List.of(LogEntry.newBuilder().setTerm(wal.term()).build()));
        advanceCommit();
        System.out.println("[Raft] " + id + " is LEADER for term " + wal.term());
        notifyAll();
    }

    private void stepDown(long newTerm) {
        if (state == State.LEADER) {
            System.out.println("[Raft] " + id + " steps down, saw term " + newTerm);
            resetElectionTimer();
        }
        saveVote(newTerm, "");
        state = State.FOLLOWER;
        leaderId = "";
        notifyAll(); // Clients waiting on this node must stop waiting
    }

    // --- REPLICATION (leader side, one thread per peer) ---

    private void replicationLoop(Peer p) {
        while (true) {
            AppendRequest req;
            long read;
            synchronized (this) {
                while (!stopped && !shouldSend(p)) {
                    sleepUntil(state == State.LEADER ? p.sendAt : System.nanoTime() + electionNanos);
                }
                if (stopped) return;
                req = nextMessage(p);
                read = readNumber;
                p.sentRead = read;
                p.sendAt = System.nanoTime() + electionNanos / 10;
            }
            AppendResponse resp = null;
            try {
                resp = transport.appendEntries(p.id, req);
            } catch (Exception e) {
                // Unreachable. The next heartbeat retries.
            }
            synchronized (this) {
                if (stopped) return;
                if (resp == null && p.reachable) System.out.println("[Raft] " + id + " cannot reach " + p.id);
                p.reachable = resp != null;
                if (resp == null) continue;
                if (resp.getTerm() > wal.term()) stepDown(resp.getTerm());
                if (state != State.LEADER || wal.term() != req.getTerm()) continue;
                p.ackedRead = Math.max(p.ackedRead, read); // Any reply in our term confirms us as leader
                if (resp.getSuccess()) {
                    p.match = Math.max(p.match, req.getPrevLogIndex() + req.getEntriesCount());
                    p.next = p.match + 1;
                    advanceCommit();
                } else {
                    p.next = Math.max(1, Math.min(resp.getConflictIndex(), req.getPrevLogIndex()));
                }
                notifyAll();
            }
        }
    }

    private boolean shouldSend(Peer p) {
        if (state != State.LEADER) return false;
        if (System.nanoTime() - p.sendAt >= 0) return true;
        return p.reachable && (wal.lastIndex() >= p.next || readNumber > p.sentRead);
    }

    private AppendRequest nextMessage(Peer p) {
        long prev = p.next - 1;
        AppendRequest.Builder req = AppendRequest.newBuilder().setTerm(wal.term()).setLeaderId(id)
                .setPrevLogIndex(prev).setPrevLogTerm(wal.termAt(prev)).setLeaderCommit(commitIndex);
        int bytes = 0;
        for (long i = p.next; i <= wal.lastIndex() && bytes < MAX_BATCH_BYTES; i++) {
            req.addEntries(wal.entry(i));
            bytes += wal.entry(i).getSerializedSize();
        }
        return req.build();
    }

    /** Commits the newest entry that a majority has on disk. */
    private void advanceCommit() {
        for (long n = wal.lastIndex(); n > commitIndex; n--) {
            // Counting copies is only safe for entries of our own term (section 5.4.2, figure 8).
            if (wal.termAt(n) != wal.term()) return;
            long index = n;
            if (majority(1 + peers.stream().filter(p -> p.match >= index).count())) {
                commitTo(n);
                return;
            }
        }
    }

    private void commitTo(long index) {
        while (commitIndex < index) {
            LogEntry e = wal.entry(++commitIndex);
            if (!e.getKey().isEmpty()) storage.insert(e.getKey(), e.getValue());
        }
    }

    // --- HELPERS (all called with the lock held) ---

    private boolean majority(long count) {
        return count > (peers.size() + 1) / 2;
    }

    private void requireRunning() {
        if (stopped) throw new IllegalStateException("node is stopped");
    }

    private void requireLeader() throws NotLeaderException {
        requireRunning();
        if (state != State.LEADER) throw new NotLeaderException(leaderId);
    }

    /** Waits for the condition, a timeout or shutdown. The caller checks which one it was. */
    private void await(BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + requestNanos;
        long left;
        while (!stopped && !done.getAsBoolean() && (left = deadline - System.nanoTime()) > 0) {
            wait(left / 1_000_000 + 1);
        }
    }

    private void sleepUntil(long nanoTime) {
        long left = nanoTime - System.nanoTime();
        if (left <= 0) return;
        try {
            wait(left / 1_000_000 + 1);
        } catch (InterruptedException e) {
            close();
        }
    }

    private void resetElectionTimer() {
        electionDeadline = System.nanoTime() + electionNanos + ThreadLocalRandom.current().nextLong(electionNanos);
    }

    private void saveVote(long term, String votedFor) {
        disk(() -> wal.saveVote(term, votedFor));
    }

    private void append(List<LogEntry> entries) {
        disk(() -> wal.append(entries));
    }

    private interface DiskWrite { void run() throws IOException; }

    /** A node that cannot write to disk cannot keep its promises, so it stops instead of carrying on. */
    private void disk(DiskWrite write) {
        try {
            write.run();
        } catch (IOException e) {
            System.err.println("[Raft] " + id + " stops, disk write failed: " + e);
            close();
            throw new UncheckedIOException(e);
        }
    }

    public synchronized void awaitStopped() throws InterruptedException {
        while (!stopped) wait();
    }

    @Override
    public synchronized void close() {
        if (stopped) return;
        stopped = true;
        // Not shutdownNow(): interrupting a thread during a disk write makes Java close the file.
        // The loops see stopped and end by themselves.
        threads.shutdown();
        try {
            wal.close();
        } catch (IOException e) {
            System.err.println("[Raft] " + id + " could not close its log: " + e);
        }
        notifyAll();
    }
}
