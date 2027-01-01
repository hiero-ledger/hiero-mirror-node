// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static com.hedera.services.stream.proto.CallOperationType.OP_CREATE;
import static com.hedera.services.stream.proto.CallOperationType.OP_CREATE2;
import static com.hederahashgraph.api.proto.java.ContractFunctionResult.CONTRACT_NONCES_FIELD_NUMBER;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.ExtensionRegistryLite;
import com.google.protobuf.WireFormat;
import com.hederahashgraph.api.proto.java.ContractNonceInfo;
import jakarta.inject.Named;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.web3.repository.ContractActionRepository;
import org.hiero.mirror.web3.repository.ContractResultRepository;
import org.hiero.mirror.web3.repository.ContractStateChangeRepository;
import org.hiero.mirror.web3.repository.EthereumTransactionRepository;
import org.hiero.mirror.web3.repository.projections.PrestateAction;
import org.hiero.mirror.web3.repository.projections.PrestateContractResult;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@Named
@CustomLog
@RequiredArgsConstructor
@NullMarked
final class TouchedAccountCollector {

    private static final int CONTRACT_NONCES_TAG =
            (CONTRACT_NONCES_FIELD_NUMBER << 3) | WireFormat.WIRETYPE_LENGTH_DELIMITED;
    private static final int NO_FAILED_DEPTH = Integer.MAX_VALUE;

    private final AuthorizationExtractor authorizationExtractor;
    private final ContractActionRepository contractActionRepository;
    private final ContractResultRepository contractResultRepository;
    private final ContractStateChangeRepository contractStateChangeRepository;
    private final EthereumTransactionRepository ethereumTransactionRepository;

    void collect(final PrestateContext prestateContext) {
        final long consensusTimestamp = prestateContext.getConsensusTimestamp();
        // The payer is charged the fees of the transaction. For a relayed Ethereum transaction it is the relayer, which
        // differs from the sender and may take part in no action, so in diff mode it is added first: before the limit
        // on touched accounts is reached and whether or not the contract result is found, so that its fee debit is
        // never left out of the diff
        if (prestateContext.getPrestateRequest().diffMode()) {
            prestateContext.addAccount(prestateContext.getPayerAccountId());
        }
        final var contractResult =
                contractResultRepository.findPrestateResult(consensusTimestamp, prestateContext.getContractId());
        // A failed transaction rolls back the nonce increments of all of its creates. Without a contract result only
        // the failed actions tell what was rolled back
        final boolean transactionSucceeded = contractResult == null || contractResult.isSuccess();
        collectFromActions(prestateContext, consensusTimestamp, transactionSucceeded);
        collectFromStateChanges(prestateContext, consensusTimestamp);
        collectFromNonceSources(prestateContext, contractResult, consensusTimestamp);
    }

    private void collectFromActions(
            final PrestateContext prestateContext, final long consensusTimestamp, final boolean transactionSucceeded) {
        final var actions = contractActionRepository.findPrestateActions(
                consensusTimestamp, EntityId.of(prestateContext.getPayerAccountId()));

        // The depth of the failed action whose nested actions the loop is in. The actions are in call order, so they
        // end at the next action that is not deeper than the failed one
        int failedDepth = NO_FAILED_DEPTH;
        for (final var action : actions) {
            // Once the limit on touched accounts is reached no more are added, but the remaining actions still count
            // towards the nonces of the accounts added before
            if (!prestateContext.isFull()) {
                prestateContext.addAccount(action.caller());
                prestateContext.addAccount(action.recipientAccount());
                prestateContext.addAccount(action.recipientContract());
            }

            final int callDepth = action.callDepth();
            if (callDepth <= failedDepth) {
                failedDepth = action.hasFailed() ? callDepth : NO_FAILED_DEPTH;
            }
            // A create failing itself keeps the nonce increment, which is made by the creator before the create runs.
            // One nested in a failed action is rolled back with the rest of that action's changes
            if (transactionSucceeded && callDepth <= failedDepth) {
                applyCreateNonceDelta(prestateContext, action);
            }
        }
    }

    /**
     * Counts the nonce increment of a nested create towards its creator. The caller passes only creates whose increment
     * was not rolled back by a failed action around them or by a failed transaction. A create stopped by its pre-checks
     * (a value above the creator's balance, or the call depth limit) records no action and makes no increment, so it is
     * never counted. A CREATE2 onto a hollow account while lazy creation is disabled does increment the nonce of the
     * creator but records no action either, so that increment is missed.
     */
    private static void applyCreateNonceDelta(final PrestateContext prestateContext, final PrestateAction action) {
        final int opType = action.callOperationType();
        if (opType != OP_CREATE.getNumber() && opType != OP_CREATE2.getNumber()) {
            return;
        }
        // Depth-0 CREATE is either an Ethereum deployment (already counted as the sender +1) or a HAPI
        // ContractCreate (does not increment the payer ethereum nonce).
        if (action.callDepth() <= 0) {
            return;
        }
        final var caller = action.caller();
        if (caller == null || caller == 0L) {
            return;
        }
        prestateContext.addNonceDelta(caller, 1L);
    }

    private void collectFromStateChanges(final PrestateContext prestateContext, final long consensusTimestamp) {
        if (!prestateContext.getPrestateRequest().storage()) {
            return;
        }

        final var properties = prestateContext.getPrestateProperties();
        final int maxPages = properties.getStateChangeMaxPages();
        final int pageSize = properties.getStateChangePageSize();
        final boolean diffMode = prestateContext.getPrestateRequest().diffMode();

        // contract_id is never negative, so this key is strictly before every stored row.
        long contractId = -1L;
        byte[] slot = new byte[0];
        for (int page = 0; page < maxPages; page++) {
            final var stateChanges = diffMode
                    ? contractStateChangeRepository.findModifiedByConsensusTimestamp(
                            consensusTimestamp, contractId, slot, pageSize)
                    : contractStateChangeRepository.findByConsensusTimestamp(
                            consensusTimestamp, contractId, slot, pageSize);

            for (final var stateChange : stateChanges) {
                // The rows are ordered by contract, so a contract is only added when it differs from the previous one
                if (stateChange.contractId() != contractId) {
                    contractId = stateChange.contractId();
                    prestateContext.addAccount(contractId);
                }
                prestateContext.addStorageSlot(
                        contractId, stateChange.slot(), stateChange.valueRead(), stateChange.valueWritten());
            }

            if (stateChanges.size() < pageSize) {
                return;
            }
            slot = stateChanges.getLast().slot();
        }
    }

    private void collectFromNonceSources(
            final PrestateContext prestateContext,
            final @Nullable PrestateContractResult contractResult,
            final long consensusTimestamp) {
        if (contractResult == null) {
            return;
        }

        prestateContext.addAccount(contractResult.senderId());
        markCreated(prestateContext, contractResult.createdContractIds());
        applyFunctionResultNonces(prestateContext, contractResult.functionResult(), consensusTimestamp);
        applyEthereumSenderNonce(prestateContext, contractResult);
    }

    private static void markCreated(final PrestateContext prestateContext, final @Nullable List<Long> accountIds) {
        if (accountIds == null) {
            return;
        }
        for (final var accountId : accountIds) {
            if (accountId != null) {
                prestateContext.markCreated(accountId);
            }
        }
    }

    /**
     * Applies the contract nonces of the function result. Only the contract nonces field is decoded; every other field
     * (call result, logs, bloom, ...) is skipped without being materialized.
     */
    private static void applyFunctionResultNonces(
            final PrestateContext prestateContext,
            final byte @Nullable [] functionResult,
            final long consensusTimestamp) {
        if (functionResult == null || functionResult.length == 0) {
            return;
        }

        final var nonceInfos = new ArrayList<ContractNonceInfo>();
        try {
            final var input = CodedInputStream.newInstance(functionResult);
            for (int tag = input.readTag(); tag != 0; tag = input.readTag()) {
                if (tag != CONTRACT_NONCES_TAG) {
                    input.skipField(tag);
                    continue;
                }
                nonceInfos.add(input.readMessage(ContractNonceInfo.parser(), ExtensionRegistryLite.getEmptyRegistry()));
            }
        } catch (final IOException e) {
            log.debug("Unable to parse contract function result at {}", consensusTimestamp, e);
            return;
        }

        // Applied only once the whole result is parsed, so a malformed result leaves the context untouched
        for (final var nonceInfo : nonceInfos) {
            applyContractNonce(prestateContext, nonceInfo);
        }
    }

    private static void applyContractNonce(final PrestateContext prestateContext, final ContractNonceInfo nonceInfo) {
        final var contractId = EntityId.of(nonceInfo.getContractId());
        if (EntityId.isEmpty(contractId)) {
            return;
        }
        prestateContext.addAccount(contractId);
        prestateContext.putPostNonce(contractId.getId(), nonceInfo.getNonce());
    }

    private void applyEthereumSenderNonce(
            final PrestateContext prestateContext, final PrestateContractResult contractResult) {
        if (!prestateContext.isEthereumCandidate()) {
            return;
        }

        final var payerAccountId = contractResult.payerAccountId();
        if (EntityId.isEmpty(payerAccountId)) {
            return;
        }

        final var ethereumTransaction = ethereumTransactionRepository.findPrestateTransaction(
                prestateContext.getConsensusTimestamp(), payerAccountId);
        if (ethereumTransaction == null) {
            return;
        }

        final var senderId = contractResult.senderId();
        if (!EntityId.isEmpty(senderId)) {
            prestateContext.addNonceDelta(senderId.getId(), 1L);
            final var nonce = ethereumTransaction.nonce();
            if (nonce != null) {
                prestateContext.putPostNonce(senderId.getId(), nonce + 1);
            }
        }

        authorizationExtractor.extractSigners(prestateContext, ethereumTransaction);
    }
}
