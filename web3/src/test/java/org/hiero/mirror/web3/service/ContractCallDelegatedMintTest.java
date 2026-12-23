// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_FULL_PREFIX_SIGNATURE_FOR_PRECOMPILE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.web3.evm.utils.EvmTokenUtils.toAddress;

import com.hederahashgraph.api.proto.java.ContractID;
import com.hederahashgraph.api.proto.java.Key;
import java.math.BigInteger;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.web3.utils.BytecodeUtils;
import org.hiero.mirror.web3.web3j.generated.DelegatedMint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Covers a token whose supply key is the {@code CONTRACT_ID} of a proxy contract, minted through HTS by code the proxy
 * reaches with {@code DELEGATECALL}. This is the shape of a token manager proxy that delegates to an implementation
 * and a library.
 */
class ContractCallDelegatedMintTest extends AbstractContractCallServiceTest {

    private static final BigInteger INVALID_SIGNATURE =
            BigInteger.valueOf(INVALID_FULL_PREFIX_SIGNATURE_FOR_PRECOMPILE.protoOrdinal());
    private static final BigInteger MINT_AMOUNT = BigInteger.TEN;
    private static final BigInteger SUCCESSFUL = BigInteger.valueOf(SUCCESS.protoOrdinal());

    private long grandfatherTokenNum;
    private DelegatedMint implementation;
    private DelegatedMint library;

    @BeforeEach
    void deployDelegates() {
        grandfatherTokenNum = evmProperties.getGrandfatherTokenNum();
        // Deploying without persisting turns persistence off for later deployments, so these two go first
        implementation = testWeb3jService.deploy(DelegatedMint::deploy);
        library = testWeb3jService.deploy(DelegatedMint::deploy);
    }

    @AfterEach
    void restoreGrandfatherTokenNum() {
        evmProperties.setGrandfatherTokenNum(grandfatherTokenNum);
    }

    @Test
    void mintDirectlyWithOwnKey() throws Exception {
        final var proxy = testWeb3jService.deployWithoutPersist(DelegatedMint::deploy);
        final var proxyId = getEntityId(proxy.getContractAddress());
        final var ownKey = contractKey(proxyId);
        persistProxy(proxyId, ownKey);
        final var tokenAddress = persistToken(proxyId, ownKey);

        final var responseCode =
                proxy.call_mintDirect(tokenAddress, MINT_AMOUNT).send();

        assertThat(responseCode).isEqualTo(SUCCESSFUL);
    }

    @Test
    void mintThroughDelegatedImplementationAndLibraryWithOwnKey() throws Exception {
        final var proxy = testWeb3jService.deployWithoutPersist(DelegatedMint::deploy);
        final var proxyId = getEntityId(proxy.getContractAddress());
        final var ownKey = contractKey(proxyId);
        persistProxy(proxyId, ownKey);
        final var tokenAddress = persistToken(proxyId, ownKey);

        final var responseCode = proxy.call_mintNested(
                        implementation.getContractAddress(), library.getContractAddress(), tokenAddress, MINT_AMOUNT)
                .send();

        assertThat(responseCode).isEqualTo(SUCCESSFUL);
        verifyEthCallAndEstimateGas(
                proxy.send_mintNested(
                        implementation.getContractAddress(), library.getContractAddress(), tokenAddress, MINT_AMOUNT),
                proxy);
    }

    @Test
    void mintThroughDelegatedLibraryWithOwnKey() throws Exception {
        final var proxy = testWeb3jService.deployWithoutPersist(DelegatedMint::deploy);
        final var proxyId = getEntityId(proxy.getContractAddress());
        final var ownKey = contractKey(proxyId);
        persistProxy(proxyId, ownKey);
        final var tokenAddress = persistToken(proxyId, ownKey);

        final var responseCode = proxy.call_mintVia(library.getContractAddress(), tokenAddress, MINT_AMOUNT)
                .send();

        assertThat(responseCode).isEqualTo(SUCCESSFUL);
    }

    @ParameterizedTest(name = "grandfatherTokenNum offset from the proxy number = {0}")
    @ValueSource(longs = {Long.MIN_VALUE, 0L})
    void mintThroughDelegatedLibraryWithOwnKeyNotGrandfathered(final long offset) throws Exception {
        final var proxy = testWeb3jService.deployWithoutPersist(DelegatedMint::deploy);
        final var proxyId = getEntityId(proxy.getContractAddress());
        final var ownKey = contractKey(proxyId);
        persistProxy(proxyId, ownKey);
        final var tokenAddress = persistToken(proxyId, ownKey);
        // Either disabled, or an exclusive cutoff equal to the proxy's own number
        evmProperties.setGrandfatherTokenNum(offset == Long.MIN_VALUE ? 0L : proxyId.getNum() + offset);

        final var responseCode = proxy.call_mintVia(library.getContractAddress(), tokenAddress, MINT_AMOUNT)
                .send();

        assertThat(responseCode).isEqualTo(INVALID_SIGNATURE);
    }

    @Test
    void mintThroughDelegatedLibraryWithOtherProxyKey() throws Exception {
        final var proxy = testWeb3jService.deployWithoutPersist(DelegatedMint::deploy);
        final var proxyId = getEntityId(proxy.getContractAddress());
        persistProxy(proxyId, domainBuilder.key());
        final var tokenAddress = persistToken(proxyId, contractKey(proxyId));

        final var responseCode = proxy.call_mintVia(library.getContractAddress(), tokenAddress, MINT_AMOUNT)
                .send();

        assertThat(responseCode).isEqualTo(INVALID_SIGNATURE);
    }

    private static byte[] contractKey(final EntityId contractId) {
        return Key.newBuilder()
                .setContractID(ContractID.newBuilder()
                        .setShardNum(contractId.getShard())
                        .setRealmNum(contractId.getRealm())
                        .setContractNum(contractId.getNum()))
                .build()
                .toByteArray();
    }

    private void persistProxy(final EntityId proxyId, final byte[] key) {
        contractPersistCustomizable(
                BytecodeUtils.extractRuntimeBytecode(DelegatedMint.BINARY), proxyId, e -> e.key(key));
    }

    private String persistToken(final EntityId treasuryId, final byte[] supplyKey) {
        final var token = fungibleTokenCustomizable(
                t -> t.supplyKey(supplyKey).treasuryAccountId(treasuryId).kycKey(null));
        tokenAccountPersist(token.getTokenId(), treasuryId.getId());
        return toAddress(token.getTokenId()).toHexString();
    }
}
