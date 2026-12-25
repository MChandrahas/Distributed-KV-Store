package com.distributed.kv;

import static org.junit.jupiter.api.Assertions.*;

import com.distributed.kv.KVStoreProto.LogEntry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WALTest {
    @TempDir Path dir;

    private static LogEntry entry(long term, String key) {
        return LogEntry.newBuilder().setTerm(term).setKey(key).setValue("value of " + key).build();
    }

    private static List<LogEntry> all(WAL wal) {
        return java.util.stream.LongStream.rangeClosed(1, wal.lastIndex()).mapToObj(wal::entry).toList();
    }

    @Test
    void entriesAndVoteSurviveReopening() throws IOException {
        try (WAL wal = new WAL(dir)) {
            wal.append(List.of(entry(1, "a"), entry(1, "b"), entry(1, "c")));
            wal.truncateFrom(2);
            wal.append(List.of(entry(2, "d")));
            wal.saveVote(2, "node1");
        }
        try (WAL wal = new WAL(dir)) {
            assertEquals(List.of(entry(1, "a"), entry(2, "d")), all(wal));
            assertEquals(2, wal.term());
            assertEquals("node1", wal.votedFor());
        }
    }

    @Test
    void crashAtAnyByteOfTheLastWriteKeepsEarlierEntries() throws IOException {
        Path log = dir.resolve("raft.log");
        long before;
        try (WAL wal = new WAL(dir)) {
            wal.append(List.of(entry(1, "a")));
            before = Files.size(log);
            wal.append(List.of(entry(1, "b")));
        }
        byte[] full = Files.readAllBytes(log);
        for (int length = (int) before; length < full.length; length++) {
            Files.write(log, Arrays.copyOf(full, length));
            try (WAL wal = new WAL(dir)) {
                assertEquals(List.of(entry(1, "a")), all(wal), "cut at byte " + length);
                wal.append(List.of(entry(1, "c"))); // And the log is still usable
            }
            try (WAL wal = new WAL(dir)) {
                assertEquals(List.of(entry(1, "a"), entry(1, "c")), all(wal), "cut at byte " + length);
            }
        }
        // Some file systems grow the file before the data lands, leaving zeros.
        byte[] zeros = Arrays.copyOf(full, full.length);
        Arrays.fill(zeros, (int) before, zeros.length, (byte) 0);
        Files.write(log, zeros);
        try (WAL wal = new WAL(dir)) {
            assertEquals(List.of(entry(1, "a")), all(wal));
        }
    }

    @Test
    void refusesToStartIfAnOlderEntryIsDamaged() throws IOException {
        try (WAL wal = new WAL(dir)) {
            wal.append(List.of(entry(1, "a"), entry(1, "b")));
        }
        Path log = dir.resolve("raft.log");
        byte[] bytes = Files.readAllBytes(log);
        bytes[12] ^= 1; // Inside the first entry
        Files.write(log, bytes);
        assertThrows(IOException.class, () -> new WAL(dir));
    }

    @Test
    void refusesToShareADirectory() throws IOException {
        try (WAL wal = new WAL(dir)) {
            assertThrows(Exception.class, () -> new WAL(dir));
        }
    }
}
