// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.hiero.mirror.web3.ApiEndpointName.PRESTATE;

import jakarta.inject.Named;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.rest.model.PrestateResponse;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.controller.PrestateProperties;
import org.hiero.mirror.web3.repository.projections.PrestateEntity;
import org.hiero.mirror.web3.service.model.PrestateRequest;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@Named
@RequiredArgsConstructor
@NullMarked
final class PrestateServiceImpl implements PrestateService {

    private static final long CONTRACT_INITIAL_NONCE = 1L;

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
        final var responseBuilder = new PrestateResponseBuilder(request.code(), diffMode, accounts.size());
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
                            prestateContext.postNonce(accountId, knownNonce(prestateContext, postEntity, true)),
                            postStorage.get(accountId));
                }
                continue;
            }

            final var preEntity = snapshot.preEntities().get(accountId);
            if (preEntity == null) {
                // An account that does not exist before the transaction, such as the recipient of a lazy create, has
                // no pre state. In diff mode it is reported as created when the transaction created it.
                continue;
            }

            final long knownNonce = knownNonce(prestateContext, preEntity, false);
            // Without diff mode every account reports its pre state, unless it was empty, and so does an account the
            // transaction deleted
            if (!diffMode || deleted) {
                responseBuilder.addPrestate(
                        preEntity,
                        balance.pre(),
                        prestateContext.preNonce(accountId, knownNonce),
                        preStorage.get(accountId));
                continue;
            }

            responseBuilder.addModified(
                    preEntity,
                    balance,
                    prestateContext.preNonce(accountId, knownNonce),
                    prestateContext.postNonce(accountId, knownNonce),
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
    private static boolean isDeletedThisTransaction(
            final @Nullable PrestateEntity entity, final long consensusTimestamp) {
        return entity != null && entity.deleted() && entity.timestampLower() == consensusTimestamp;
    }

    /**
     * The nonce after the transaction to report for an account the records of the transaction say nothing about. A
     * contract starts with nonce one and each contract it creates adds one, so its nonce is at least one more than the
     * number of creates it performed in the transaction that were not rolled back. For a contract the transaction
     * created, that is its exact nonce. An older contract reports its stored nonce when that is higher. The stored
     * nonce is not versioned, so for a contract that has created other contracts since the transaction it is the later
     * one. An account reports zero: its stored nonce moves with every Ethereum transaction it sends, so it says little
     * about the nonce at the time of the transaction.
     */
    private static long knownNonce(
            final PrestateContext prestateContext, final PrestateEntity entity, final boolean created) {
        if (!entity.isContract()) {
            return 0L;
        }

        final long minimumNonce =
                CONTRACT_INITIAL_NONCE + prestateContext.getNonceDeltas().getOrDefault(entity.id(), 0L);
        return created ? minimumNonce : Math.max(minimumNonce, entity.ethereumNonce());
    }
}
