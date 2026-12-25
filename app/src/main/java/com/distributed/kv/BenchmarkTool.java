package com.distributed.kv;

/** Times the B+ tree on its own: no network, no disk. */
public class BenchmarkTool {
    public static void main(String[] args) {
        int operations = 1_000_000;
        String[] keys = new String[operations];
        for (int i = 0; i < operations; i++) keys[i] = "key-" + (i * 7919L % operations); // Not in sorted order

        BPlusTree tree = null;
        for (int run = 1; run <= 3; run++) { // The first run includes JVM warm-up
            tree = new BPlusTree(128);
            long start = System.nanoTime();
            for (String k : keys) tree.insert(k, "value");
            long insert = System.nanoTime() - start;
            start = System.nanoTime();
            for (String k : keys) if (tree.search(k) == null) throw new IllegalStateException("lost " + k);
            long search = System.nanoTime() - start;
            System.out.printf("run %d: insert %.0f ns, search %.0f ns%n",
                    run, insert / (double) operations, search / (double) operations);
        }
        System.out.println("height " + tree.height() + " for " + operations + " keys");
    }
}
