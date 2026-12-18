// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.state;

import lombok.Value;

/**
 * A contract storage value read by a single column query. Spring Data JDBC can't map one bytea column to
 * {@code Optional<byte[]>}, so it is read into this type instead.
 */
@Value
public class ContractStateValue {
    private final byte[] value;
}
