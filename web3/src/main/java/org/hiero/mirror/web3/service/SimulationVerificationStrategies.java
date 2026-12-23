// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import com.hedera.hapi.node.base.Key;
import com.hedera.node.app.service.contract.impl.exec.scope.AccountAuthorizingVerificationStrategy;
import com.hedera.node.app.service.contract.impl.exec.scope.ActiveContractVerificationStrategy;
import com.hedera.node.app.service.contract.impl.exec.scope.DefaultVerificationStrategies;
import com.hedera.node.app.service.contract.impl.exec.scope.HederaNativeOperations;
import com.hedera.node.app.service.contract.impl.exec.scope.VerificationStrategies;
import com.hedera.node.app.service.contract.impl.exec.scope.VerificationStrategy;
import com.hedera.node.app.spi.key.KeyRequirement;
import com.hedera.node.app.spi.key.KeyRequirement.ExplicitKey;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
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
 * {@link AccountAuthorizingVerificationStrategy} over an {@link ActiveContractVerificationStrategy}, because upstream
 * matches on those types to rebind account authority for qualified delegates, to keep it when adding an alternative
 * primitive strategy, and to apply key activation exceptions. A strategy of any other type silently skips those paths.
 *
 * <p>Consensus node 0.79.4 grandfathers delegated HTS operations on token role keys that existed before 0.79 (its
 * {@code contracts.grandfatherTokenNum}), and the pinned library does not carry that exception. Until it does, the
 * strategy approximates it. See {@link SimulationContractVerificationStrategy}.
 */
@NullMarked
@RequiredArgsConstructor
final class SimulationVerificationStrategies implements VerificationStrategies {

    private static final VerificationStrategies DEFAULT_VERIFICATION_STRATEGIES = new DefaultVerificationStrategies();

    private final EvmProperties evmProperties;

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
                accountId,
                new SimulationContractVerificationStrategy(activeContractStrategy, evmProperties, nativeOperations));
    }

    /**
     * Applies the consensus node's active contract rules to contract keys and accepts every cryptographic key, since a
     * simulation carries no signatures to verify them against.
     *
     * <p>It also accepts a {@code CONTRACT_ID} key when delegated code calls HTS, provided the key is a complete
     * requirement, names the active contract by number, equals that contract's own key, and the contract's number is
     * below {@link EvmProperties#getGrandfatherTokenNum()}. Consensus node 0.79.4 applies its cutoff to the target
     * token and only to existing token role keys. Neither is visible here, so the cutoff is applied to the contract,
     * since a token below the cutoff could only be created with the key of a contract that is also below it. This
     * exception is therefore wider than the consensus node's for an old contract acting on a newer token, and narrower
     * for an old token whose role key was later changed to a newer contract.
     */
    private static final class SimulationContractVerificationStrategy extends ActiveContractVerificationStrategy {

        private final EvmProperties evmProperties;
        private final HederaNativeOperations nativeOperations;

        private SimulationContractVerificationStrategy(
                final ActiveContractVerificationStrategy activeContractStrategy,
                final EvmProperties evmProperties,
                final HederaNativeOperations nativeOperations) {
            super(
                    activeContractStrategy.getActiveContractID(),
                    activeContractStrategy.getActiveAddress(),
                    activeContractStrategy.requiresDelegatePermission(),
                    UseTopLevelSigs.NO);
            this.evmProperties = evmProperties;
            this.nativeOperations = nativeOperations;
        }

        @Override
        public Decision decideForPrimitive(final Key key) {
            return switch (key.key().kind()) {
                case CONTRACT_ID, DELEGATABLE_CONTRACT_ID -> super.decideForPrimitive(key);
                default -> Decision.VALID;
            };
        }

        @Override
        public Decision decideForPrimitive(final KeyRequirement requirement, final Key key) {
            return isGrandfatheredOwnKey(requirement, key) ? Decision.VALID : decideForPrimitive(key);
        }

        private boolean isGrandfatheredOwnKey(final KeyRequirement requirement, final Key key) {
            if (!requiresDelegatePermission() || !key.hasContractID()) {
                return false;
            }
            // A key nested in a key list or threshold, an account's key and an alternative get the standard rules
            if (!(requirement instanceof ExplicitKey(var requiredKey)) || !key.equals(requiredKey)) {
                return false;
            }
            final var activeContractId = getActiveContractID();
            if (!activeContractId.hasContractNum()
                    || activeContractId.contractNumOrThrow() >= evmProperties.getGrandfatherTokenNum()) {
                return false;
            }
            final var ownKey = Key.newBuilder().contractID(activeContractId).build();
            if (!ownKey.equals(key)) {
                return false;
            }
            final var activeContract = nativeOperations.getAccount(activeContractId);
            return activeContract != null && ownKey.equals(activeContract.key());
        }
    }
}
