// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository.projections;

import lombok.Value;

/**
 * Projection for a contract_transaction_hash row. A dedicated projection is used because the entity's id is the hash,
 * which is not unique across the results sharing it.
 */
@Value
public class ContractTransactionHashLookup {

    long consensusTimestamp;

    long entityId;

    long payerAccountId;

    Integer transactionResult;
}
