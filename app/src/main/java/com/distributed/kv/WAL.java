package com.distributed.kv;

import com.distributed.kv.KVStoreProto.HardState;
import com.distributed.kv.KVStoreProto.LogEntry;
import com.google.protobuf.InvalidProtocolBufferException;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Everything Raft must not forget: the log (raft.log) and the current term and vote (raft.meta).
 * Every write is on disk (fsync) before the method returns. Not thread-safe; RaftNode holds its lock.
 *
 * Record format in raft.log: [4 bytes: body length] [4 bytes: CRC32 of body] [body: LogEntry]
 *
 * ponytail: the whole log stays in memory and on disk; add snapshots when it gets too big to replay.
 */
final class WAL implements Closeable {
    private static final int HEADER = 8;

    private final Path dir;
    private final FileChannel file;
    private final List<LogEntry> entries = new ArrayList<>(); // entries.get(i) is log index i + 1
    private final List<Long> offsets = new ArrayList<>();     // Where that entry starts in the file
    private HardState hardState = HardState.getDefaultInstance();

    WAL(Path dir) throws IOException {
        this.dir = Files.createDirectories(dir);
        this.file = FileChannel.open(dir.resolve("raft.log"),
                StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        try {
            if (file.tryLock() == null) throw new IOException(dir + " is in use by another process");
            syncDir();
            Path meta = dir.resolve("raft.meta");
            if (Files.exists(meta)) hardState = HardState.parseFrom(Files.readAllBytes(meta));
            replay();
        } catch (IOException | RuntimeException e) {
            file.close();
            throw e;
        }
    }

    long term() { return hardState.getTerm(); }
    String votedFor() { return hardState.getVotedFor(); }
    long lastIndex() { return entries.size(); }
    LogEntry entry(long index) { return entries.get((int) index - 1); }

    /** Term of the entry at index. Index 0 is the empty start of the log, with term 0. */
    long termAt(long index) { return index == 0 ? 0 : entry(index).getTerm(); }

    /** Written to a second file and renamed, so a crash leaves either the old state or the new one. */
    void saveVote(long term, String votedFor) throws IOException {
        HardState next = HardState.newBuilder().setTerm(term).setVotedFor(votedFor).build();
        Path tmp = dir.resolve("raft.meta.tmp");
        try (FileChannel out = FileChannel.open(tmp, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            writeFully(out, ByteBuffer.wrap(next.toByteArray()));
            out.force(true);
        }
        Files.move(tmp, dir.resolve("raft.meta"),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        syncDir();
        hardState = next;
    }

    void append(List<LogEntry> added) throws IOException {
        int size = 0;
        for (LogEntry e : added) size += HEADER + e.getSerializedSize();
        ByteBuffer buf = ByteBuffer.allocate(size);
        long start = file.size();
        List<Long> starts = new ArrayList<>();
        for (LogEntry e : added) {
            starts.add(start + buf.position());
            byte[] body = e.toByteArray();
            buf.putInt(body.length).putInt(crc(body)).put(body);
        }
        file.position(start);
        writeFully(file, buf.flip());
        file.force(false);
        entries.addAll(added);
        offsets.addAll(starts);
    }

    /** Drops the entry at index and everything after it. */
    void truncateFrom(long index) throws IOException {
        int from = (int) index - 1;
        file.truncate(offsets.get(from));
        file.force(true);
        entries.subList(from, entries.size()).clear();
        offsets.subList(from, offsets.size()).clear();
    }

    private void replay() throws IOException {
        long size = file.size();
        long pos = 0;
        while (pos < size) {
            LogEntry e = readRecord(pos, size);
            if (e == null) {
                // A crash in the middle of an append. It was never acknowledged, so it is safe to drop.
                System.err.println("[WAL] Dropping an unfinished write of " + (size - pos) + " bytes");
                file.truncate(pos);
                file.force(true);
                return;
            }
            entries.add(e);
            offsets.add(pos);
            pos += HEADER + e.getSerializedSize();
        }
    }

    /**
     * Returns null for an unfinished last record. Damage anywhere else may be an entry this node
     * already promised to keep, so that is an error and the node must not start.
     */
    private LogEntry readRecord(long pos, long size) throws IOException {
        if (size - pos < HEADER) return null;
        ByteBuffer header = read(pos, HEADER);
        int length = header.getInt();
        int crc = header.getInt();
        if (length == 0 && crc == 0 && restIsZero(pos, size)) return null; // File grew, data never landed
        if (length <= 0) throw new IOException("raft.log is corrupt at byte " + pos);
        long end = pos + HEADER + length;
        if (end > size) return null;
        byte[] body = read(pos + HEADER, length).array();
        if (crc(body) != crc) {
            if (end == size) return null;
            throw new IOException("raft.log is corrupt at byte " + pos);
        }
        try {
            return LogEntry.parseFrom(body);
        } catch (InvalidProtocolBufferException e) {
            throw new IOException("raft.log is corrupt at byte " + pos, e);
        }
    }

    private boolean restIsZero(long pos, long size) throws IOException {
        for (long p = pos; p < size; p += 8192) {
            for (byte b : read(p, (int) Math.min(8192, size - p)).array()) if (b != 0) return false;
        }
        return true;
    }

    private ByteBuffer read(long pos, int length) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(length);
        while (buf.hasRemaining()) {
            if (file.read(buf, pos + buf.position()) < 0) throw new IOException("raft.log ended early");
        }
        return buf.flip();
    }

    private static void writeFully(FileChannel out, ByteBuffer buf) throws IOException {
        while (buf.hasRemaining()) out.write(buf);
    }

    /** A new or renamed file is only durable once its directory is synced. Windows cannot do this. */
    private void syncDir() throws IOException {
        if (System.getProperty("os.name").startsWith("Windows")) return;
        try (FileChannel d = FileChannel.open(dir, StandardOpenOption.READ)) {
            d.force(true);
        }
    }

    private static int crc(byte[] body) {
        CRC32 c = new CRC32();
        c.update(body);
        return (int) c.getValue();
    }

    @Override
    public void close() throws IOException {
        file.close();
    }
}
