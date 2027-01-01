// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.evm.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.mirror.web3.evm.utils.EvmTokenUtils.toAddress;

import org.hyperledger.besu.datatypes.Address;
import org.junit.jupiter.api.Test;

final class EvmTokenUtilsTest {

    private static final String ADDRESS = "0x67d8d32e9bf1a9968a5ff53b87d777aa8ebbee69";

    @Test
    void toAddressFromBytes() {
        final var expected = Address.fromHexString(ADDRESS);
        assertThat(toAddress(expected.getBytes().toArrayUnsafe())).isEqualTo(expected);
    }

    @Test
    void toAddressFromBytesRejectsInvalidLength() {
        assertThatThrownBy(() -> toAddress(new byte[19])).isInstanceOf(IllegalArgumentException.class);
    }
}
