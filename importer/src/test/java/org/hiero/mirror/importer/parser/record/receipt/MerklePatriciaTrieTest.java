// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.parser.record.receipt;

import static org.assertj.core.api.Assertions.assertThat;

import com.esaulpaugh.headlong.rlp.RLPEncoder;
import com.esaulpaugh.headlong.util.Integers;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MerklePatriciaTrieTest {

    @Test
    void empty() {
        // keccak256(rlp("")), the well-known empty trie root
        assertThat(rootHex(new MerklePatriciaTrie()))
                .isEqualTo("56e81f171bcc55a6ff8345e692c0f86e5b48e01b996cadc001622fb5e363b421");
    }

    @Test
    void ethereumTestVector() {
        // "puppy" from ethereum/tests TrieTests: keys that prefix each other exercise branch values and extensions
        final var trie = new MerklePatriciaTrie();
        trie.put(utf8("doge"), utf8("coin"));
        trie.put(utf8("horse"), utf8("stallion"));
        trie.put(utf8("do"), utf8("verb"));
        trie.put(utf8("dog"), utf8("puppy"));
        assertThat(rootHex(trie)).isEqualTo("5991bb8c6514148a29db676a14ac506cd2cd5775ace63c30a4fe457715e9ac84");
    }

    @Test
    void putReplacesValue() {
        final var replaced = new MerklePatriciaTrie();
        replaced.put(utf8("dog"), utf8("cat"));
        replaced.put(utf8("dog"), utf8("puppy"));
        final var expected = new MerklePatriciaTrie();
        expected.put(utf8("dog"), utf8("puppy"));
        assertThat(rootHex(replaced)).isEqualTo(rootHex(expected));
    }

    // Expected roots computed with Besu's SimpleMerklePatriciaTrie. Receipt keys rlp(0..count-1) cover single leaves,
    // full branches, embedded and hashed children, and the two-byte keys from index 128 on.
    @ParameterizedTest(name = "{0} receipt keys")
    @CsvSource(textBlock = """
            1, 7da536f7df63a0dfb481590e53be0e3063d9b798925cc3d479a3eb3155d0b394
            2, 47a291e1f0920ea2b564d3d828c0f3a4691bc9f2b15813c5a3a3e7e3d6bd17ef
            16, 76227136489f4f71c36761df83eb3186e75d047666ada0a921c33cc8facc0b39
            17, fd0acc349d10c623311c31910cd43892a036fc692b96340a9ae1ff4225ef8feb
            128, f79ce2bd80108318fcbcc74bcc21971d0e9594957f35d9484cd25d5b8e3657dc
            129, 37d5ea1cfe86adcab4517aad80c26ee29e8c38de3d98c381780275028ae1216d
            300, 6407f704925e8cbe1081dfaefc8bc974798e759fd17c4ed8ebf49446caf13a5b
            """)
    void receiptKeys(final int count, final String expectedRoot) {
        final var trie = new MerklePatriciaTrie();
        for (int i = 0; i < count; i++) {
            // values of 1 to 70 bytes, so some children are embedded in their parent and others are hashed
            final var value = new byte[i % 70 + 1];
            Arrays.fill(value, (byte) i);
            trie.put(RLPEncoder.string(Integers.toBytes(i)), value);
        }

        assertThat(rootHex(trie)).isEqualTo(expectedRoot);
    }

    private static String rootHex(final MerklePatriciaTrie trie) {
        return HexFormat.of().formatHex(trie.getRootHash());
    }

    private static byte[] utf8(final String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
