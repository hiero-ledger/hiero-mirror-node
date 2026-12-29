// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import com.hedera.hapi.node.base.Key;
import com.hedera.node.app.service.contract.impl.exec.scope.AccountAuthorizingVerificationStrategy;
import com.hedera.node.app.service.contract.impl.exec.scope.ActiveContractVerificationStrategy;
import com.hedera.node.app.service.contract.impl.exec.scope.DefaultVerificationStrategies;
import com.hedera.node.app.service.contract.impl.exec.scope.HederaNativeOperations;
import com.hedera.node.app.service.contract.impl.exec.scope.VerificationStrategies;
import com.hedera.node.app.service.contract.impl.exec.scope.VerificationStrategy;
import org.hyperledger.besu.datatypes.Address;
import org.jspecify.annotations.NullMarked;

/**
 * Verification strategies for standalone contract simulation that enforce active contract key checks
 * ({@code CONTRACT_ID} and {@code DELEGATABLE_CONTRACT_ID}) like the consensus node while treating cryptographic
 * keys as valid. This ensures that when a contract (such as a DEX router) calls HTS {@code transferToken} to debit
 * another contract whose key is its own {@code CONTRACT_ID}, {@code ApprovalSwitchHelper} recognizes that the
 * caller does not hold an active signature for that contract and switches the debit to an allowance spend
 * ({@code isApproval = true}).
 *
 * <p>The returned strategy keeps the shape {@link DefaultVerificationStrategies} produces, an
 * {@link AccountAuthorizingVerificationStrategy} over an {@link ActiveContractVerificationStrategy}, because the
 * consensus node matches on those types to rebind account authority for qualified delegates, to keep it when adding
 * an alternative primitive strategy, and to let delegated code use a token role key that names the executing contract
 * for tokens numbered below {@code contracts.grandfatherTokenNum}. A strategy of any other type silently skips those
 * paths.
 */
@NullMarked
final class SimulationVerificationStrategies implements VerificationStrategies {

    private static final VerificationStrategies DEFAULT_VERIFICATION_STRATEGIES = new DefaultVerificationStrategies();

    @Override
    public VerificationStrategy activatingOnlyContractKeysFor(
            final Address sender,
            final boolean requiresDelegatePermission,
            final HederaNativeOperations nativeOperations) {
        final var strategy = DEFAULT_VERIFICATION_STRATEGIES.activatingOnlyContractKeysFor(
                sender, requiresDelegatePermission, nativeOperations);
        if (!(strategy instanceof AccountAuthorizingVerificationStrategy(var accountId, var primitiveStrategy)
                && primitiveStrategy instanceof ActiveContractVerificationStrategy activeContractStrategy)) {
            throw new IllegalStateException("Unsupported default verification strategy "
                    + strategy.getClass().getName());
        }
        return new AccountAuthorizingVerificationStrategy(
                accountId, new SimulationContractVerificationStrategy(activeContractStrategy));
    }

    /**
     * Applies the consensus node's active contract rules to contract keys and accepts every cryptographic key, since a
     * simulation carries no signatures to verify them against.
     */
    private static final class SimulationContractVerificationStrategy extends ActiveContractVerificationStrategy {

        private SimulationContractVerificationStrategy(
                final ActiveContractVerificationStrategy activeContractStrategy) {
            super(
                    activeContractStrategy.getActiveContractID(),
                    activeContractStrategy.getActiveAddress(),
                    activeContractStrategy.requiresDelegatePermission(),
                    UseTopLevelSigs.NO);
        }

        @Override
        public Decision decideForPrimitive(final Key key) {
            return switch (key.key().kind()) {
                case CONTRACT_ID, DELEGATABLE_CONTRACT_ID -> super.decideForPrimitive(key);
                default -> Decision.VALID;
            };
        }
    }
}
