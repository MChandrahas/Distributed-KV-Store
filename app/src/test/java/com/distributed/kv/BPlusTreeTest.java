package com.distributed.kv;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BPlusTreeTest {
    @ParameterizedTest
    @ValueSource(ints = {3, 4, 5, 128})
    void matchesTreeMapOnRandomInserts(int order) {
        BPlusTree tree = new BPlusTree(order);
        Map<String, String> expected = new TreeMap<>();
        Random random = new Random(order);
        for (int i = 0; i < 20_000; i++) {
            String key = "k" + random.nextInt(8_000); // Repeats, so updates are covered too
            tree.insert(key, "v" + i);
            expected.put(key, "v" + i);
        }
        expected.forEach((k, v) -> assertEquals(v, tree.search(k)));
        assertNull(tree.search("missing"));
        assertNull(tree.search(""));
    }

    @Test
    void staysShallow() {
        BPlusTree tree = new BPlusTree(128);
        for (int i = 0; i < 100_000; i++) tree.insert(String.format("%06d", i), "v");
        assertTrue(tree.height() <= 4, "height was " + tree.height());
    }
}
