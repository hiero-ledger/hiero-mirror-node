// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.hiero.mirror.web3.ApiEndpointName.PRESTATE;

import jakarta.inject.Named;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.rest.model.PrestateResponse;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.controller.PrestateProperties;
import org.hiero.mirror.web3.service.model.PrestateRequest;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@Named
@RequiredArgsConstructor
@NullMarked
final class PrestateServiceImpl implements PrestateService {

    private final PrestateBytecodeLoader bytecodeLoader;
    private final PrestateProperties prestateProperties;
    private final PrestateSnapshotLoader snapshotLoader;
    private final TouchedAccountCollector touchedAccountCollector;
    private final PrestateTransactionResolver transactionResolver;

    @Override
    public PrestateResponse processPrestateCall(final PrestateRequest prestateRequest) {
        return ContractCallContext.run(ctx -> {
            ctx.setApi(PRESTATE);
            final var resolved = transactionResolver.resolve(prestateRequest.transactionIdOrHashParameter());
            final var prestateContext = new PrestateContext(
                    prestateProperties,
                    resolved.consensusTimestamp(),
                    resolved.contractId(),
                    resolved.payerAccountId(),
                    prestateRequest,
                    resolved.transactionType());
            touchedAccountCollector.collect(prestateContext);
            return buildResponse(prestateContext);
        });
    }

    private PrestateResponse buildResponse(final PrestateContext prestateContext) {
        final var accounts = prestateContext.getAccounts();
        final var request = prestateContext.getPrestateRequest();
        final boolean diffMode = request.diffMode();
        final var responseBuilder = new PrestateResponseBuilder(diffMode, accounts.size());
        if (accounts.isEmpty()) {
            return responseBuilder.build();
        }

        final var snapshot = snapshotLoader.load(prestateContext);
        final long consensusTimestamp = prestateContext.getConsensusTimestamp();
        final var preStorage = prestateContext.getPreStorageByContract();
        final var postStorage = prestateContext.getPostStorageByContract();

        for (final var accountId : accounts) {
            final var balance = snapshot.balance(accountId);
            final var postEntity = snapshot.postEntities().get(accountId);
            final boolean deleted = isDeletedThisTransaction(postEntity, consensusTimestamp);

            if (snapshot.createdIds().contains(accountId)) {
                // A created account has no pre state. Its post state is only loaded in diff mode, and it is left out
                // when the transaction deleted it again.
                if (postEntity != null && !deleted) {
                    responseBuilder.addCreated(
                            postEntity,
                            balance.post(),
                            prestateContext.postNonce(accountId),
                            postStorage.get(accountId));
                }
                continue;
            }

            final var preEntity = snapshot.preEntities().get(accountId);
            if (preEntity == null) {
                continue;
            }

            // Without diff mode every account reports its pre state, and so does an account the transaction deleted
            if (!diffMode || deleted) {
                responseBuilder.addPrestate(
                        preEntity, balance.pre(), prestateContext.preNonce(accountId), preStorage.get(accountId));
                continue;
            }

            responseBuilder.addModified(
                    preEntity,
                    balance,
                    prestateContext.preNonce(accountId),
                    prestateContext.postNonce(accountId),
                    preStorage.get(accountId),
                    postStorage.get(accountId));
        }

        if (request.code()) {
            responseBuilder.setCode(bytecodeLoader.load(responseBuilder.contractIds()));
        }
        return responseBuilder.build();
    }

    /**
     * Whether the entity state at the transaction's consensus timestamp is a deletion performed by the transaction.
     */
    private static boolean isDeletedThisTransaction(final @Nullable Entity entity, final long consensusTimestamp) {
        if (entity == null || !Boolean.TRUE.equals(entity.getDeleted())) {
            return false;
        }
        final var deletedAt = entity.getTimestampLower();
        return deletedAt != null && deletedAt == consensusTimestamp;
    }
}
