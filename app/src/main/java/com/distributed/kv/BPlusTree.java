package com.distributed.kv;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** In-memory B+ tree. Values live in the leaves; internal nodes only route. */
public class BPlusTree {
    private final int order; // Most children an internal node may have
    private Node root = new Node(true);

    public BPlusTree(int order) {
        if (order < 3) throw new IllegalArgumentException("order must be at least 3");
        this.order = order;
    }

    public String search(String key) {
        Node n = root;
        while (!n.isLeaf) n = n.children.get(n.childFor(key));
        int i = Collections.binarySearch(n.keys, key);
        return i >= 0 ? n.values.get(i) : null;
    }

    public void insert(String key, String value) {
        Split s = insert(root, key, value);
        if (s == null) return;
        // The root itself split, so the tree grows one level.
        Node newRoot = new Node(false);
        newRoot.keys.add(s.key);
        newRoot.children.add(root);
        newRoot.children.add(s.right);
        root = newRoot;
    }

    int height() {
        int h = 1;
        for (Node n = root; !n.isLeaf; n = n.children.get(0)) h++;
        return h;
    }

    /** Returns the new right-hand node if n had to split, else null. */
    private Split insert(Node n, String key, String value) {
        if (n.isLeaf) {
            int i = Collections.binarySearch(n.keys, key);
            if (i >= 0) {
                n.values.set(i, value);
                return null;
            }
            n.keys.add(-i - 1, key);
            n.values.add(-i - 1, value);
        } else {
            int c = n.childFor(key);
            Split s = insert(n.children.get(c), key, value);
            if (s == null) return null;
            n.keys.add(c, s.key);
            n.children.add(c + 1, s.right);
        }
        return n.keys.size() < order ? null : split(n);
    }

    private Split split(Node n) {
        int mid = n.keys.size() / 2;
        String separator = n.keys.get(mid);
        Node right = new Node(n.isLeaf);
        if (n.isLeaf) {
            // A leaf keeps the separator, because it holds that key's value.
            moveTail(n.keys, mid, right.keys);
            moveTail(n.values, mid, right.values);
        } else {
            // An internal node hands the separator up to its parent.
            moveTail(n.keys, mid + 1, right.keys);
            n.keys.remove(mid);
            moveTail(n.children, mid + 1, right.children);
        }
        return new Split(separator, right);
    }

    private static <T> void moveTail(List<T> from, int start, List<T> to) {
        List<T> tail = from.subList(start, from.size());
        to.addAll(tail);
        tail.clear();
    }

    private record Split(String key, Node right) {}

    private static final class Node {
        final boolean isLeaf;
        final List<String> keys = new ArrayList<>();
        final List<String> values = new ArrayList<>();   // Leaves only
        final List<Node> children = new ArrayList<>();   // Internal nodes only

        Node(boolean isLeaf) {
            this.isLeaf = isLeaf;
        }

        /** Child i holds keys below keys[i]; a key equal to keys[i] goes right. */
        int childFor(String key) {
            int i = Collections.binarySearch(keys, key);
            return i >= 0 ? i + 1 : -i - 1;
        }
    }
}
