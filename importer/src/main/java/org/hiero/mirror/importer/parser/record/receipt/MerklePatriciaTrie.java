// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.receipt;

import com.esaulpaugh.headlong.rlp.RLPEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import org.bouncycastle.jcajce.provider.digest.Keccak;
import org.jspecify.annotations.NullMarked;

/**
 * The root hash of an Ethereum Merkle Patricia Trie (Yellow Paper, appendix D) over a set of key/value pairs. Only the
 * root is needed, so the pairs are collected and the trie's nodes are built once, when the root is requested.
 */
@NullMarked
final class MerklePatriciaTrie {

    private static final int BRANCH_WIDTH = 16;
    private static final byte[] EMPTY = new byte[0];
    private static final int HASH_LENGTH = 32;
    // keccak256(rlp("")), the root of a trie without any pair
    private static final byte[] EMPTY_TRIE_ROOT = keccak(RLPEncoder.string(EMPTY));

    // Sorting the keys by their unsigned bytes sorts them by their nibbles too, so the keys under a node are contiguous
    private final NavigableMap<byte[], byte[]> entries = new TreeMap<>(Arrays::compareUnsigned);

    /**
     * @return the 32-byte root hash. The array may be shared and must not be modified.
     */
    byte[] getRootHash() {
        if (entries.isEmpty()) {
            return EMPTY_TRIE_ROOT;
        }

        final var leaves = new ArrayList<Leaf>(entries.size());
        for (final var entry : entries.entrySet()) {
            leaves.add(new Leaf(nibbles(entry.getKey()), entry.getValue()));
        }

        return keccak(RLPEncoder.list(node(leaves, 0, leaves.size(), 0)));
    }

    /**
     * Sets the value of a key, replacing any earlier value.
     */
    void put(final byte[] key, final byte[] value) {
        entries.put(key.clone(), value.clone());
    }

    /**
     * @return the number of nibbles the keys of leaves[from, to) share from depth on
     */
    private static int commonPrefixLength(final List<Leaf> leaves, final int from, final int to, final int depth) {
        // The keys are sorted, so the first and the last share the shortest prefix
        final var first = leaves.get(from).nibbles();
        final var last = leaves.get(to - 1).nibbles();
        final int max = Math.min(first.length, last.length) - depth;
        int length = 0;
        while (length < max && first[depth + length] == last[depth + length]) {
            length++;
        }

        return length;
    }

    /**
     * Encodes the nibbles[from, to) of a leaf's or an extension's path with the hex-prefix encoding.
     */
    private static byte[] hexPrefix(final byte[] nibbles, final int from, final int to, final boolean leaf) {
        final int length = to - from;
        final boolean odd = (length & 1) == 1;
        final int flag = (leaf ? 2 : 0) + (odd ? 1 : 0);
        final var encoded = new byte[length / 2 + 1];
        int nibble = from;
        encoded[0] = (byte) (odd ? flag << 4 | nibbles[nibble++] : flag << 4);
        for (int i = 1; i < encoded.length; i++, nibble += 2) {
            encoded[i] = (byte) (nibbles[nibble] << 4 | nibbles[nibble + 1]);
        }

        return encoded;
    }

    private static byte[] keccak(final byte[] input) {
        return new Keccak.Digest256().digest(input);
    }

    private static byte[] nibbles(final byte[] key) {
        final var nibbles = new byte[key.length * 2];
        for (int i = 0; i < key.length; i++) {
            nibbles[i * 2] = (byte) ((key[i] >> 4) & 0x0f);
            nibbles[i * 2 + 1] = (byte) (key[i] & 0x0f);
        }

        return nibbles;
    }

    /**
     * Builds the node holding leaves[from, to), whose keys all share their first depth nibbles, as the nested lists
     * of byte strings that RLP encodes.
     */
    private static List<Object> node(final List<Leaf> leaves, final int from, final int to, final int depth) {
        final var first = leaves.get(from);
        if (to - from == 1) {
            return List.of(hexPrefix(first.nibbles(), depth, first.nibbles().length, true), first.value());
        }

        final int prefixLength = commonPrefixLength(leaves, from, to, depth);
        if (prefixLength > 0) {
            final int childDepth = depth + prefixLength;
            final var child = node(leaves, from, to, childDepth);
            return List.of(hexPrefix(first.nibbles(), depth, childDepth, false), reference(child));
        }

        final var branch = new ArrayList<>(BRANCH_WIDTH + 1);
        // A key that ends at this depth sorts before the longer keys it prefixes and goes in the branch's value slot
        final boolean endsHere = first.nibbles().length == depth;
        int start = endsHere ? from + 1 : from;
        for (int nibble = 0; nibble < BRANCH_WIDTH; nibble++) {
            int end = start;
            while (end < to && leaves.get(end).nibbles()[depth] == nibble) {
                end++;
            }

            branch.add(end == start ? EMPTY : reference(node(leaves, start, end, depth + 1)));
            start = end;
        }

        branch.add(endsHere ? first.value() : EMPTY);
        return branch;
    }

    /**
     * A child node is embedded in its parent when its encoding is shorter than a hash, and referenced by its hash
     * otherwise.
     */
    private static Object reference(final List<Object> node) {
        final var encoded = RLPEncoder.list(node);
        return encoded.length < HASH_LENGTH ? node : keccak(encoded);
    }

    private record Leaf(byte[] nibbles, byte[] value) {}
}
