// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static org.assertj.core.api.AssertionsForClassTypes.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static org.hiero.mirror.common.domain.entity.EntityType.CONTRACT;
import static org.hiero.mirror.common.domain.transaction.TransactionType.FILECREATE;
import static org.hiero.mirror.common.util.DomainUtils.toEvmAddress;
import static org.hiero.mirror.web3.convert.BytesDecoder.hexToBytes;
import static org.hiero.mirror.web3.evm.config.EvmConfiguration.CACHE_MANAGER_EXCHANGE_RATES_SYSTEM_FILE;
import static org.hiero.mirror.web3.evm.utils.EvmTokenUtils.entityIdFromEvmAddress;
import static org.hiero.mirror.web3.evm.utils.EvmTokenUtils.toAddress;
import static org.hiero.mirror.web3.service.model.CallServiceParameters.CallType.ETH_CALL;
import static org.hiero.mirror.web3.service.model.CallServiceParameters.CallType.ETH_ESTIMATE_GAS;
import static org.hiero.mirror.web3.utils.Constants.CALL_URI;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.ESTIMATE_GAS_ERROR_MESSAGE;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.TRANSACTION_GAS_LIMIT;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.isWithinExpectedGasRange;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import com.google.common.collect.Range;
import com.google.protobuf.ByteString;
import com.hedera.cryptography.libsecp256k1.ContextualLibsecp256k1;
import com.hedera.cryptography.libsecp256k1.Libsecp256k1;
import com.hedera.hapi.node.base.TimestampSeconds;
import com.hedera.hapi.node.transaction.ExchangeRate;
import com.hedera.hapi.node.transaction.ExchangeRateSet;
import com.hedera.services.utils.EntityIdUtils;
import com.hederahashgraph.api.proto.java.Key;
import com.swirlds.state.State;
import jakarta.annotation.Resource;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.tuweni.bytes.Bytes;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.util.encoders.Hex;
import org.hiero.base.utility.CommonUtils;
import org.hiero.mirror.common.domain.balance.AccountBalance;
import org.hiero.mirror.common.domain.balance.TokenBalance;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.entity.EntityType;
import org.hiero.mirror.common.domain.entity.NftAllowance;
import org.hiero.mirror.common.domain.entity.TokenAllowance;
import org.hiero.mirror.common.domain.schedule.Schedule;
import org.hiero.mirror.common.domain.token.Nft;
import org.hiero.mirror.common.domain.token.Token;
import org.hiero.mirror.common.domain.token.TokenAccount;
import org.hiero.mirror.common.domain.token.TokenFreezeStatusEnum;
import org.hiero.mirror.common.domain.token.TokenKycStatusEnum;
import org.hiero.mirror.common.domain.token.TokenTypeEnum;
import org.hiero.mirror.common.domain.transaction.RecordFile;
import org.hiero.mirror.common.tableusage.EndpointContext;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.evm.utils.EvmTokenUtils;
import org.hiero.mirror.web3.exception.MirrorEvmTransactionException;
import org.hiero.mirror.web3.service.model.CallServiceParameters.CallType;
import org.hiero.mirror.web3.service.model.ContractDebugParameters;
import org.hiero.mirror.web3.service.model.ContractExecutionParameters;
import org.hiero.mirror.web3.service.model.ContractExecutionResult;
import org.hiero.mirror.web3.utils.ContractFunctionProviderRecord;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.hiero.mirror.web3.web3j.TestWeb3jService;
import org.hiero.mirror.web3.web3j.TestWeb3jService.Web3jTestConfiguration;
import org.hyperledger.besu.datatypes.Address;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Import;
import org.web3j.protocol.core.RemoteFunctionCall;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.tx.Contract;
import org.web3j.utils.Numeric;

@Import(Web3jTestConfiguration.class)
public abstract class AbstractContractCallServiceTest extends Web3IntegrationTest {

    protected static final long DEFAULT_ACCOUNT_BALANCE = 100_000_000_000_000_000L;
    protected static final long DEFAULT_SMALL_ACCOUNT_BALANCE = 1_000_000L;
    protected static final long DEFAULT_TOKEN_BALANCE = 100;
    protected static final BigInteger DEFAULT_SERIAL_NUMBER = BigInteger.ONE;
    protected static final List<BigInteger> DEFAULT_SERIAL_NUMBERS_LIST = List.of(DEFAULT_SERIAL_NUMBER);
    protected static final BigInteger INVALID_SERIAL_NUMBER = BigInteger.valueOf(Long.MAX_VALUE);
    protected static final int DEFAULT_DECIMALS = 12;
    protected static final long DEFAULT_TOKEN_SUPPLY = 1000L;
    protected static final long DEFAULT_AMOUNT_GRANTED = 10L;
    protected static final BigInteger DEFAULT_TOKEN_AIRDROP_AMOUNT = BigInteger.TEN;
    protected static final BigInteger DEFAULT_FEE_AMOUNT = BigInteger.valueOf(100L);
    protected static final BigInteger DEFAULT_DENOMINATOR_VALUE = BigInteger.valueOf(100L);
    protected static final BigInteger DEFAULT_NUMERATOR_VALUE = BigInteger.valueOf(20L);
    protected static final BigInteger DEFAULT_FEE_MIN_VALUE = BigInteger.valueOf(1L);
    protected static final BigInteger DEFAULT_FEE_MAX_VALUE = BigInteger.valueOf(1000L);
    protected static final String ED_25519 = "Ed25519";
    protected static final BigInteger DEFAULT_TINYBAR_VALUE = BigInteger.ZERO;

    @Resource
    protected TestWeb3jService testWeb3jService;

    @Resource
    protected EvmProperties evmProperties;

    @Resource
    protected State state;

    @Resource
    protected ContractExecutionService contractExecutionService;

    protected RecordFile genesisRecordFile;
    protected Entity treasuryEntity;
    protected String treasuryAddress;

    private static final long EXCHANGE_RATE_EXPIRY_SECONDS = 4_102_444_800L;

    @Resource(name = CACHE_MANAGER_EXCHANGE_RATES_SYSTEM_FILE)
    private CacheManager exchangeRatesCacheManager;

    public static Key getKeyWithDelegatableContractId(final Contract contract) {
        final var contractAddress = Address.fromHexString(contract.getContractAddress());

        return Key.newBuilder()
                .setDelegatableContractId(EntityIdUtils.contractIdFromEvmAddress(contractAddress))
                .build();
    }

    public static Key getKeyWithContractId(final Contract contract) {
        final var contractAddress = Address.fromHexString(contract.getContractAddress());

        return Key.newBuilder()
                .setContractID(EntityIdUtils.contractIdFromEvmAddress(contractAddress))
                .build();
    }

    /**
     * @param messageHash - message to be signed
     * @param privateKey  - private key used to sign the message
     */
    // Sign message with ECDSA private key
    protected static byte[] signMessageECDSA(final byte[] messageHash, final byte[] privateKey) {
        final var lib = ContextualLibsecp256k1.getInstance();
        final var secretKey = Numeric.toBytesPadded(new BigInteger(1, privateKey), Libsecp256k1.SECRET_KEY_BYTES);
        final var signature = new byte[Libsecp256k1.RECOVERABLE_SIGNATURE_BYTES];
        if (lib.secp256k1EcdsaSignRecoverable(
                        MemorySegment.ofArray(signature),
                        MemorySegment.ofArray(messageHash),
                        MemorySegment.ofArray(secretKey),
                        MemorySegment.NULL,
                        MemorySegment.NULL)
                != 1) {
            throw new IllegalArgumentException("Could not sign message");
        }

        final var compactSig = new byte[64];
        final var recId = new int[1];
        if (lib.secp256k1EcdsaRecoverableSignatureSerializeCompact(
                        MemorySegment.ofArray(compactSig),
                        MemorySegment.ofArray(recId),
                        MemorySegment.ofArray(signature))
                != 1) {
            throw new IllegalArgumentException("Could not serialize signature");
        }

        final var result = new byte[65];
        System.arraycopy(compactSig, 0, result, 0, 64);
        result[64] = (byte) (recId[0] + 27);
        return result;
    }

    /**
     * Signs message with ED25519 private key
     *
     * @param msg        - message to be signed
     * @param privateKey - private key used to sign the message
     */
    protected static byte[] signBytesED25519(final byte[] msg, final PrivateKey privateKey)
            throws InvalidKeyException, SignatureException, NoSuchAlgorithmException {
        Signature signature = Signature.getInstance(ED_25519);
        signature.initSign(privateKey);
        signature.update(msg);
        return signature.sign();
    }

    /**
     * Returns the evm address in proper format with Upper and Lower case for the letters
     *
     * @param address - address bytes to be converted into readable evm address
     */
    protected static com.esaulpaugh.headlong.abi.Address asHeadlongAddress(final byte[] address) {
        final var addressBytes = Bytes.wrap(address);
        final var addressAsInteger = addressBytes.toUnsignedBigInteger();
        return com.esaulpaugh.headlong.abi.Address.wrap(
                com.esaulpaugh.headlong.abi.Address.toChecksumAddress(addressAsInteger));
    }

    @BeforeEach
    protected void setup() {
        treasuryAddress = toAddress(systemEntity.treasuryAccount().getId()).toHexString();
        genesisRecordFile =
                domainBuilder.recordFile().customize(f -> f.index(0L)).persist();
        treasuryEntity = domainBuilder
                .entity(systemEntity.treasuryAccount())
                .customize(e -> e
                        // The balance should not be set to max value 5000000000000000000L, because if we use it as a
                        // node operator it would not be able to receive rewards and can cause failures
                        .balance(1000000000000000000L)
                        .createdTimestamp(genesisRecordFile.getConsensusStart())
                        .timestampRange(Range.atLeast(genesisRecordFile.getConsensusStart())))
                .persist();
        domainBuilder
                .entity(systemEntity.networkAdminFeeAccount())
                .customize(e -> e.createdTimestamp(genesisRecordFile.getConsensusStart())
                        .timestampRange(Range.atLeast(genesisRecordFile.getConsensusStart())))
                .persist();
        domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(
                                treasuryEntity.getCreatedTimestamp(), treasuryEntity.toEntityId()))
                        .balance(treasuryEntity.getBalance()))
                .persist();
        persistRewardAccounts();

        EndpointContext.setCurrentEndpoint(CALL_URI);
    }

    @AfterEach
    void cleanup() {
        testWeb3jService.reset();
        EndpointContext.clearCurrentEndpoint();
    }

    protected long gasUsedAfterExecution(final ContractExecutionParameters serviceParameters) {
        try {
            return contractExecutionService
                    .callContract(serviceParameters)
                    .functionResult()
                    .gasUsed();
        } catch (MirrorEvmTransactionException e) {
            // Some tests expect to fail but still want to capture the gas used
            return e.getResult().gasUsed();
        }
    }

    protected ContractExecutionResult verifyEthCallAndEstimateGas(
            final RemoteFunctionCall<TransactionReceipt> functionCall, final Contract contract) {
        final var executionResult =
                contractExecutionService.processCall(getContractExecutionParameters(functionCall, contract), _ -> {});

        testWeb3jService.setEstimateGas(true);
        final AtomicLong estimateGasUsedResult = new AtomicLong();
        // Verify eth_call
        assertDoesNotThrow(
                () -> estimateGasUsedResult.set(functionCall.send().getGasUsed().longValue()));

        // Verify eth_estimateGas
        assertThat(isWithinExpectedGasRange(estimateGasUsedResult.get(), executionResult.gasUsed()))
                .withFailMessage(ESTIMATE_GAS_ERROR_MESSAGE, estimateGasUsedResult.get(), executionResult.gasUsed())
                .isTrue();

        return executionResult;
    }

    protected <T extends Exception> void verifyEstimateGasRevertExecution(
            final RemoteFunctionCall<TransactionReceipt> functionCall,
            final String exceptionMessage,
            Class<T> exceptionClass) {

        testWeb3jService.setEstimateGas(true);
        // Verify estimate reverts with proper message
        assertThatThrownBy(functionCall::send).isInstanceOf(exceptionClass).hasMessage(exceptionMessage);
    }

    protected ContractExecutionResult verifyEthCallAndEstimateGasWithValue(
            final RemoteFunctionCall<TransactionReceipt> functionCall,
            final Contract contract,
            final Address payerAddress,
            final long value) {
        final var executionResult = contractExecutionService.processCall(
                getContractExecutionParameters(functionCall, contract, payerAddress, value), _ -> {});

        testWeb3jService.setEstimateGas(true);
        final AtomicLong estimateGasUsedResult = new AtomicLong();
        // Verify ethCall
        assertDoesNotThrow(
                () -> estimateGasUsedResult.set(functionCall.send().getGasUsed().longValue()));

        // Verify estimateGas
        assertThat(isWithinExpectedGasRange(estimateGasUsedResult.get(), executionResult.gasUsed()))
                .withFailMessage(ESTIMATE_GAS_ERROR_MESSAGE, estimateGasUsedResult.get(), executionResult.gasUsed())
                .isTrue();

        return executionResult;
    }

    protected ContractExecutionParameters getContractExecutionParameters(
            final RemoteFunctionCall<?> functionCall, final Contract contract) {
        return getContractExecutionParameters(functionCall, contract, Address.ZERO, 0L);
    }

    protected ContractExecutionParameters getContractExecutionParameters(
            final Bytes bytesHex,
            final Address receiver,
            final Address payerAddress,
            final long value,
            final CallType callType) {
        return getContractExecutionParameters(String.valueOf(bytesHex), receiver, payerAddress, value, callType);
    }

    protected ContractExecutionParameters getContractExecutionParameters(
            final String dataHex, final Address receiver, final Address payerAddress, final long value) {
        return getContractExecutionParameters(dataHex, receiver, payerAddress, value, ETH_CALL);
    }

    protected ContractExecutionParameters getContractExecutionParameters(
            final String dataHex,
            final Address receiverAddress,
            final Address senderAddress,
            final long value,
            final CallType callType) {
        return getContractExecutionParameters(
                dataHex, receiverAddress, senderAddress, value, callType, TRANSACTION_GAS_LIMIT);
    }

    protected ContractExecutionParameters getContractExecutionParameters(
            final String dataHex,
            final Address receiverAddress,
            final Address senderAddress,
            final long value,
            final CallType callType,
            final long gas) {
        return ContractExecutionParameters.builder()
                .block(testWeb3jService.getBlockType())
                .callData(hexToBytes(dataHex))
                .callType(callType)
                .gas(gas)
                .gasPrice(0L)
                .isEstimate(callType == ETH_ESTIMATE_GAS)
                .isStatic(false)
                .receiver(receiverAddress)
                .sender(senderAddress)
                .value(value)
                .build();
    }

    protected ContractExecutionParameters getContractExecutionParameters(
            final RemoteFunctionCall<?> functionCall,
            final Contract contract,
            final Address payerAddress,
            final long value) {
        return getContractExecutionParameters(
                functionCall.encodeFunctionCall(),
                Address.fromHexString(contract.getContractAddress()),
                payerAddress,
                value);
    }

    protected ContractCallRequest getContractCallRequest(
            final RemoteFunctionCall<?> functionCall, final Contract contract) {
        return getContractCallRequest(functionCall, contract, Address.ZERO, 0L);
    }

    /** The API request of {@link #getContractExecutionParameters(RemoteFunctionCall, Contract, Address, long)}. */
    protected ContractCallRequest getContractCallRequest(
            final RemoteFunctionCall<?> functionCall,
            final Contract contract,
            final Address payerAddress,
            final long value) {
        final var request = new ContractCallRequest();
        request.setData(functionCall.encodeFunctionCall());
        request.setFrom(payerAddress.toHexString());
        request.setGas(TRANSACTION_GAS_LIMIT);
        request.setTo(contract.getContractAddress());
        request.setValue(value);
        return request;
    }

    /**
     * Persists entity of type token in the entity db table. Entity table contains properties common for all entities on
     * the network (tokens, accounts, smart contracts, topics)
     */
    protected Entity tokenEntityPersist() {
        return domainBuilder.entity().customize(e -> e.type(EntityType.TOKEN)).persist();
    }

    /**
     * Persists entity of type token in the entity db table with a specified auto renew account. Entity table contains
     * properties common for all entities on the network (tokens, accounts, smart contracts, topics)
     *
     * @param autoRenewAccount - the auto renew account to be set in the entity record
     */
    protected Entity tokenEntityPersistWithAutoRenewAccount(final Entity autoRenewAccount) {
        return domainBuilder
                .entity()
                .customize(e -> e.type(EntityType.TOKEN).autoRenewAccountId(autoRenewAccount.getId()))
                .persist();
    }

    /**
     * Method used to persist  Token with no specific customization
     *
     * @return Token object that is persisted in db
     */
    protected Token fungibleTokenPersist() {
        return fungibleTokenCustomizable(t -> {});
    }

    /**
     * Method used to persist Token with treasury account as specific customization
     *
     * @param treasuryEntityId - the treasuryEntityId that has to be set in the token
     * @return Token object that is persisted in db
     */
    protected Token fungibleTokenPersistWithTreasuryAccount(final EntityId treasuryEntityId) {
        return fungibleTokenCustomizable(t -> t.treasuryAccountId(treasuryEntityId));
    }

    /**
     * Method used to persist Token with token entity id and additional customization provided in the customizer
     *
     * @param customizer - the consumer used to customize the token
     * @return Token object which is persisted in the database
     */
    protected Token fungibleTokenCustomizable(final Consumer<Token.TokenBuilder<?, ?>> customizer) {
        final var tokenEntity =
                domainBuilder.entity().customize(e -> e.type(EntityType.TOKEN)).persist();

        return domainBuilder
                .token()
                .customize(t -> {
                    t.tokenId(tokenEntity.getId()).type(TokenTypeEnum.FUNGIBLE_COMMON);
                    customizer.accept(t); // Apply any customizations provided
                })
                .persist();
    }

    /**
     * Creates fungible token in the token db table. The token table stores the properties specific for tokens and each
     * record refers to another one in the entity table, which has the properties common for all entities.
     *
     * @param tokenEntity     The entity from the entity db table related to the created token table record
     * @param treasuryAccount The account holding the initial token supply
     */
    protected Token fungibleTokenPersist(final Entity tokenEntity, final Entity treasuryAccount) {
        return domainBuilder
                .token()
                .customize(t -> t.tokenId(tokenEntity.getId())
                        .type(TokenTypeEnum.FUNGIBLE_COMMON)
                        .treasuryAccountId(treasuryAccount.toEntityId()))
                .persist();
    }

    /**
     * Persists non-fungible token in the token db table.
     *
     * @param tokenEntity     The entity from the entity db table related to the token
     * @param treasuryAccount - The treasury account to be set in the token
     */
    protected Token nonFungibleTokenPersist(final Entity tokenEntity, final Entity treasuryAccount) {
        return domainBuilder
                .token()
                .customize(t -> t.tokenId(tokenEntity.getId())
                        .type(TokenTypeEnum.NON_FUNGIBLE_UNIQUE)
                        .treasuryAccountId(treasuryAccount.toEntityId()))
                .persist();
    }

    /**
     * Persists a non-fungible token entity.
     *
     * @return Token object persisted in the database.
     */
    protected Token nonFungibleTokenPersist() {
        return nonFungibleTokenCustomizable(t -> {});
    }

    /**
     * Persists a non-fungible token with a specific treasury account.
     *
     * @param treasuryEntityId The treasury account ID.
     * @return Token object persisted in the database.
     */
    protected Token nonFungibleTokenPersistWithTreasury(final EntityId treasuryEntityId) {
        return nonFungibleTokenCustomizable(t -> t.treasuryAccountId(treasuryEntityId));
    }

    /**
     * Method used to persist non-fungible token with token id and customization provided in the customizer object
     *
     * @param customizer the consumer used to customize the Token
     * @return Token object that is persisted in the database
     */
    protected Token nonFungibleTokenCustomizable(Consumer<Token.TokenBuilder<?, ?>> customizer) {
        final var nft = tokenEntityPersist();

        return domainBuilder
                .token()
                .customize(t -> {
                    t.tokenId(nft.getId()).type(TokenTypeEnum.NON_FUNGIBLE_UNIQUE);
                    customizer.accept(t);
                })
                .persist();
    }

    /**
     * Creates and persists an NFT entity.
     *
     * @param customizer Consumer to customize NFT attributes.
     */
    protected Nft nftPersistCustomizable(final Consumer<Nft.NftBuilder<?, ?>> customizer) {
        return domainBuilder
                .nft()
                .customize(n -> {
                    n.serialNumber(DEFAULT_SERIAL_NUMBER.longValue());
                    customizer.accept(n);
                })
                .persist();
    }

    /**
     * Method used to persist non-fungible Token with treasury account and Nft with account id, token id and spender as
     * specific customization
     *
     * @param treasury  the treasury account with which the non-fungible token is persisted
     * @param accountId the account id with which the Nft is persisted
     * @param spender   the spender with which the Nft is persisted
     * @return Token object that is persisted in the database
     */
    protected Token nftPersist(final EntityId treasury, final EntityId accountId, final EntityId spender) {
        final var token = nonFungibleTokenPersistWithTreasury(treasury);
        nftPersistCustomizable(
                n -> n.accountId(accountId).tokenId(token.getTokenId()).spender(spender.getId()));
        return token;
    }

    /**
     * Persists token allowance which allows an account(spender) to spend a specific amount of tokens on behalf of
     * another account(owner)
     *
     * @param customizer the consumer used to customize the TokenAllowance
     * @return TokenAllowance object that is persisted in the database
     */
    protected TokenAllowance tokenAllowancePersistCustomizable(
            final Consumer<TokenAllowance.TokenAllowanceBuilder<?, ?>> customizer) {
        return domainBuilder.tokenAllowance().customize(customizer).persist();
    }

    /**
     * Method used to persist TokenAllowance object with token id, spender id, DEFAULT_AMOUNT_GRANTED and owner id as
     * specific customizations
     *
     * @param spenderId the spender id with which the TokenAllowance is persisted
     * @param ownerId   the owner id with which the TokenAllowance is persisted
     * @param tokenId   the token id with which the TokenAllowance is persisted
     */
    protected void tokenAllowancePersist(final long spenderId, final long ownerId, final long tokenId) {
        tokenAllowancePersistCustomizable(ta -> ta.tokenId(tokenId)
                .spender(spenderId)
                .amount(DEFAULT_AMOUNT_GRANTED)
                .owner(ownerId));
    }

    /**
     * Method used to persist NftAllowance with specific customization provided in the customizer object
     *
     * @param customizer the consumer used to customize the NftAllowance
     */
    protected void nftAllowancePersistCustomizable(final Consumer<NftAllowance.NftAllowanceBuilder<?, ?>> customizer) {
        domainBuilder.nftAllowance().customize(customizer).persist();
    }

    /**
     * This method creates nft allowance for all instances of a specific token type (approvedForAll). The allowance
     * allows the spender to transfer NFTs on the owner's behalf.
     *
     * @param tokenId   the NFT tokenId for which the allowance is created
     * @param owner     the account owning the NFT. In this case he is payer as well
     * @param spenderId the account allowed to transfer the NFT on owner's behalf
     */
    protected void nftAllowancePersist(final long tokenId, final long spenderId, final EntityId owner) {
        nftAllowancePersistCustomizable(a -> a.tokenId(tokenId)
                .spender(spenderId)
                .owner(owner.getId())
                .payerAccountId(owner)
                .approvedForAll(true));
    }

    /**
     * Creates entity of type account in the entity db table. The entity table stores the properties common for all type
     * of entities.
     */
    protected Entity accountEntityPersist() {
        final var accountBalance = getDefaultAccountBalance();
        return accountEntityPersistCustomizable(
                e -> e.type(EntityType.ACCOUNT).evmAddress(null).alias(null).balance(accountBalance));
    }

    /**
     * Method used to create an Entity of type account with DEFAULT_ACCOUNT_BALANCE
     *
     * @return Entity that is persisted in the database
     */
    protected Entity accountEntityWithEvmAddressPersist() {
        final var accountBalance = getDefaultAccountBalance();
        return accountEntityPersistCustomizable(e -> e.type(EntityType.ACCOUNT).balance(accountBalance));
    }

    /**
     * Creates an Entity with sufficient balance for testing value transfers.
     *
     * @return Entity that is persisted in the database with DEFAULT_ACCOUNT_BALANCE
     */
    protected Entity accountEntityWithSufficientBalancePersist() {
        return accountEntityPersistCustomizable(
                e -> e.type(EntityType.ACCOUNT).evmAddress(null).alias(null).balance(DEFAULT_ACCOUNT_BALANCE));
    }

    /**
     * Method used to create an Entity of type account with evmAddress AND sufficient balance for value transfers. This
     * ensures the account has DEFAULT_ACCOUNT_BALANCE and an evmAddress for alias operations. Use this when testing
     * scenarios where value > 0, balance validation is enabled, AND evmAddress is required.
     *
     * @return Entity that is persisted in the database with evmAddress and sufficient balance
     */
    protected Entity accountEntityWithEvmAddressAndSufficientBalancePersist() {
        return accountEntityPersistCustomizable(e -> e.type(EntityType.ACCOUNT).balance(DEFAULT_ACCOUNT_BALANCE));
    }

    /**
     * Method used to persist an Entity with customization provided in the customizer
     *
     * @param customizer - the consumer with which to customize the entity
     * @return Entity that is persisted in the database
     */
    protected Entity accountEntityPersistCustomizable(final Consumer<Entity.EntityBuilder<?, ?>> customizer) {
        return domainBuilder.entity().customize(customizer).persist();
    }

    /**
     * Creates association between a token and an account, which is required for the account(with non-empty kycKey) to
     * hold and operate with the token. Otherwise, ACCOUNT_KYC_NOT_GRANTED_FOR_TOKEN will be thrown when executing a
     * transaction involving the token that requires the account to have KYC approval.
     */
    protected TokenAccount tokenAccount(final Consumer<TokenAccount.TokenAccountBuilder<?, ?>> consumer) {
        return domainBuilder
                .tokenAccount()
                .customize(ta -> ta.freezeStatus(TokenFreezeStatusEnum.UNFROZEN)
                        .kycStatus(TokenKycStatusEnum.GRANTED)
                        .associated(true))
                .customize(consumer)
                .persist();
    }

    /**
     * Method used to persist a TokenAccount with token id and account id as specific customizations
     *
     * @param tokenId   the token id with which to persist the TokenAccount
     * @param accountId the account id with which to persist the TokenAccount
     * @return TokenAccount that is persisted in the database
     */
    protected TokenAccount tokenAccountPersist(final long tokenId, final long accountId) {
        return tokenAccount(ta -> ta.tokenId(tokenId).accountId(accountId));
    }

    /**
     * Creates a non-fungible token instance with a specific serial number(a record in the nft table is persisted). The
     * instance is tied to a specific token in the token db table. ownerId with value null indicates that the nft
     * instance holder is the treasury account
     *
     * @param token           the token entity that the nft instance is linked to by tokenId
     * @param nftSerialNumber the unique serial number of the nft instance
     * @param ownerId         the id of the account currently holding the nft
     * @param spenderId       id of the approved spender of the nft
     */
    protected Nft nonFungibleTokenInstancePersist(
            final Token token, Long nftSerialNumber, final EntityId ownerId, final EntityId spenderId) {
        return domainBuilder
                .nft()
                .customize(n -> n.tokenId(token.getTokenId())
                        .serialNumber(nftSerialNumber)
                        .accountId(ownerId)
                        .spender(spenderId.getId()))
                .persist();
    }

    /**
     * This method adds a record to the account_balance table. When an account balance is updated during a consensus
     * event, an account_balance record with the consensus_timestamp, account_id and balance is created.The
     * balance_timestamp for the account entry is updated as well in the entity table.
     *
     * @param account   The account that the account_balance record is going to be created for
     * @param timestamp The timestamp indicating the account balance update
     */
    protected void accountBalancePersist(final Entity account, long timestamp) {
        domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(timestamp, account.toEntityId()))
                        .balance(account.getBalance()))
                .persist();
    }

    /**
     * Persists a record in the token_balance db table (consensus_timestamp, account_id, balance, token_id). Each record
     * represents the fungible token balance that an account holds at a given consensus timestamp. No record for the
     * token balance at a particular timestamp may result in INSUFFICIENT_TOKEN_BALANCE exception for a historical query
     * with the same timestamp.
     */
    protected void tokenBalancePersist(final EntityId account, final EntityId token, final long timestamp) {
        domainBuilder
                .tokenBalance()
                .customize(ab ->
                        ab.id(new TokenBalance.Id(timestamp, account, token)).balance(DEFAULT_TOKEN_BALANCE))
                .persist();
    }

    protected Pair<Entity, Entity> persistTokenWithAutoRenewAndTreasuryAccounts(
            final TokenTypeEnum tokenType, final Entity treasuryAccount) {
        final var autoRenewAccount = accountEntityPersist();
        final var tokenToUpdateEntity = domainBuilder
                .entity()
                .customize(e -> e.type(EntityType.TOKEN).autoRenewAccountId(autoRenewAccount.getId()))
                .persist();
        domainBuilder
                .token()
                .customize(t -> t.tokenId(tokenToUpdateEntity.getId())
                        .type(tokenType)
                        .treasuryAccountId(treasuryAccount.toEntityId()))
                .persist();

        if (tokenType == TokenTypeEnum.NON_FUNGIBLE_UNIQUE) {
            domainBuilder
                    .nft()
                    .customize(n -> n.accountId(treasuryAccount.toEntityId())
                            .spender(treasuryAccount.getId())
                            .tokenId(tokenToUpdateEntity.getId())
                            .serialNumber(DEFAULT_SERIAL_NUMBER.longValue()))
                    .persist();

            tokenAccount(ta -> ta.tokenId(tokenToUpdateEntity.getId())
                    .accountId(treasuryAccount.toEntityId().getId())
                    .balance(1L));
        } else {
            tokenAccount(ta -> ta.tokenId(tokenToUpdateEntity.getId())
                    .accountId(treasuryAccount.toEntityId().getId()));
        }

        return Pair.of(tokenToUpdateEntity, autoRenewAccount);
    }

    protected void persistAirdropForFungibleToken(final Token token, final Entity sender, final Entity receiver) {
        domainBuilder
                .tokenAirdrop(TokenTypeEnum.FUNGIBLE_COMMON)
                .customize(t -> t.amount(DEFAULT_TOKEN_AIRDROP_AMOUNT.longValue())
                        .tokenId(token.getTokenId())
                        .receiverAccountId(receiver.getId())
                        .senderAccountId(sender.getId()))
                .persist();
    }

    protected void persistAirdropForNft(final Token token, final Entity sender, final Entity receiver) {
        domainBuilder
                .tokenAirdrop(TokenTypeEnum.NON_FUNGIBLE_UNIQUE)
                .customize(t -> t.serialNumber(DEFAULT_SERIAL_NUMBER.longValue())
                        .tokenId(token.getTokenId())
                        .receiverAccountId(receiver.getId())
                        .senderAccountId(sender.getId()))
                .persist();
    }

    protected void contractPersistCustomizable(
            final String binary, final EntityId entityId, Consumer<Entity.EntityBuilder<?, ?>> customizer) {
        final var contractBytes = Hex.decode(binary.replace(HEX_PREFIX, ""));
        final var entity = domainBuilder
                .entity(entityId)
                .customize(e -> {
                    e.type(CONTRACT).alias(null).evmAddress(null);
                    customizer.accept(e);
                })
                .persist();

        domainBuilder
                .contract()
                .customize(c -> c.id(entity.getId()).runtimeBytecode(contractBytes))
                .persist();

        domainBuilder
                .contractState()
                .customize(c -> c.contractId(entity.getId()))
                .persist();
    }

    protected Entity hollowAccountPersist() {
        return domainBuilder
                .entity()
                .customize(e -> e.key(null).maxAutomaticTokenAssociations(10).receiverSigRequired(false))
                .persist();
    }

    protected Entity scheduleEntityPersist() {
        return domainBuilder
                .entity()
                .customize(e -> e.type(EntityType.SCHEDULE))
                .persist();
    }

    protected Schedule schedulePersist(
            final Entity scheduleEntity, final Entity payerAccount, final byte[] transactionBody) {
        return domainBuilder
                .schedule()
                .customize(e -> e.scheduleId(scheduleEntity.toEntityId().getId())
                        .transactionBody(transactionBody)
                        .payerAccountId(payerAccount.toEntityId())
                        .creatorAccountId(payerAccount.toEntityId()))
                .persist();
    }

    protected String getAddressFromEntity(final Entity entity) {
        return EvmTokenUtils.toAddress(entity.toEntityId()).toHexString();
    }

    protected String getTokenAddress(Token token) {
        return toAddress(token.getTokenId()).toHexString();
    }

    protected String getAliasFromEntity(final Entity entity) {
        return getEvmAddressBytesFromEntity(entity).toHexString();
    }

    protected Bytes getEvmAddressBytesFromEntity(final Entity entity) {
        return Bytes.wrap(entity.getEvmAddress());
    }

    protected Address getAliasAddressFromEntity(final Entity entity) {
        return Address.wrap(getEvmAddressBytesFromEntity(entity));
    }

    protected ContractDebugParameters getDebugParameters(
            final ContractFunctionProviderRecord functionProvider, final String callDataHex) {
        final var hexWithoutPrefix = callDataHex.startsWith(HEX_PREFIX) ? callDataHex.substring(2) : callDataHex;
        return ContractDebugParameters.builder()
                .block(functionProvider.block())
                .callData(Hex.decode(hexWithoutPrefix))
                .consensusTimestamp(domainBuilder.timestamp())
                .payerAccountId(1L)
                .gas(TRANSACTION_GAS_LIMIT)
                .receiver(functionProvider.contractAddress())
                .sender(functionProvider.sender())
                .value(functionProvider.value())
                .build();
    }

    protected ContractFunctionProviderRecord getContractFunctionProviderWithSender(
            final String contract, final Entity sender) {
        final var contractAddress = Address.fromHexString(contract);
        final var senderAddress = Address.fromHexString(getAliasFromEntity(sender));
        return ContractFunctionProviderRecord.builder()
                .contractAddress(contractAddress)
                .sender(senderAddress)
                .build();
    }

    protected ContractExecutionParameters getContractExecutionParameters(
            final RemoteFunctionCall<?> functionCall, final Contract contract, final Long value) {
        return getContractExecutionParameters(
                functionCall.encodeFunctionCall(),
                Address.fromHexString(contract.getContractAddress()),
                testWeb3jService.getSender(),
                value);
    }

    protected String getAddressFromEntityId(final EntityId entity) {
        return HEX_PREFIX + CommonUtils.hex(toEvmAddress(entity));
    }

    protected String getAddressFromEvmAddress(final byte[] evmAddress) {
        return Address.wrap(Bytes.wrap(evmAddress)).toHexString();
    }

    protected void persistRewardAccounts() {
        domainBuilder
                .entity(systemEntity.nodeRewardAccount())
                .customize(e -> e.createdTimestamp(genesisRecordFile.getConsensusStart())
                        .timestampRange(Range.atLeast(genesisRecordFile.getConsensusStart())))
                .persist();
        domainBuilder
                .entity(systemEntity.stakingRewardAccount())
                .customize(e -> e.createdTimestamp(genesisRecordFile.getConsensusStart())
                        .timestampRange(Range.atLeast(genesisRecordFile.getConsensusStart())))
                .persist();
    }

    protected byte[] getProtobufKeyECDSA(BigInteger publicKey) {
        final var compressed = convertToCompressedPublicKey(publicKey);
        return Key.newBuilder().setECDSASecp256K1(compressed).build().toByteArray();
    }

    protected byte[] getProtobufKeyEd25519(PublicKey publicKey) {
        ByteString keyByteString = convertToCompressedPublicKey(publicKey);
        return Key.newBuilder().setEd25519(keyByteString).build().toByteArray();
    }

    protected ByteString convertToCompressedPublicKey(final BigInteger publicKey) {
        // Convert BigInteger public key to a full 65-byte uncompressed key
        var fullPublicKey = Numeric.hexStringToByteArray(Numeric.toHexStringWithPrefixZeroPadded(publicKey, 130));

        // Convert to compressed format (33 bytes)
        var prefix = (byte) (fullPublicKey[64] % 2 == 0 ? 0x02 : 0x03); // 0x02 for even Y, 0x03 for odd Y
        var compressedKey = new byte[33];
        compressedKey[0] = prefix;
        System.arraycopy(fullPublicKey, 1, compressedKey, 1, 32); // Copy only X coordinate
        return ByteString.copyFrom(compressedKey);
    }

    protected ByteString convertToCompressedPublicKey(final PublicKey publicKey) {
        var publicKeyEncoded = publicKey.getEncoded();
        SubjectPublicKeyInfo info = SubjectPublicKeyInfo.getInstance(publicKeyEncoded);
        var raw = info.getPublicKeyData().getOctets();
        return ByteString.copyFrom(raw);
    }

    /**
     * Persist account with a specific public key and evm address
     *
     * @param evmAddress - the evm address to be set to the account
     * @param publicKey  - the public key to be set to the account
     */
    protected Entity persistAccountWithEvmAddressAndPublicKey(byte[] evmAddress, byte[] publicKey) {
        final var accountBalance = getDefaultAccountBalance();
        return accountEntityPersistCustomizable(e -> e.alias(evmAddress)
                .evmAddress(evmAddress)
                .key(publicKey)
                .type(EntityType.ACCOUNT)
                .balance(accountBalance));
    }

    protected void persistExchangeRate(final int hbarEquiv, final int centEquiv, final long consensusTimestamp) {
        final var rate = ExchangeRate.newBuilder()
                .hbarEquiv(hbarEquiv)
                .centEquiv(centEquiv)
                .expirationTime(new TimestampSeconds(EXCHANGE_RATE_EXPIRY_SECONDS))
                .build();
        final var exchangeRates =
                ExchangeRateSet.newBuilder().currentRate(rate).nextRate(rate).build();
        domainBuilder
                .fileData()
                .customize(fileData -> fileData.consensusTimestamp(consensusTimestamp)
                        .entityId(systemEntity.exchangeRateFile())
                        .fileData(
                                ExchangeRateSet.PROTOBUF.toBytes(exchangeRates).toByteArray())
                        .transactionType(FILECREATE.getProtoId()))
                .persist();
        resetCacheManager(exchangeRatesCacheManager);
    }

    protected EntityId getEntityId(final String address) {
        return entityIdFromEvmAddress(Address.fromHexString(address));
    }

    /**
     * Returns the default account balance depending on validation setting.
     *
     * @return the default account balance
     */
    private long getDefaultAccountBalance() {
        return evmProperties.isValidatePayerBalance() ? DEFAULT_ACCOUNT_BALANCE : DEFAULT_SMALL_ACCOUNT_BALANCE;
    }

    public enum KeyType {
        ADMIN_KEY(1),
        KYC_KEY(2),
        FREEZE_KEY(4),
        WIPE_KEY(8),
        SUPPLY_KEY(16),
        FEE_SCHEDULE_KEY(32),
        PAUSE_KEY(64);
        final BigInteger keyTypeNumeric;

        KeyType(Integer keyTypeNumeric) {
            this.keyTypeNumeric = BigInteger.valueOf(keyTypeNumeric);
        }

        public BigInteger getKeyTypeNumeric() {
            return keyTypeNumeric;
        }
    }
}
