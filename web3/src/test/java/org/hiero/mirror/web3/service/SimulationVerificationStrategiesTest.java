// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static com.hedera.node.app.service.contract.impl.exec.scope.AccountAuthorizingVerificationStrategy.withAdditionalPrimitiveStrategy;
import static com.hedera.node.app.service.contract.impl.exec.scope.VerificationStrategy.Decision.INVALID;
import static com.hedera.node.app.service.contract.impl.exec.scope.VerificationStrategy.Decision.VALID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.type;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.base.Key;
import com.hedera.hapi.node.base.KeyList;
import com.hedera.hapi.node.base.ThresholdKey;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.node.app.service.contract.impl.exec.scope.AccountAuthorizingVerificationStrategy;
import com.hedera.node.app.service.contract.impl.exec.scope.ActiveContractVerificationStrategy;
import com.hedera.node.app.service.contract.impl.exec.scope.HederaNativeOperations;
import com.hedera.node.app.service.contract.impl.exec.scope.VerificationStrategy;
import com.hedera.node.app.service.entityid.impl.AppEntityIdFactory;
import com.hedera.node.app.spi.key.KeyRequirement;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.stream.Stream;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hyperledger.besu.datatypes.Address;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class SimulationVerificationStrategiesTest {

    private static final long ACTIVE_CONTRACT_NUM = 1001L;
    private static final long OTHER_CONTRACT_NUM = 2002L;
    private static final Address ACTIVE_ADDRESS = Address.fromHexString("0x00000000000000000000000000000000000003e9");
    private static final Address OTHER_ADDRESS = Address.fromHexString("0x00000000000000000000000000000000000007d2");
    private static final Key ACTIVE_CONTRACT_KEY = Key.newBuilder()
            .contractID(ContractID.newBuilder().contractNum(ACTIVE_CONTRACT_NUM))
            .build();
    private static final Key OTHER_CONTRACT_KEY = Key.newBuilder()
            .contractID(ContractID.newBuilder().contractNum(OTHER_CONTRACT_NUM))
            .build();
    private static final Key DELEGATABLE_KEY = Key.newBuilder()
            .delegatableContractId(ContractID.newBuilder().contractNum(ACTIVE_CONTRACT_NUM))
            .build();
    private static final Key ED25519_KEY =
            Key.newBuilder().ed25519(Bytes.wrap(new byte[32])).build();
    private static final Key ECDSA_KEY =
            Key.newBuilder().ecdsaSecp256k1(Bytes.wrap(new byte[33])).build();

    private final EvmProperties evmProperties = new EvmProperties();
    private final AppEntityIdFactory entityIdFactory =
            new AppEntityIdFactory(evmProperties.getVersionedConfiguration());
    private final SimulationVerificationStrategies verificationStrategies =
            new SimulationVerificationStrategies(evmProperties);

    @Mock
    private HederaNativeOperations nativeOperations;

    @Mock
    private HandleContext handleContext;

    @BeforeEach
    void setup() {
        when(nativeOperations.entityIdFactory()).thenReturn(entityIdFactory);
    }

    @ParameterizedTest(name = "delegatable={0}, delegate permission={1}, EVM address={2}, active={3}")
    @CsvSource({
        "false, false, false, false, false",
        "false, false, false, true,  true",
        "false, false, true,  false, false",
        "false, false, true,  true,  true",
        "false, true,  false, false, false",
        "false, true,  false, true,  false",
        "false, true,  true,  false, false",
        "false, true,  true,  true,  false",
        "true,  false, false, false, false",
        "true,  false, false, true,  true",
        "true,  false, true,  false, false",
        "true,  false, true,  true,  true",
        "true,  true,  false, false, false",
        "true,  true,  false, true,  true",
        "true,  true,  true,  false, false",
        "true,  true,  true,  true,  true"
    })
    void verifiesContractKeys(
            final boolean delegatable,
            final boolean requiresDelegatePermission,
            final boolean evmAddress,
            final boolean activeContract,
            final boolean expected) {
        final var contractId = evmAddress
                ? ContractID.newBuilder()
                        .evmAddress(Bytes.wrap((activeContract ? ACTIVE_ADDRESS : OTHER_ADDRESS)
                                .getBytes()
                                .toArray()))
                        .build()
                : ContractID.newBuilder()
                        .contractNum(activeContract ? ACTIVE_CONTRACT_NUM : OTHER_CONTRACT_NUM)
                        .build();
        final var key = delegatable
                ? Key.newBuilder().delegatableContractId(contractId).build()
                : Key.newBuilder().contractID(contractId).build();
        final var strategy = verificationStrategies.activatingOnlyContractKeysFor(
                ACTIVE_ADDRESS, requiresDelegatePermission, nativeOperations);

        assertThat(strategy.decideForPrimitive(key)).isEqualTo(expected ? VALID : INVALID);
        assertThat(authorizes(strategy, key, null)).isEqualTo(expected);
        assertThat(authorizes(strategy, key, key)).isEqualTo(expected);
        verifyNoInteractions(handleContext);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptsCryptographicKeysWithoutSignatureVerification(final boolean requiresDelegatePermission) {
        final var strategy = verificationStrategies.activatingOnlyContractKeysFor(
                ACTIVE_ADDRESS, requiresDelegatePermission, nativeOperations);
        assertThat(strategy.decideForPrimitive(ED25519_KEY)).isEqualTo(VALID);
        assertThat(strategy.decideForPrimitive(ECDSA_KEY)).isEqualTo(VALID);
        assertThat(authorizes(strategy, ED25519_KEY, null)).isTrue();
        assertThat(authorizes(strategy, ECDSA_KEY, null)).isTrue();
        verifyNoInteractions(handleContext);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("keyLists")
    void evaluatesKeyLists(final String description, final Key key, final boolean expected) {
        final var strategy =
                verificationStrategies.activatingOnlyContractKeysFor(ACTIVE_ADDRESS, false, nativeOperations);

        assertThat(authorizes(strategy, key, null)).isEqualTo(expected);
        verifyNoInteractions(handleContext);
    }

    private static Stream<Arguments> keyLists() {
        return Stream.of(
                Arguments.of("empty list", keyList(), false),
                Arguments.of("active contract", keyList(ACTIVE_CONTRACT_KEY), true),
                Arguments.of("inactive contract", keyList(OTHER_CONTRACT_KEY), false),
                Arguments.of("all valid", keyList(ACTIVE_CONTRACT_KEY, ED25519_KEY, ECDSA_KEY), true),
                Arguments.of("inactive contract first", keyList(OTHER_CONTRACT_KEY, ED25519_KEY), false),
                Arguments.of("inactive contract last", keyList(ED25519_KEY, OTHER_CONTRACT_KEY), false),
                Arguments.of("nested valid list", keyList(keyList(ACTIVE_CONTRACT_KEY), ED25519_KEY), true),
                Arguments.of("nested invalid list", keyList(ED25519_KEY, keyList(OTHER_CONTRACT_KEY)), false),
                Arguments.of("nested empty list", keyList(ED25519_KEY, keyList()), false));
    }

    @ParameterizedTest
    @CsvSource({
        "-1, 0, false",
        "-1, 1, true",
        " 0, 0, false",
        " 0, 1, true",
        " 1, 0, false",
        " 1, 1, true",
        " 1, 2, true",
        " 2, 1, false",
        " 2, 2, true",
        " 3, 1, false",
        " 3, 2, true"
    })
    void evaluatesThresholds(final int threshold, final int validKeys, final boolean expected) {
        final var key = thresholdKey(
                threshold,
                validKeys > 0 ? ED25519_KEY : OTHER_CONTRACT_KEY,
                validKeys > 1 ? ACTIVE_CONTRACT_KEY : OTHER_CONTRACT_KEY);
        final var strategy =
                verificationStrategies.activatingOnlyContractKeysFor(ACTIVE_ADDRESS, false, nativeOperations);

        assertThat(authorizes(strategy, key, null)).isEqualTo(expected);
        verifyNoInteractions(handleContext);
    }

    @Test
    void rejectsEmptyAndMissingThresholdKeyLists() {
        final var strategy =
                verificationStrategies.activatingOnlyContractKeysFor(ACTIVE_ADDRESS, false, nativeOperations);
        final var missingKeys = Key.newBuilder()
                .thresholdKey(ThresholdKey.newBuilder().threshold(1))
                .build();

        assertThat(authorizes(strategy, missingKeys, null)).isFalse();
        assertThat(authorizes(strategy, thresholdKey(0), null)).isFalse();
        assertThat(authorizes(strategy, thresholdKey(1), null)).isFalse();
        verifyNoInteractions(handleContext);
    }

    @Test
    void evaluatesMixedNestedKeyListsAndThresholds() {
        final var strategy =
                verificationStrategies.activatingOnlyContractKeysFor(ACTIVE_ADDRESS, false, nativeOperations);
        final var validList = keyList(ACTIVE_CONTRACT_KEY, ED25519_KEY);
        final var invalidList = keyList(ACTIVE_CONTRACT_KEY, OTHER_CONTRACT_KEY);
        final var validThreshold = thresholdKey(1, OTHER_CONTRACT_KEY, validList);
        final var invalidThreshold = thresholdKey(2, ED25519_KEY, invalidList);

        assertThat(authorizes(strategy, validThreshold, null)).isTrue();
        assertThat(authorizes(strategy, invalidThreshold, null)).isFalse();
        assertThat(authorizes(strategy, keyList(ECDSA_KEY, validThreshold), null))
                .isTrue();
        assertThat(authorizes(strategy, keyList(ECDSA_KEY, invalidThreshold), null))
                .isFalse();
        assertThat(authorizes(strategy, thresholdKey(2, validThreshold, invalidThreshold), null))
                .isFalse();
        verifyNoInteractions(handleContext);
    }

    @Test
    void enforcesDelegatePermissionsInsideCompositeKeys() {
        final var strategy =
                verificationStrategies.activatingOnlyContractKeysFor(ACTIVE_ADDRESS, true, nativeOperations);
        assertThat(authorizes(strategy, keyList(ED25519_KEY, DELEGATABLE_KEY), null))
                .isTrue();
        assertThat(authorizes(strategy, keyList(ED25519_KEY, ACTIVE_CONTRACT_KEY), null))
                .isFalse();
        assertThat(authorizes(strategy, thresholdKey(2, ACTIVE_CONTRACT_KEY, DELEGATABLE_KEY, ED25519_KEY), null))
                .isTrue();
        assertThat(authorizes(strategy, thresholdKey(3, ACTIVE_CONTRACT_KEY, DELEGATABLE_KEY, ED25519_KEY), null))
                .isFalse();
        verifyNoInteractions(handleContext);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void returnsUpstreamStrategyTypes(final boolean requiresDelegatePermission) {
        final var strategy = verificationStrategies.activatingOnlyContractKeysFor(
                ACTIVE_ADDRESS, requiresDelegatePermission, nativeOperations);

        assertThat(strategy)
                .asInstanceOf(type(AccountAuthorizingVerificationStrategy.class))
                .returns(
                        entityIdFactory.newAccountId(ACTIVE_CONTRACT_NUM),
                        AccountAuthorizingVerificationStrategy::accountId)
                .extracting(AccountAuthorizingVerificationStrategy::primitiveStrategy)
                .asInstanceOf(type(ActiveContractVerificationStrategy.class))
                .returns(
                        entityIdFactory.newContractId(ACTIVE_CONTRACT_NUM),
                        ActiveContractVerificationStrategy::getActiveContractID)
                .returns(
                        Bytes.wrap(ACTIVE_ADDRESS.getBytes().toArray()),
                        ActiveContractVerificationStrategy::getActiveAddress)
                .returns(requiresDelegatePermission, ActiveContractVerificationStrategy::requiresDelegatePermission);
    }

    @Test
    void authorizesOnlySenderAccount() {
        final var strategy =
                verificationStrategies.activatingOnlyContractKeysFor(ACTIVE_ADDRESS, false, nativeOperations);

        assertThat(strategy.authorizesAccount(entityIdFactory.newAccountId(ACTIVE_CONTRACT_NUM)))
                .isTrue();
        assertThat(strategy.authorizesAccount(entityIdFactory.newAccountId(OTHER_CONTRACT_NUM)))
                .isFalse();
    }

    @Test
    void keepsAccountAuthorityWithAdditionalPrimitiveStrategy() {
        final var strategy =
                verificationStrategies.activatingOnlyContractKeysFor(ACTIVE_ADDRESS, true, nativeOperations);
        final var combined =
                withAdditionalPrimitiveStrategy(strategy, key -> OTHER_CONTRACT_KEY.equals(key) ? VALID : INVALID);

        assertThat(combined.authorizesAccount(entityIdFactory.newAccountId(ACTIVE_CONTRACT_NUM)))
                .isTrue();
        assertThat(combined.decideForPrimitive(OTHER_CONTRACT_KEY)).isEqualTo(VALID);
        assertThat(combined.decideForPrimitive(ACTIVE_CONTRACT_KEY)).isEqualTo(INVALID);
        assertThat(combined.decideForPrimitive(DELEGATABLE_KEY)).isEqualTo(VALID);
        assertThat(combined.decideForPrimitive(ED25519_KEY)).isEqualTo(VALID);
    }

    @ParameterizedTest(name = "cutoff offset from the contract number = {0}")
    @ValueSource(longs = {1L, 1_000_000L})
    void grandfathersOwnContractKeyForDelegatedCalls(final long offset) {
        evmProperties.setGrandfatherTokenNum(ACTIVE_CONTRACT_NUM + offset);
        when(nativeOperations.getAccount(any(ContractID.class))).thenReturn(accountWithKey(ACTIVE_CONTRACT_KEY));
        final var strategy =
                verificationStrategies.activatingOnlyContractKeysFor(ACTIVE_ADDRESS, true, nativeOperations);
        final var otherAccountId = entityIdFactory.newAccountId(OTHER_CONTRACT_NUM);

        assertThat(authorizes(strategy, ACTIVE_CONTRACT_KEY, null)).isTrue();
        // Everything but the contract's own key as a complete requirement keeps the standard rules
        assertThat(strategy.decideForPrimitive(ACTIVE_CONTRACT_KEY)).isEqualTo(INVALID);
        assertThat(authorizes(strategy, OTHER_CONTRACT_KEY, null)).isFalse();
        assertThat(authorizes(strategy, keyList(ACTIVE_CONTRACT_KEY), null)).isFalse();
        assertThat(authorizes(strategy, thresholdKey(1, ACTIVE_CONTRACT_KEY), null))
                .isFalse();
        assertThat(strategy.asRequirementTestIn(handleContext, null)
                        .test(KeyRequirement.forAccount(otherAccountId, ACTIVE_CONTRACT_KEY)))
                .isFalse();
        verifyNoInteractions(handleContext);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("ungrandfatheredOwnKeys")
    void doesNotGrandfatherOwnContractKey(
            final String description, final long grandfatherTokenNum, final Account account) {
        evmProperties.setGrandfatherTokenNum(grandfatherTokenNum);
        lenient().when(nativeOperations.getAccount(any(ContractID.class))).thenReturn(account);
        final var strategy =
                verificationStrategies.activatingOnlyContractKeysFor(ACTIVE_ADDRESS, true, nativeOperations);

        assertThat(authorizes(strategy, ACTIVE_CONTRACT_KEY, null)).isFalse();
        verifyNoInteractions(handleContext);
    }

    private static Stream<Arguments> ungrandfatheredOwnKeys() {
        final long enabled = ACTIVE_CONTRACT_NUM + 1L;
        return Stream.of(
                Arguments.of("disabled", 0L, accountWithKey(ACTIVE_CONTRACT_KEY)),
                Arguments.of("contract at the cutoff", ACTIVE_CONTRACT_NUM, accountWithKey(ACTIVE_CONTRACT_KEY)),
                Arguments.of(
                        "contract above the cutoff", ACTIVE_CONTRACT_NUM - 1L, accountWithKey(ACTIVE_CONTRACT_KEY)),
                Arguments.of("missing contract", enabled, null),
                Arguments.of("contract without a key", enabled, Account.DEFAULT),
                Arguments.of("cryptographic contract key", enabled, accountWithKey(ED25519_KEY)),
                Arguments.of("another contract's key", enabled, accountWithKey(OTHER_CONTRACT_KEY)),
                Arguments.of("delegatable own key", enabled, accountWithKey(DELEGATABLE_KEY)));
    }

    private static Account accountWithKey(final Key key) {
        return Account.newBuilder().key(key).build();
    }

    private boolean authorizes(final VerificationStrategy strategy, final Key key, final Key ethSenderKey) {
        return strategy.asRequirementTestIn(handleContext, ethSenderKey).test(KeyRequirement.forKey(key));
    }

    private static Key keyList(final Key... keys) {
        return Key.newBuilder().keyList(KeyList.newBuilder().keys(keys)).build();
    }

    private static Key thresholdKey(final int threshold, final Key... keys) {
        return Key.newBuilder()
                .thresholdKey(ThresholdKey.newBuilder()
                        .threshold(threshold)
                        .keys(KeyList.newBuilder().keys(keys)))
                .build();
    }
}
