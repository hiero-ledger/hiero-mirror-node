// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static com.hedera.node.app.hapi.utils.ethereum.EthTxSigs.extractSignatures;
import static com.hedera.services.stream.proto.ContractAction.ResultDataCase.OUTPUT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.hiero.mirror.common.converter.WeiBarTinyBarConverter.WEIBARS_TO_TINYBARS_BIGINT;
import static org.hiero.mirror.common.domain.entity.EntityType.TOKEN;
import static org.hiero.mirror.common.domain.transaction.TransactionType.CONTRACTCREATEINSTANCE;
import static org.hiero.mirror.common.domain.transaction.TransactionType.ETHEREUMTRANSACTION;
import static org.hiero.mirror.common.util.CommonUtils.instant;
import static org.hiero.mirror.web3.evm.utils.EvmTokenUtils.entityIdFromEvmAddress;
import static org.hiero.mirror.web3.evm.utils.EvmTokenUtils.toAddress;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.NEW_ECDSA_KEY;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.NEW_ED25519_KEY;
import static org.hiero.mirror.web3.utils.ContractCallTestUtil.TRANSACTION_GAS_LIMIT;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;

import com.esaulpaugh.headlong.rlp.RLPEncoder;
import com.esaulpaugh.headlong.util.Integers;
import com.google.common.collect.Range;
import com.google.protobuf.ByteString;
import com.hedera.node.app.hapi.utils.ethereum.EthTxData;
import com.hedera.node.app.hapi.utils.ethereum.EthTxData.EthTransactionType;
import com.hederahashgraph.api.proto.java.Key;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedList;
import java.util.List;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.tuweni.bytes.Bytes;
import org.apache.tuweni.bytes.Bytes32;
import org.bouncycastle.util.encoders.Hex;
import org.hiero.mirror.common.domain.balance.AccountBalance;
import org.hiero.mirror.common.domain.contract.ContractResult;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.entity.EntityType;
import org.hiero.mirror.common.domain.token.TokenTypeEnum;
import org.hiero.mirror.common.domain.transaction.EthereumTransaction;
import org.hiero.mirror.common.domain.transaction.Transaction;
import org.hiero.mirror.common.domain.transaction.TransactionType;
import org.hiero.mirror.common.util.DomainUtils;
import org.hiero.mirror.rest.model.Opcode;
import org.hiero.mirror.web3.common.TransactionHashParameter;
import org.hiero.mirror.web3.common.TransactionIdOrHashParameter;
import org.hiero.mirror.web3.common.TransactionIdParameter;
import org.hiero.mirror.web3.controller.OpcodesProperties;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.OpcodeContext;
import org.hiero.mirror.web3.exception.EntityNotFoundException;
import org.hiero.mirror.web3.service.model.OpcodeRequest;
import org.hiero.mirror.web3.service.utils.KeyValueType;
import org.hiero.mirror.web3.utils.EvmEncodingFacade;
import org.hiero.mirror.web3.web3j.generated.DynamicEthCalls;
import org.hiero.mirror.web3.web3j.generated.EvmCodes;
import org.hiero.mirror.web3.web3j.generated.ExchangeRatePrecompile;
import org.hiero.mirror.web3.web3j.generated.NestedCalls;
import org.hiero.mirror.web3.web3j.generated.NestedCalls.HederaToken;
import org.hiero.mirror.web3.web3j.generated.NestedCalls.KeyValue;
import org.hiero.mirror.web3.web3j.generated.NestedCalls.TokenKey;
import org.hiero.mirror.web3.web3j.generated.StorageContract;
import org.hiero.mirror.web3.web3j.generated.TestContract;
import org.hyperledger.besu.datatypes.Address;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.TypeEncoder;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.crypto.ECKeyPair;
import org.web3j.crypto.Hash;
import org.web3j.crypto.Keys;
import org.web3j.crypto.Sign;
import org.web3j.tx.Contract;

@RequiredArgsConstructor
class OpcodeServiceTest extends AbstractContractCallServiceOpcodeTracerTest {

    private static final long ZERO_AMOUNT = 0L;
    private static final long DEFAULT_TRANSACTION_VALUE = 100_000_000_000L;
    private static final String SUCCESS_PREFIX = "0x0000000000000000000000000000000000000000000000000000000000000020";

    private static final String CONTRACT_NAME = "hiero";
    private static final String CONTRACT_NAME_HEX =
            HexFormat.of().formatHex(CONTRACT_NAME.getBytes(StandardCharsets.UTF_8));
    private static final Bytes CONSTRUCTOR_PARAMETERS =
            Bytes.fromHexString(FunctionEncoder.encodeConstructor(List.of(new Utf8String(CONTRACT_NAME))));

    private final OpcodeService opcodeService;

    @BeforeEach
    void configure() {
        setOpcodeEndpoint();
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
                            CONTRACT_ID,                ADMIN_KEY,
                            CONTRACT_ID,                KYC_KEY,
                            CONTRACT_ID,                FREEZE_KEY,
                            CONTRACT_ID,                WIPE_KEY,
                            CONTRACT_ID,                SUPPLY_KEY,
                            CONTRACT_ID,                FEE_SCHEDULE_KEY,
                            CONTRACT_ID,                PAUSE_KEY,
                            ED25519,                    ADMIN_KEY,
                            ED25519,                    KYC_KEY,
                            ED25519,                    FREEZE_KEY,
                            ED25519,                    WIPE_KEY,
                            ED25519,                    SUPPLY_KEY,
                            ED25519,                    FEE_SCHEDULE_KEY,
                            ED25519,                    PAUSE_KEY,
                            ECDSA_SECPK256K1,           ADMIN_KEY,
                            ECDSA_SECPK256K1,           KYC_KEY,
                            ECDSA_SECPK256K1,           FREEZE_KEY,
                            ECDSA_SECPK256K1,           WIPE_KEY,
                            ECDSA_SECPK256K1,           SUPPLY_KEY,
                            ECDSA_SECPK256K1,           FEE_SCHEDULE_KEY,
                            ECDSA_SECPK256K1,           PAUSE_KEY,
                            DELEGATABLE_CONTRACT_ID,    ADMIN_KEY,
                            DELEGATABLE_CONTRACT_ID,    KYC_KEY,
                            DELEGATABLE_CONTRACT_ID,    FREEZE_KEY,
                            DELEGATABLE_CONTRACT_ID,    WIPE_KEY,
                            DELEGATABLE_CONTRACT_ID,    SUPPLY_KEY,
                            DELEGATABLE_CONTRACT_ID,    FEE_SCHEDULE_KEY,
                            DELEGATABLE_CONTRACT_ID,    PAUSE_KEY,
                            """)
    void updateTokenKeysAndGetUpdatedTokenKeyForFungibleToken(final KeyValueType keyValueType, final KeyType keyType) {
        // Given
        final var token = fungibleTokenPersistWithTreasuryAccount(
                domainBuilder.entity().persist().toEntityId());
        final var tokenAddress = toAddress(token.getTokenId());
        final var contract = testWeb3jService.deploy(NestedCalls::deploy);
        final var contractAddress = contract.getContractAddress();

        final var keyValue = getKeyValueForType(keyValueType, contractAddress);
        final var tokenKey = new TokenKey(keyType.getKeyTypeNumeric(), keyValue);
        final var expectedResult = TypeEncoder.encode(keyValue);
        final var expectedResultBytes = Bytes.fromHexString(expectedResult).toArray();

        final var functionCall = contract.call_updateTokenKeysAndGetUpdatedTokenKey(
                tokenAddress.toHexString(), List.of(tokenKey), keyType.getKeyTypeNumeric());
        final var callData =
                Bytes.fromHexString(functionCall.encodeFunctionCall()).toArray();

        final var transactionIdOrHash =
                setUpEthereumTransactionWithSenderBalance(contract, callData, ZERO_AMOUNT, expectedResultBytes);

        // When
        final var opcodeRequest = new OpcodeRequest(transactionIdOrHash, true, false, false);
        final var opcodeContext = new OpcodeContext(opcodeRequest, 0, new OpcodesProperties());
        final var opcodesResponse = opcodeService.processOpcodeCall(opcodeRequest);

        // Then
        verifyOpcodesResponseWithExpectedReturnValue(
                opcodesResponse,
                opcodeContext,
                SUCCESS_PREFIX + expectedResult,
                Address.fromHexString(contract.getContractAddress()));
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
                            CONTRACT_ID,                ADMIN_KEY,
                            CONTRACT_ID,                KYC_KEY,
                            CONTRACT_ID,                FREEZE_KEY,
                            CONTRACT_ID,                WIPE_KEY,
                            CONTRACT_ID,                SUPPLY_KEY,
                            CONTRACT_ID,                FEE_SCHEDULE_KEY,
                            CONTRACT_ID,                PAUSE_KEY,
                            ED25519,                    ADMIN_KEY,
                            ED25519,                    KYC_KEY,
                            ED25519,                    FREEZE_KEY,
                            ED25519,                    WIPE_KEY,
                            ED25519,                    SUPPLY_KEY,
                            ED25519,                    FEE_SCHEDULE_KEY,
                            ED25519,                    PAUSE_KEY,
                            ECDSA_SECPK256K1,           ADMIN_KEY,
                            ECDSA_SECPK256K1,           KYC_KEY,
                            ECDSA_SECPK256K1,           FREEZE_KEY,
                            ECDSA_SECPK256K1,           WIPE_KEY,
                            ECDSA_SECPK256K1,           SUPPLY_KEY,
                            ECDSA_SECPK256K1,           FEE_SCHEDULE_KEY,
                            ECDSA_SECPK256K1,           PAUSE_KEY,
                            DELEGATABLE_CONTRACT_ID,    ADMIN_KEY,
                            DELEGATABLE_CONTRACT_ID,    KYC_KEY,
                            DELEGATABLE_CONTRACT_ID,    FREEZE_KEY,
                            DELEGATABLE_CONTRACT_ID,    WIPE_KEY,
                            DELEGATABLE_CONTRACT_ID,    SUPPLY_KEY,
                            DELEGATABLE_CONTRACT_ID,    FEE_SCHEDULE_KEY,
                            DELEGATABLE_CONTRACT_ID,    PAUSE_KEY
                            """)
    void updateTokenKeysAndGetUpdatedTokenKeyForNFT(final KeyValueType keyValueType, final KeyType keyType) {
        // Given
        final var treasuryEntityId = accountEntityPersist().toEntityId();
        final var token = nftPersist(treasuryEntityId, treasuryEntityId, treasuryEntityId);
        final var contract = testWeb3jService.deploy(NestedCalls::deploy);
        final var contractAddress = contract.getContractAddress();

        final var keyValue = getKeyValueForType(keyValueType, contractAddress);
        final var tokenKey = new TokenKey(keyType.getKeyTypeNumeric(), keyValue);
        final var expectedResult = TypeEncoder.encode(keyValue);
        final var expectedResultBytes = Bytes.fromHexString(expectedResult).toArray();
        final var tokenAddress = toAddress(token.getTokenId());
        final var functionCall = contract.call_updateTokenKeysAndGetUpdatedTokenKey(
                tokenAddress.toHexString(), List.of(tokenKey), keyType.getKeyTypeNumeric());
        final var callData =
                Bytes.fromHexString(functionCall.encodeFunctionCall()).toArray();

        final var transactionIdOrHash =
                setUpEthereumTransactionWithSenderBalance(contract, callData, ZERO_AMOUNT, expectedResultBytes);

        // When
        final var opcodeRequest = new OpcodeRequest(transactionIdOrHash, true, false, false);
        final var opcodeContext = new OpcodeContext(opcodeRequest, 0, new OpcodesProperties());
        final var opcodesResponse = opcodeService.processOpcodeCall(opcodeRequest);

        // Then
        verifyOpcodesResponseWithExpectedReturnValue(
                opcodesResponse,
                opcodeContext,
                SUCCESS_PREFIX + expectedResult,
                Address.fromHexString(contract.getContractAddress()));
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            FUNGIBLE_COMMON
            NON_FUNGIBLE_UNIQUE
            """)
    void updateTokenExpiryAndGetUpdatedTokenExpiry(final TokenTypeEnum tokenType) {
        // Given
        final var treasuryEntity = accountEntityPersist();
        final var tokenWithAutoRenewPair = persistTokenWithAutoRenewAndTreasuryAccounts(tokenType, treasuryEntity);
        final var tokenEntityId = tokenWithAutoRenewPair.getLeft();
        final var tokenAddress = toAddress(tokenEntityId.getId());
        final var contract = testWeb3jService.deploy(NestedCalls::deploy);
        final var tokenExpiry = new NestedCalls.Expiry(
                BigInteger.valueOf(tokenExpiryEpochSecond()),
                toAddress(tokenWithAutoRenewPair.getRight().toEntityId()).toHexString(),
                BigInteger.valueOf(8_000_000));

        final var functionCall =
                contract.call_updateTokenExpiryAndGetUpdatedTokenExpiry(tokenAddress.toHexString(), tokenExpiry);
        final var callData =
                Bytes.fromHexString(functionCall.encodeFunctionCall()).toArray();
        final var expectedResult = TypeEncoder.encode(tokenExpiry);
        final var expectedResultBytes = Bytes.fromHexString(expectedResult).toArray();

        final var transactionIdOrHash =
                setUpEthereumTransactionWithSenderBalance(contract, callData, ZERO_AMOUNT, expectedResultBytes);

        // When
        final var opcodeRequest = new OpcodeRequest(transactionIdOrHash, true, false, false);
        final var opcodeContext = new OpcodeContext(opcodeRequest, 0, new OpcodesProperties());
        final var opcodesResponse = opcodeService.processOpcodeCall(opcodeRequest);

        // Then
        verifyOpcodesResponseWithExpectedReturnValue(
                opcodesResponse,
                opcodeContext,
                HEX_PREFIX + expectedResult,
                Address.fromHexString(contract.getContractAddress()));
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            FUNGIBLE_COMMON
            NON_FUNGIBLE_UNIQUE
            """)
    void updateTokenInfoAndGetUpdatedTokenInfoSymbol(final TokenTypeEnum tokenType) {
        // Given
        final var treasuryEntity = accountEntityPersist();
        Pair<Entity, Entity> tokenWithAutoRenewPair =
                persistTokenWithAutoRenewAndTreasuryAccounts(tokenType, treasuryEntity);
        final var tokenEntityId = tokenWithAutoRenewPair.getLeft();
        final var tokenAddress = toAddress(tokenEntityId.getId());
        final var contract = testWeb3jService.deploy(NestedCalls::deploy);
        final var tokenInfo = populateHederaToken(
                contract.getContractAddress(),
                tokenType,
                treasuryEntity.toEntityId(),
                tokenWithAutoRenewPair.getRight());

        final var functionCall =
                contract.call_updateTokenInfoAndGetUpdatedTokenInfoSymbol(tokenAddress.toHexString(), tokenInfo);
        final var callData =
                Bytes.fromHexString(functionCall.encodeFunctionCall()).toArray();
        final var expectedResultBytes = tokenInfo.symbol.getBytes();
        final var expectedResult =
                EvmEncodingFacade.encodeSymbol(tokenInfo.symbol).toHexString();

        final var transactionIdOrHash =
                setUpEthereumTransactionWithSenderBalance(contract, callData, ZERO_AMOUNT, expectedResultBytes);

        // When
        final var opcodeRequest = new OpcodeRequest(transactionIdOrHash, true, false, false);
        final var opcodeContext = new OpcodeContext(opcodeRequest, 0, new OpcodesProperties());
        final var opcodesResponse = opcodeService.processOpcodeCall(opcodeRequest);
        // Then
        verifyOpcodesResponseWithExpectedReturnValue(
                opcodesResponse, opcodeContext, expectedResult, Address.fromHexString(contract.getContractAddress()));
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            FUNGIBLE_COMMON
            NON_FUNGIBLE_UNIQUE
            """)
    void updateTokenInfoAndGetUpdatedTokenInfoName(final TokenTypeEnum tokenType) {
        // Given
        final var treasuryEntity = accountEntityPersist();
        Pair<Entity, Entity> tokenWithAutoRenewPair =
                persistTokenWithAutoRenewAndTreasuryAccounts(tokenType, treasuryEntity);
        final var tokenEntityId = tokenWithAutoRenewPair.getLeft();
        final var tokenAddress = toAddress(tokenEntityId.getId());
        final var contract = testWeb3jService.deploy(NestedCalls::deploy);
        final var tokenInfo = populateHederaToken(
                contract.getContractAddress(),
                tokenType,
                treasuryEntity.toEntityId(),
                tokenWithAutoRenewPair.getRight());

        final var functionCall =
                contract.call_updateTokenInfoAndGetUpdatedTokenInfoName(tokenAddress.toHexString(), tokenInfo);
        final var callData =
                Bytes.fromHexString(functionCall.encodeFunctionCall()).toArray();
        final var expectedResultBytes = tokenInfo.name.getBytes();
        final var expectedResult = EvmEncodingFacade.encodeName(tokenInfo.name).toHexString();

        final var transactionIdOrHash =
                setUpEthereumTransactionWithSenderBalance(contract, callData, ZERO_AMOUNT, expectedResultBytes);

        // When
        final var opcodeRequest = new OpcodeRequest(transactionIdOrHash, true, false, false);
        final var opcodeContext = new OpcodeContext(opcodeRequest, 0, new OpcodesProperties());
        final var opcodesResponse = opcodeService.processOpcodeCall(opcodeRequest);

        // Then
        verifyOpcodesResponseWithExpectedReturnValue(
                opcodesResponse, opcodeContext, expectedResult, Address.fromHexString(contract.getContractAddress()));
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            FUNGIBLE_COMMON
            NON_FUNGIBLE_UNIQUE
            """)
    void updateTokenInfoAndGetUpdatedTokenInfoMemo(final TokenTypeEnum tokenType) {
        // Given
        final var treasuryEntity = accountEntityPersist();
        Pair<Entity, Entity> tokenWithAutoRenewPair =
                persistTokenWithAutoRenewAndTreasuryAccounts(tokenType, treasuryEntity);
        final var tokenEntityId = tokenWithAutoRenewPair.getLeft();
        final var tokenAddress = toAddress(tokenEntityId.getId());
        final var contract = testWeb3jService.deploy(NestedCalls::deploy);
        final var tokenInfo = populateHederaToken(
                contract.getContractAddress(),
                tokenType,
                treasuryEntity.toEntityId(),
                tokenWithAutoRenewPair.getRight());

        final var functionCall =
                contract.call_updateTokenInfoAndGetUpdatedTokenInfoMemo(tokenAddress.toHexString(), tokenInfo);
        final var callData =
                Bytes.fromHexString(functionCall.encodeFunctionCall()).toArray();
        final var expectedResultBytes = tokenInfo.memo.getBytes();
        final var expectedResult = EvmEncodingFacade.encodeName(tokenInfo.memo).toHexString();

        final var transactionIdOrHash =
                setUpEthereumTransactionWithSenderBalance(contract, callData, ZERO_AMOUNT, expectedResultBytes);

        // When
        final var opcodeRequest = new OpcodeRequest(transactionIdOrHash, true, false, false);
        final var opcodeContext = new OpcodeContext(opcodeRequest, 0, new OpcodesProperties());
        final var opcodesResponse = opcodeService.processOpcodeCall(opcodeRequest);

        // Then
        verifyOpcodesResponseWithExpectedReturnValue(
                opcodesResponse, opcodeContext, expectedResult, Address.fromHexString(contract.getContractAddress()));
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            FUNGIBLE_COMMON
            NON_FUNGIBLE_UNIQUE
            """)
    void deleteTokenAndGetTokenInfoIsDeleted(final TokenTypeEnum tokenType) {
        // Given
        final var treasuryEntity = accountEntityPersist();
        final var tokenEntityId = persistTokenWithAutoRenewAndTreasuryAccounts(tokenType, treasuryEntity)
                .getLeft();
        final var tokenAddress = toAddress(tokenEntityId.getId());
        final var contract = testWeb3jService.deploy(NestedCalls::deploy);

        final var functionCall = contract.call_deleteTokenAndGetTokenInfoIsDeleted(tokenAddress.toHexString());
        final var callData =
                Bytes.fromHexString(functionCall.encodeFunctionCall()).toArray();
        final byte[] expectedResultBytes = {1};
        final var expectedResult = DomainUtils.bytesToHex(DomainUtils.leftPadBytes(expectedResultBytes, Bytes32.SIZE));

        final var transactionIdOrHash =
                setUpEthereumTransactionWithSenderBalance(contract, callData, ZERO_AMOUNT, expectedResultBytes);

        // When
        final var opcodeRequest = new OpcodeRequest(transactionIdOrHash, true, false, false);
        final var opcodeContext = new OpcodeContext(opcodeRequest, 0, new OpcodesProperties());
        final var opcodesResponse = opcodeService.processOpcodeCall(opcodeRequest);

        // Then
        verifyOpcodesResponseWithExpectedReturnValue(
                opcodesResponse,
                opcodeContext,
                HEX_PREFIX + expectedResult,
                Address.fromHexString(contract.getContractAddress()));
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
                            true, false, true, true
                            false, false, false, false
                            true, true, true, true
                            """)
    void createFungibleTokenAndGetIsTokenAndGetDefaultFreezeStatusAndGetDefaultKycStatus(
            final boolean withKeys,
            final boolean inheritKey,
            boolean defaultKycStatus,
            final boolean defaultFreezeStatus) {
        // Given
        defaultKycStatus = calculateDefaultKycStatus(defaultKycStatus);
        final var treasuryEntity = accountEntityPersist();
        final var contract = testWeb3jService.deploy(NestedCalls::deploy);
        final var tokenInfo = getHederaToken(
                contract.getContractAddress(),
                TokenTypeEnum.FUNGIBLE_COMMON,
                withKeys,
                inheritKey,
                defaultFreezeStatus,
                treasuryEntity);

        final var functionCall =
                contract.call_createFungibleTokenAndGetIsTokenAndGetDefaultFreezeStatusAndGetDefaultKycStatus(
                        tokenInfo, BigInteger.ONE, BigInteger.ONE);
        final var callData =
                Bytes.fromHexString(functionCall.encodeFunctionCall()).toArray();
        final var expectedResult = getExpectedResultFromBooleans(defaultKycStatus, defaultFreezeStatus, true);
        final var expectedResultBytes = expectedResult.getBytes();

        final var transactionIdOrHash = setUpEthereumTransactionWithSenderBalance(
                contract, callData, DEFAULT_TRANSACTION_VALUE, expectedResultBytes);

        // When
        final var opcodeRequest = new OpcodeRequest(transactionIdOrHash, true, false, false);
        final var opcodeContext = new OpcodeContext(opcodeRequest, 0, new OpcodesProperties());
        final var opcodesResponse = opcodeService.processOpcodeCall(opcodeRequest);

        // Then
        verifyOpcodesResponseWithExpectedReturnValue(
                opcodesResponse,
                opcodeContext,
                HEX_PREFIX + expectedResult,
                Address.fromHexString(contract.getContractAddress()));
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
                            true, false, true, true
                            false, false, false, false
                            true, true, true, true
                            """)
    void createNFTAndGetIsTokenAndGetDefaultFreezeStatusAndGetDefaultKycStatus(
            final boolean withKeys,
            final boolean inheritKey,
            boolean defaultKycStatus,
            final boolean defaultFreezeStatus) {
        // Given
        defaultKycStatus = calculateDefaultKycStatus(defaultKycStatus);
        final var treasuryEntity = accountEntityPersist();
        final var contract = testWeb3jService.deploy(NestedCalls::deploy);
        final var tokenInfo = getHederaToken(
                contract.getContractAddress(),
                TokenTypeEnum.NON_FUNGIBLE_UNIQUE,
                withKeys,
                inheritKey,
                defaultFreezeStatus,
                treasuryEntity);

        final var functionCall =
                contract.call_createNFTAndGetIsTokenAndGetDefaultFreezeStatusAndGetDefaultKycStatus(tokenInfo);
        final var callData =
                Bytes.fromHexString(functionCall.encodeFunctionCall()).toArray();
        final var expectedResult = getExpectedResultFromBooleans(defaultKycStatus, defaultFreezeStatus, true);
        final var expectedResultBytes = expectedResult.getBytes();

        final var transactionIdOrHash = setUpEthereumTransactionWithSenderBalance(
                contract, callData, DEFAULT_TRANSACTION_VALUE, expectedResultBytes);

        // When
        final var opcodeRequest = new OpcodeRequest(transactionIdOrHash, true, false, false);
        final var opcodeContext = new OpcodeContext(opcodeRequest, 0, new OpcodesProperties());
        final var opcodesResponse = opcodeService.processOpcodeCall(opcodeRequest);

        // Then
        verifyOpcodesResponseWithExpectedReturnValue(
                opcodesResponse,
                opcodeContext,
                HEX_PREFIX + expectedResult,
                Address.fromHexString(contract.getContractAddress()));
    }

    @ParameterizedTest
    @CsvSource({"true, true", "false, true", "true, false", "false, false"})
    void testGetUpdatedStorageCall(final boolean stack, final boolean memory) {
        final var senderEntity = accountPersistWithAccountBalances();
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var functionCall = contract.send_updateStorage(BigInteger.ONE, BigInteger.TEN);

        final var callData =
                Bytes.fromHexString(functionCall.encodeFunctionCall()).toArray();
        final var transactionIdOrHash = setUp(
                ETHEREUMTRANSACTION,
                contract,
                callData,
                true,
                true,
                senderEntity.toEntityId(),
                ZERO_AMOUNT,
                domainBuilder.timestamp());

        // When
        final var opcodeRequest = new OpcodeRequest(transactionIdOrHash, stack, memory, true);
        final var opcodeContext = new OpcodeContext(opcodeRequest, 0, new OpcodesProperties());
        final var opcodesResponse = opcodeService.processOpcodeCall(opcodeRequest);

        // Then
        verifyOpcodesResponse(opcodesResponse, opcodeContext, Address.fromHexString(contract.getContractAddress()));
    }

    @ParameterizedTest
    @CsvSource({"true, true", "false, true", "true, false", "false, false"})
    void testComplexStorageUpdates(final boolean stack, final boolean memory) {
        final var senderEntity = accountPersistWithAccountBalances();
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var functionCall = contract.send_complexUpdate(BigInteger.ONE, BigInteger.TWO);

        final var callData =
                Bytes.fromHexString(functionCall.encodeFunctionCall()).toArray();
        final var transactionIdOrHash = setUp(
                ETHEREUMTRANSACTION,
                contract,
                callData,
                true,
                true,
                senderEntity.toEntityId(),
                ZERO_AMOUNT,
                domainBuilder.timestamp());

        // When
        final var opcodeRequest = new OpcodeRequest(transactionIdOrHash, stack, memory, true);
        final var opcodeContext = new OpcodeContext(opcodeRequest, 0, new OpcodesProperties());
        final var opcodesResponse = opcodeService.processOpcodeCall(opcodeRequest);

        // Then
        verifyOpcodesResponse(opcodesResponse, opcodeContext, Address.fromHexString(contract.getContractAddress()));
    }

    @Test
    void testNativePrecompileCall() {
        final var senderEntity = accountPersistWithAccountBalances();
        final var contract = testWeb3jService.deploy(EvmCodes::deploy);
        final var functionCall = contract.send_calculateSHA256();

        final var callData =
                Bytes.fromHexString(functionCall.encodeFunctionCall()).toArray();
        final var transactionIdOrHash = setUp(
                ETHEREUMTRANSACTION,
                contract,
                callData,
                true,
                true,
                senderEntity.toEntityId(),
                ZERO_AMOUNT,
                domainBuilder.timestamp());

        // When
        final var opcodeRequest = new OpcodeRequest(transactionIdOrHash, true, true, true);
        final var opcodeContext = new OpcodeContext(opcodeRequest, 0, new OpcodesProperties());
        final var opcodesResponse = opcodeService.processOpcodeCall(opcodeRequest);

        // Then
        verifyOpcodesResponse(opcodesResponse, opcodeContext, Address.fromHexString(contract.getContractAddress()));
        opcodesResponse
                .getOpcodes()
                .forEach(opcode -> assertThat(opcode.getGasCost()).isNotNull());
    }

    @ParameterizedTest
    @CsvSource({
        "true, true, true",
        "false, true, true",
        "true, false, true",
        "true, true, false",
        "false, false, true",
        "false, true, false",
        "true, false, false",
        "false, false, false"
    })
    void callWithDifferentCombinationsOfTracerOptions(
            final boolean stack, final boolean memory, final boolean storage) {
        // Given
        final var senderEntity = accountPersistWithAccountBalances();
        final var treasuryEntity = accountEntityPersist();
        final var treasuryAddress = toAddress(treasuryEntity.getId());

        final var tokenEntity = persistTokenWithAutoRenewAndTreasuryAccounts(
                        TokenTypeEnum.FUNGIBLE_COMMON, treasuryEntity)
                .getLeft();
        final var tokenAddress = toAddress(tokenEntity.getId());
        final var contract = testWeb3jService.deploy(DynamicEthCalls::deploy);
        final var functionCall = contract.send_mintTokenGetTotalSupplyAndBalanceOfTreasury(
                tokenAddress.toHexString(), BigInteger.valueOf(100), List.of(), treasuryAddress.toHexString());

        final var callData =
                Bytes.fromHexString(functionCall.encodeFunctionCall()).toArray();
        final var transactionIdOrHash = setUp(
                ETHEREUMTRANSACTION,
                contract,
                callData,
                true,
                true,
                senderEntity.toEntityId(),
                ZERO_AMOUNT,
                domainBuilder.timestamp());

        // When
        final var opcodeRequest = new OpcodeRequest(transactionIdOrHash, stack, memory, storage);
        final var opcodeContext = new OpcodeContext(opcodeRequest, 0, new OpcodesProperties());
        final var opcodesResponse = opcodeService.processOpcodeCall(opcodeRequest);

        // Then
        verifyOpcodesResponse(opcodesResponse, opcodeContext, Address.fromHexString(contract.getContractAddress()));
    }

    @Test
    void ethereumTransactionOpcodesWithDeletedReceiverSucceeds() {
        // Given
        final var senderEntity = accountPersistWithAccountBalances();
        final var treasuryEntity = accountEntityPersist();
        final var treasuryAddress = toAddress(treasuryEntity.getId());

        final var tokenEntity = persistTokenWithAutoRenewAndTreasuryAccounts(
                        TokenTypeEnum.FUNGIBLE_COMMON, treasuryEntity)
                .getLeft();
        final var tokenAddress = toAddress(tokenEntity.getId());
        final var contract = testWeb3jService.deployWithoutPersist(DynamicEthCalls::deploy);
        final var contractAddress = Address.fromHexString(contract.getContractAddress());
        final var contractEntityId = entityIdFromEvmAddress(contractAddress);
        final var consensusTimestamp =
                persistDeletedContractReceiver(contractEntityId, testWeb3jService.getContractRuntime());

        final var functionCall = contract.send_mintTokenGetTotalSupplyAndBalanceOfTreasury(
                tokenAddress.toHexString(), BigInteger.valueOf(100), List.of(), treasuryAddress.toHexString());
        final var callData =
                Bytes.fromHexString(functionCall.encodeFunctionCall()).toArray();
        final var transactionIdOrHash = setUp(
                ETHEREUMTRANSACTION,
                contract,
                callData,
                true,
                true,
                senderEntity.toEntityId(),
                ZERO_AMOUNT,
                consensusTimestamp);

        // When
        final var opcodeRequest = new OpcodeRequest(transactionIdOrHash, true, false, false);
        final var opcodeContext = new OpcodeContext(opcodeRequest, 0, new OpcodesProperties());
        final var opcodesResponse = opcodeService.processOpcodeCall(opcodeRequest);

        // Then
        assertThat(opcodesResponse.getFailed()).isFalse();
        verifyOpcodesResponse(opcodesResponse, opcodeContext, Address.fromHexString(contract.getContractAddress()));
    }

    @Test
    void ethereumTransactionOpcodesWithDeletedSenderSucceeds() {
        // Given
        final var senderEntity = persistDeletedSenderWithAccountBalances();
        final var consensusTimestamp = senderEntity.getCreatedTimestamp() + 1;
        final var treasuryEntity = accountEntityPersist();
        final var treasuryAddress = toAddress(treasuryEntity.getId());

        final var tokenEntity = persistTokenWithAutoRenewAndTreasuryAccounts(
                        TokenTypeEnum.FUNGIBLE_COMMON, treasuryEntity)
                .getLeft();
        final var tokenAddress = toAddress(tokenEntity.getId());
        final var contract = testWeb3jService.deployWithoutPersist(DynamicEthCalls::deploy);
        persistContractAtTimestamp(
                entityIdFromEvmAddress(Address.fromHexString(contract.getContractAddress())),
                testWeb3jService.getContractRuntime(),
                senderEntity.getCreatedTimestamp());
        final var functionCall = contract.send_mintTokenGetTotalSupplyAndBalanceOfTreasury(
                tokenAddress.toHexString(), BigInteger.valueOf(100), List.of(), treasuryAddress.toHexString());

        final var callData =
                Bytes.fromHexString(functionCall.encodeFunctionCall()).toArray();
        final var transactionIdOrHash = setUp(
                ETHEREUMTRANSACTION,
                contract,
                callData,
                true,
                true,
                senderEntity.toEntityId(),
                ZERO_AMOUNT,
                consensusTimestamp);

        // When
        final var opcodeRequest = new OpcodeRequest(transactionIdOrHash, true, false, false);
        final var opcodeContext = new OpcodeContext(opcodeRequest, 0, new OpcodesProperties());
        final var opcodesResponse = opcodeService.processOpcodeCall(opcodeRequest);

        // Then
        assertThat(opcodesResponse.getFailed()).isFalse();
        verifyOpcodesResponse(opcodesResponse, opcodeContext, Address.fromHexString(contract.getContractAddress()));
    }

    @Test
    void callWithContractResultNotFoundExceptionTest() {
        // Given
        final var contract = testWeb3jService.deploy(ExchangeRatePrecompile::deploy);
        final var functionCall = contract.call_tinybarsToTinycents(BigInteger.TEN);
        final var callData = functionCall.encodeFunctionCall().getBytes();
        final var senderEntity = accountEntityPersist();
        final var consensusTimestamp = domainBuilder.timestamp();
        final var transactionIdOrHash = setUp(
                TransactionType.CONTRACTCALL,
                contract,
                callData,
                true,
                false,
                senderEntity.toEntityId(),
                DEFAULT_TRANSACTION_VALUE,
                consensusTimestamp);
        // Then: processOpcodeCall should fail when building call service parameters
        assertThatExceptionOfType(EntityNotFoundException.class)
                .isThrownBy(() ->
                        opcodeService.processOpcodeCall(new OpcodeRequest(transactionIdOrHash, true, false, false)))
                .withMessage("Contract result not found: " + consensusTimestamp);
    }

    @Test
    void callWithTransactionNotFoundExceptionTest() {
        // Given
        final var contract = testWeb3jService.deploy(ExchangeRatePrecompile::deploy);
        final var functionCall = contract.call_tinybarsToTinycents(BigInteger.TEN);
        final var callData = functionCall.encodeFunctionCall().getBytes();
        final var senderEntity = accountEntityPersist();

        final var transactionIdOrHash = setUp(
                TransactionType.CONTRACTCALL,
                contract,
                callData,
                false,
                true,
                senderEntity.toEntityId(),
                DEFAULT_TRANSACTION_VALUE,
                domainBuilder.timestamp());
        // Then: processOpcodeCall should fail when building call service parameters
        assertThatExceptionOfType(EntityNotFoundException.class)
                .isThrownBy(() ->
                        opcodeService.processOpcodeCall(new OpcodeRequest(transactionIdOrHash, true, false, false)))
                .withMessage("Transaction not found: " + transactionIdOrHash);
    }

    @Test
    void callWithContractTransactionHashNotFoundExceptionTest() {
        // Given
        final var contract = testWeb3jService.deploy(NestedCalls::deploy);
        final var senderEntity = accountEntityPersist();
        final var treasuryEntity = accountEntityPersist();
        Pair<Entity, Entity> tokenWithAutoRenewPair =
                persistTokenWithAutoRenewAndTreasuryAccounts(TokenTypeEnum.FUNGIBLE_COMMON, treasuryEntity);
        final var tokenInfo = populateHederaToken(
                contract.getContractAddress(),
                TokenTypeEnum.FUNGIBLE_COMMON,
                treasuryEntity.toEntityId(),
                tokenWithAutoRenewPair.getRight());

        final var functionCall =
                contract.call_createFungibleTokenAndGetIsTokenAndGetDefaultFreezeStatusAndGetDefaultKycStatus(
                        tokenInfo, BigInteger.ONE, BigInteger.ONE);
        final var transactionIdOrHash = setUp(
                ETHEREUMTRANSACTION,
                contract,
                functionCall.encodeFunctionCall().getBytes(),
                false,
                true,
                senderEntity.toEntityId(),
                DEFAULT_TRANSACTION_VALUE,
                domainBuilder.timestamp());

        // Then: processOpcodeCall should fail when building call service parameters
        assertThatExceptionOfType(EntityNotFoundException.class)
                .isThrownBy(() ->
                        opcodeService.processOpcodeCall(new OpcodeRequest(transactionIdOrHash, true, false, false)))
                .withMessage("Contract transaction hash not found: " + transactionIdOrHash);
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
                            CONTRACTCREATEINSTANCE, false, false
                            CONTRACTCREATEINSTANCE, false, true
                            CONTRACTCREATEINSTANCE, true,  false
                            CONTRACTCREATEINSTANCE, true,  true
                            ETHEREUMTRANSACTION,    false, false
                            ETHEREUMTRANSACTION,    false, true
                            ETHEREUMTRANSACTION,    true,  false
                            ETHEREUMTRANSACTION,    true,  true
                            """)
    void contractCreateReplaysInitcode(final TransactionType type, final boolean offloaded, final boolean byHash) {
        // Given
        final var senderId = accountPersistWithAccountBalances().toEntityId();
        final var consensusTimestamp = domainBuilder.timestamp();
        final var fileId = offloaded ? persistInitcodeFile(type, consensusTimestamp) : null;
        final var transaction = persistContractCreate(type, senderId, consensusTimestamp, fileId);

        // When
        final var response = opcodeService.processOpcodeCall(
                new OpcodeRequest(byHash ? hashParameter(transaction) : idParameter(transaction), true, false, true));

        // Then the constructor stores the name it was given
        assertThat(response.getFailed()).isFalse();
        assertThat(response.getOpcodes().getLast().getStorage().values())
                .anyMatch(value -> value.contains(CONTRACT_NAME_HEX));
    }

    @ParameterizedTest
    @CsvSource({"CONTRACTCREATEINSTANCE", "ETHEREUMTRANSACTION"})
    void contractCreateWithMissingFileThrows(final TransactionType type) {
        // Given
        final var senderId = accountPersistWithAccountBalances().toEntityId();
        final var fileId = domainBuilder.entityId();
        final var transaction = persistContractCreate(type, senderId, domainBuilder.timestamp(), fileId);
        final var request = new OpcodeRequest(hashParameter(transaction), true, false, false);

        // Then
        assertThatExceptionOfType(EntityNotFoundException.class)
                .isThrownBy(() -> opcodeService.processOpcodeCall(request))
                .withMessage("File not found: " + fileId);
    }

    @Test
    void failedContractCreateReplaysFailedInitcode() {
        // Given init code that reverts right away
        final var senderId = accountPersistWithAccountBalances().toEntityId();
        final var transaction = persistFailedContractCreate(senderId, Bytes.fromHexString("0x60006000fd"));

        // When
        final var response =
                opcodeService.processOpcodeCall(new OpcodeRequest(hashParameter(transaction), true, false, false));

        // Then
        assertThat(response.getFailed()).isTrue();
        assertThat(response.getOpcodes()).extracting(Opcode::getOp).containsExactly("PUSH1", "PUSH1", "REVERT");
    }

    @Test
    void contractCreateWithoutInitcodeThrows() {
        // Given
        final var senderId = accountPersistWithAccountBalances().toEntityId();
        final var transaction = persistFailedContractCreate(senderId, null);
        final var request = new OpcodeRequest(hashParameter(transaction), true, false, false);

        // Then
        assertThatExceptionOfType(EntityNotFoundException.class)
                .isThrownBy(() -> opcodeService.processOpcodeCall(request))
                .withMessage("Contract init code not found: " + transaction.getConsensusTimestamp());
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void ethereumCallReplaysOffloadedCallData(final boolean byHash) {
        // Given
        final var senderId = accountPersistWithAccountBalances().toEntityId();
        final var contract = testWeb3jService.deploy(StorageContract::deploy);
        final var callData = Bytes.fromHexString(
                contract.send_updateStorage(BigInteger.ONE, BigInteger.TEN).encodeFunctionCall());
        final var contractAddress = Address.fromHexString(contract.getContractAddress());
        final var consensusTimestamp = domainBuilder.timestamp();
        final var fileId = persistFile(callData, consensusTimestamp);
        final var transaction = persistEthereumTransactionWithResult(
                callData.toArray(),
                contractAddress.getBytes().toArray(),
                entityIdFromEvmAddress(contractAddress),
                senderId,
                consensusTimestamp,
                fileId);

        // When
        final var response = opcodeService.processOpcodeCall(
                new OpcodeRequest(byHash ? hashParameter(transaction) : idParameter(transaction), true, false, false));

        // Then
        assertThat(response.getFailed()).isFalse();
        assertThat(response.getOpcodes()).extracting(Opcode::getOp).contains("SSTORE");
    }

    private static TransactionHashParameter hashParameter(final Transaction transaction) {
        return new TransactionHashParameter(Bytes.of(transaction.getTransactionHash()));
    }

    private static TransactionIdParameter idParameter(final Transaction transaction) {
        return new TransactionIdParameter(transaction.getPayerAccountId(), instant(transaction.getValidStartNs()));
    }

    /**
     * Persists the call data as the consensus node reads it: hex encoded, split over a create and an append, and
     * overwritten after the transaction ran.
     */
    private EntityId persistFile(final Bytes contents, final long consensusTimestamp) {
        final var fileId = domainBuilder.entityId();
        final var hex = contents.toUnprefixedHexString();
        final int middle = hex.length() / 2;
        persistFileData(fileId, consensusTimestamp - 3, TransactionType.FILECREATE, hex.substring(0, middle));
        persistFileData(fileId, consensusTimestamp - 2, TransactionType.FILEAPPEND, hex.substring(middle));
        persistFileData(fileId, consensusTimestamp + 1, TransactionType.FILEUPDATE, "60006000fd");
        return fileId;
    }

    private void persistFileData(
            final EntityId fileId, final long timestamp, final TransactionType type, final String contents) {
        domainBuilder
                .fileData()
                .customize(f -> f.consensusTimestamp(timestamp)
                        .entityId(fileId)
                        .fileData(contents.getBytes(StandardCharsets.UTF_8))
                        .transactionType(type.getProtoId()))
                .persist();
    }

    // A HAPI create has its constructor parameters in the transaction, while the Ethereum call data includes them
    private EntityId persistInitcodeFile(final TransactionType type, final long consensusTimestamp) {
        final var initcode = Bytes.fromHexString(TestContract.BINARY);
        return persistFile(
                type == ETHEREUMTRANSACTION ? Bytes.concatenate(initcode, CONSTRUCTOR_PARAMETERS) : initcode,
                consensusTimestamp);
    }

    private Transaction persistContractCreate(
            final TransactionType type, final EntityId senderId, final long consensusTimestamp, final EntityId fileId) {
        final var contractId = domainBuilder
                .entity(domainBuilder.entityId())
                .customize(e -> e.type(EntityType.CONTRACT)
                        .createdTimestamp(consensusTimestamp)
                        .timestampRange(Range.atLeast(consensusTimestamp)))
                .persist()
                .toEntityId();
        final var initcode = Bytes.concatenate(Bytes.fromHexString(TestContract.BINARY), CONSTRUCTOR_PARAMETERS)
                .toArray();
        domainBuilder
                .contract()
                .customize(c -> c.id(contractId.getId()).fileId(fileId).initcode(fileId == null ? initcode : null))
                .persist();

        if (type == ETHEREUMTRANSACTION) {
            return persistEthereumTransactionWithResult(
                    initcode, new byte[0], contractId, senderId, consensusTimestamp, fileId);
        }
        return persistTransactionWithResult(
                type,
                contractId,
                senderId,
                consensusTimestamp,
                domainBuilder.bytes(32),
                r -> r.functionParameters(CONSTRUCTOR_PARAMETERS.toArray()));
    }

    private Transaction persistFailedContractCreate(final EntityId senderId, final Bytes failedInitcode) {
        return persistTransactionWithResult(
                CONTRACTCREATEINSTANCE,
                EntityId.EMPTY,
                senderId,
                domainBuilder.timestamp(),
                domainBuilder.bytes(32),
                r -> r.failedInitcode(failedInitcode != null ? failedInitcode.toArray() : null));
    }

    private Transaction persistEthereumTransactionWithResult(
            final byte[] callData,
            final byte[] toAddress,
            final EntityId contractId,
            final EntityId senderId,
            final long consensusTimestamp,
            final EntityId callDataId) {
        final var ethereumTransaction = persistEthereumTransaction(
                callData, consensusTimestamp, toAddress, true, ZERO_AMOUNT, senderId, callDataId);
        return persistTransactionWithResult(
                ETHEREUMTRANSACTION,
                contractId,
                senderId,
                consensusTimestamp,
                ethereumTransaction.getHash(),
                r -> r.functionParameters(callData));
    }

    private Transaction persistTransactionWithResult(
            final TransactionType type,
            final EntityId contractId,
            final EntityId senderId,
            final long consensusTimestamp,
            final byte[] hash,
            final Consumer<ContractResult.ContractResultBuilder<?, ?>> customizer) {
        final var contractResult = domainBuilder
                .contractResult()
                .customize(r -> r.amount(ZERO_AMOUNT)
                        .consensusTimestamp(consensusTimestamp)
                        .contractId(contractId.getId())
                        .gasLimit(TRANSACTION_GAS_LIMIT)
                        .senderId(senderId)
                        .transactionHash(hash))
                .customize(customizer::accept)
                .persist();
        persistContractTransactionHash(consensusTimestamp, contractId, hash, senderId, contractResult);
        return domainBuilder
                .transaction()
                .customize(t -> t.consensusTimestamp(consensusTimestamp)
                        .entityId(contractId)
                        .payerAccountId(senderId)
                        .transactionHash(hash)
                        .type(type.getProtoId())
                        .validStartNs(consensusTimestamp - 1))
                .persist();
    }

    private byte getByteFromBoolean(final boolean bool) {
        return (byte) (bool ? 1 : 0);
    }

    private String getExpectedResultFromBooleans(Boolean... booleans) {
        StringBuilder result = new StringBuilder();
        for (Boolean booleanValue : booleans) {
            final var byteValue = getByteFromBoolean(booleanValue);
            result.append(DomainUtils.bytesToHex(DomainUtils.leftPadBytes(new byte[] {byteValue}, Bytes32.SIZE)));
        }
        return result.toString();
    }

    private KeyValue getKeyValueForType(final KeyValueType keyValueType, String contractAddress) {
        return switch (keyValueType) {
            case INHERIT_ACCOUNT_KEY ->
                new KeyValue(
                        Boolean.TRUE, Address.ZERO.toHexString(), new byte[0], new byte[0], Address.ZERO.toHexString());
            case CONTRACT_ID ->
                new KeyValue(Boolean.FALSE, contractAddress, new byte[0], new byte[0], Address.ZERO.toHexString());
            case ED25519 ->
                new KeyValue(
                        Boolean.FALSE,
                        Address.ZERO.toHexString(),
                        NEW_ED25519_KEY,
                        new byte[0],
                        Address.ZERO.toHexString());
            case ECDSA_SECPK256K1 ->
                new KeyValue(
                        Boolean.FALSE,
                        Address.ZERO.toHexString(),
                        new byte[0],
                        NEW_ECDSA_KEY,
                        Address.ZERO.toHexString());
            case DELEGATABLE_CONTRACT_ID ->
                new KeyValue(Boolean.FALSE, Address.ZERO.toHexString(), new byte[0], new byte[0], contractAddress);
            default -> throw new RuntimeException("Unsupported key type: " + keyValueType.name());
        };
    }

    private TransactionIdOrHashParameter setUp(
            final TransactionType transactionType,
            final Contract contract,
            final byte[] callData,
            final boolean persistTransaction,
            final boolean persistContractResult,
            final EntityId senderEntityId,
            final long transactionValue,
            final long consensusTimestamp) {
        return setUpForSuccessWithExpectedResult(
                transactionType,
                contract,
                callData,
                persistTransaction,
                persistContractResult,
                senderEntityId,
                transactionValue,
                consensusTimestamp);
    }

    private TransactionIdOrHashParameter setUpEthereumTransactionWithSenderBalance(
            final Contract contract, final byte[] callData, final long transactionValue, final byte[] expectedResult) {
        // Create sender with sufficient balance for value transfer
        // With dynamic balance validation, value > 0 triggers validation
        final Entity senderEntity;
        if (transactionValue > 0) {
            senderEntity = accountEntityWithSufficientBalancePersist();
            // Persist account balance records
            domainBuilder
                    .accountBalance()
                    .customize(ab -> ab.id(new AccountBalance.Id(
                                    senderEntity.getCreatedTimestamp(), systemEntity.treasuryAccount()))
                            .balance(senderEntity.getBalance()))
                    .persist();
            domainBuilder
                    .accountBalance()
                    .customize(ab -> ab.id(new AccountBalance.Id(
                                    senderEntity.getCreatedTimestamp(), senderEntity.toEntityId()))
                            .balance(senderEntity.getBalance()))
                    .persist();
        } else {
            senderEntity = accountEntityWithEvmAddressPersist();
        }
        return setUpForSuccessWithExpectedResultAndBalance(
                ETHEREUMTRANSACTION,
                contract,
                callData,
                true,
                true,
                senderEntity.toEntityId(),
                transactionValue,
                expectedResult,
                senderEntity.getCreatedTimestamp() + 1);
    }

    private TransactionIdOrHashParameter setUpForSuccessWithExpectedResult(
            final TransactionType transactionType,
            final Contract contract,
            final byte[] callData,
            final boolean persistTransaction,
            final boolean persistContractResult,
            final EntityId senderEntityId,
            final long transactionValue,
            final long consensusTimestamp) {
        return setUpForSuccessWithExpectedResultAndBalance(
                transactionType,
                contract,
                callData,
                persistTransaction,
                persistContractResult,
                senderEntityId,
                transactionValue,
                null,
                consensusTimestamp);
    }

    private TransactionIdOrHashParameter setUpForSuccessWithExpectedResultAndBalance(
            final TransactionType transactionType,
            final Contract contract,
            final byte[] callData,
            final boolean persistTransaction,
            final boolean persistContractResult,
            final EntityId senderEntityId,
            final long transactionValue,
            final byte[] expectedResult,
            final long consensusTimestamp) {

        final var contractAddress = Address.fromHexString(contract.getContractAddress());
        final var contractEntityId = entityIdFromEvmAddress(contractAddress);

        final var transaction = persistTransaction(
                consensusTimestamp, contractEntityId, senderEntityId, transactionType, persistTransaction);

        final EthereumTransaction ethTransaction;
        if (transactionType == ETHEREUMTRANSACTION) {
            ethTransaction = persistEthereumTransaction(
                    callData,
                    consensusTimestamp,
                    contractAddress.getBytes().toArray(),
                    persistTransaction,
                    transactionValue,
                    senderEntityId,
                    null);
        } else {
            ethTransaction = null;
        }
        final var contractResult = createContractResult(
                consensusTimestamp,
                contractEntityId,
                callData,
                senderEntityId,
                transaction,
                persistContractResult,
                transactionValue);

        persistContractActionsWithExpectedResult(
                senderEntityId,
                consensusTimestamp,
                contractEntityId,
                contract.getContractAddress(),
                expectedResult,
                transactionValue);

        if (persistTransaction && ethTransaction != null) {
            persistContractTransactionHash(
                    consensusTimestamp, contractEntityId, ethTransaction.getHash(), senderEntityId, contractResult);
        }

        if (ethTransaction != null) {
            return new TransactionHashParameter(Bytes.of(ethTransaction.getHash()));
        } else {
            return new TransactionIdParameter(transaction.getPayerAccountId(), instant(transaction.getValidStartNs()));
        }
    }

    private Transaction persistTransaction(
            final long consensusTimestamp,
            final EntityId contractEntityId,
            final EntityId senderEntityId,
            final TransactionType transactionType,
            final boolean persistTransaction) {
        final var validStartNs = consensusTimestamp - 1;

        final var transactionBuilder = domainBuilder
                .transaction()
                .customize(transaction -> transaction
                        .consensusTimestamp(consensusTimestamp)
                        .entityId(contractEntityId)
                        .payerAccountId(senderEntityId)
                        .type(transactionType.getProtoId())
                        .validStartNs(validStartNs));

        return persistTransaction ? transactionBuilder.persist() : transactionBuilder.get();
    }

    @SneakyThrows
    private EthereumTransaction persistEthereumTransaction(
            final byte[] callData,
            final long consensusTimestamp,
            final byte[] toAddress,
            final boolean persistTransaction,
            final long value,
            final EntityId payerAccountId,
            final EntityId callDataId) {

        // The signature covers the whole call data, even if it is then stripped and offloaded to a file
        final var inlineCallData = callDataId == null ? callData : new byte[0];
        final var gasPrice = domainBuilder.bytes(32);
        final var calculatedValue = BigInteger.valueOf(value).multiply(WEIBARS_TO_TINYBARS_BIGINT);
        final var chainIdBytes = Hex.decode("012a");
        final long nonce = 1L;

        // EIP-2930 signing payload: 0x01 || rlp([chainId, nonce, gasPrice, gasLimit, to, value, data, accessList])
        final var signingPayload = Bytes.concatenate(
                Bytes.of((byte) 1),
                Bytes.wrap(RLPEncoder.list(
                        chainIdBytes,
                        Integers.toBytes(nonce),
                        gasPrice,
                        Integers.toBytes(TRANSACTION_GAS_LIMIT),
                        toAddress,
                        Integers.toBytesUnsigned(calculatedValue),
                        callData,
                        List.of())));

        final ECKeyPair ecKeyPair = Keys.createEcKeyPair();
        final Sign.SignatureData signatureData =
                Sign.signMessage(Hash.sha3(signingPayload.toArray()), ecKeyPair, false);

        accountEntityPersistCustomizable(e -> e.alias(ecKeyPair.getPublicKey().toByteArray()));

        final var recoveryId = signatureData.getV()[0] - 27;
        final var signatureR = signatureData.getR();
        final var signatureS = signatureData.getS();
        final var signatureV = signatureData.getV();

        final var rawTransaction = RLPEncoder.sequence(
                Integers.toBytes(1),
                List.of(
                        chainIdBytes,
                        Integers.toBytes(nonce),
                        gasPrice,
                        Integers.toBytes(TRANSACTION_GAS_LIMIT),
                        toAddress,
                        Integers.toBytesUnsigned(calculatedValue),
                        inlineCallData,
                        List.of(),
                        Integers.toBytes(recoveryId),
                        signatureR,
                        signatureS));
        final var calculatedEthHash = Hash.sha3(rawTransaction);

        final var ethData = new EthTxData(
                rawTransaction,
                EthTransactionType.EIP2930,
                chainIdBytes,
                nonce,
                gasPrice,
                null,
                null,
                TRANSACTION_GAS_LIMIT,
                toAddress,
                calculatedValue,
                callData,
                new byte[] {},
                new Object[0],
                new byte[] {},
                new Object[0],
                recoveryId,
                null,
                signatureR,
                signatureS);
        final var signatures = extractSignatures(ethData);
        final var signer = accountEntityPersistCustomizable(e -> e.evmAddress(signatures.address())
                .createdTimestamp(consensusTimestamp - 2)
                .key(Key.newBuilder()
                        .setECDSASecp256K1(ByteString.copyFrom(signatures.publicKey()))
                        .build()
                        .toByteArray())
                .timestampRange(Range.atLeast(consensusTimestamp - 2)));
        accountBalanceRecordsPersist(signer.toEntityId(), consensusTimestamp - 2, DEFAULT_ACCOUNT_BALANCE);

        final var ethTransactionBuilder = domainBuilder
                .ethereumTransaction(true)
                .customize(ethereumTransaction -> ethereumTransaction
                        .accessList(null)
                        .type(1)
                        .chainId(chainIdBytes)
                        .nonce(nonce)
                        .callData(inlineCallData)
                        .callDataId(callDataId)
                        .payerAccountId(payerAccountId)
                        .data(rawTransaction)
                        .consensusTimestamp(consensusTimestamp)
                        .gasLimit(TRANSACTION_GAS_LIMIT)
                        .gasPrice(gasPrice)
                        .hash(calculatedEthHash)
                        .toAddress(toAddress)
                        .recoveryId(recoveryId)
                        .signatureR(signatureR)
                        .signatureS(signatureS)
                        .signatureV(signatureV)
                        .value(calculatedValue.toByteArray()));
        final var ethereumTransaction =
                persistTransaction ? ethTransactionBuilder.persist() : ethTransactionBuilder.get();
        return ethereumTransaction;
    }

    private ContractResult createContractResult(
            final long consensusTimestamp,
            final EntityId contractEntityId,
            final byte[] callData,
            final EntityId senderEntityId,
            final Transaction transaction,
            final boolean persistContractResult,
            final long value) {
        final var contractResultBuilder = domainBuilder
                .contractResult()
                .customize(contractResult -> contractResult
                        .amount(value > 0 ? value : ZERO_AMOUNT)
                        .consensusTimestamp(consensusTimestamp)
                        .contractId(contractEntityId.getId())
                        .functionParameters(callData)
                        .gasLimit(TRANSACTION_GAS_LIMIT)
                        .senderId(senderEntityId)
                        .transactionHash(transaction.getTransactionHash()));
        return persistContractResult ? contractResultBuilder.persist() : contractResultBuilder.get();
    }

    private void persistContractActionsWithExpectedResult(
            final EntityId senderEntityId,
            final long consensusTimestamp,
            final EntityId contractEntityId,
            final String contractAddress,
            final byte[] expectedResult,
            final long value) {
        domainBuilder
                .contractAction()
                .customize(contractAction -> contractAction
                        .caller(senderEntityId)
                        .callerType(EntityType.ACCOUNT)
                        .consensusTimestamp(consensusTimestamp)
                        .payerAccountId(senderEntityId)
                        .recipientContract(contractEntityId)
                        .recipientAddress(contractAddress.getBytes())
                        .gas(TRANSACTION_GAS_LIMIT)
                        .resultData(expectedResult)
                        .resultDataType(OUTPUT.getNumber())
                        .value(value > 0 ? value : ZERO_AMOUNT))
                .persist();
    }

    private void persistContractTransactionHash(
            final long consensusTimestamp,
            final EntityId contractEntityId,
            final byte[] ethHash,
            final EntityId senderEntityId,
            final ContractResult contractResult) {
        domainBuilder
                .contractTransactionHash()
                .customize(contractTransactionHash -> contractTransactionHash
                        .consensusTimestamp(consensusTimestamp)
                        .entityId(contractEntityId.getId())
                        .hash(ethHash)
                        .payerAccountId(senderEntityId.getId())
                        .transactionResult(contractResult.getTransactionResult()))
                .persist();
    }

    private long persistDeletedContractReceiver(final EntityId contractEntityId, final byte[] runtimeBytecode) {
        final long createdTimestamp = domainBuilder.timestamp();
        final long deletionTimestamp = createdTimestamp + 20;
        final long consensusTimestamp = createdTimestamp + 1;

        contractPersistCustomizable(
                HEX_PREFIX + DomainUtils.bytesToHex(runtimeBytecode),
                contractEntityId,
                e -> e.createdTimestamp(createdTimestamp)
                        .balanceTimestamp(createdTimestamp)
                        .deleted(true)
                        .timestampRange(Range.atLeast(deletionTimestamp)));

        domainBuilder
                .entityHistory(contractEntityId, createdTimestamp)
                .customize(e -> e.type(EntityType.CONTRACT)
                        .balanceTimestamp(createdTimestamp)
                        .deleted(false)
                        .timestampRange(Range.closedOpen(createdTimestamp, deletionTimestamp))
                        .alias(null)
                        .evmAddress(null))
                .persist();

        return consensusTimestamp;
    }

    private void persistContractAtTimestamp(
            final EntityId contractEntityId, final byte[] runtimeBytecode, final long createdTimestamp) {
        contractPersistCustomizable(
                HEX_PREFIX + DomainUtils.bytesToHex(runtimeBytecode),
                contractEntityId,
                e -> e.createdTimestamp(createdTimestamp).balanceTimestamp(createdTimestamp));
    }

    private Entity persistDeletedSenderWithAccountBalances() {
        final long createdTimestamp = domainBuilder.timestamp();
        final long deletionTimestamp = createdTimestamp + 20;
        final var entity = accountEntityPersistCustomizable(e -> e.type(EntityType.ACCOUNT)
                .createdTimestamp(createdTimestamp)
                .balanceTimestamp(createdTimestamp)
                .deleted(true)
                .timestampRange(Range.atLeast(deletionTimestamp)));

        domainBuilder
                .accountBalance()
                .customize(
                        ab -> ab.id(new AccountBalance.Id(entity.getCreatedTimestamp(), systemEntity.treasuryAccount()))
                                .balance(entity.getBalance()))
                .persist();
        domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(entity.getCreatedTimestamp(), entity.toEntityId()))
                        .balance(entity.getBalance()))
                .persist();

        domainBuilder
                .entityHistory(entity.toEntityId(), entity.getCreatedTimestamp())
                .customize(e -> e.evmAddress(entity.getEvmAddress())
                        .alias(entity.getAlias())
                        .key(entity.getKey())
                        .balance(entity.getBalance())
                        .balanceTimestamp(entity.getBalanceTimestamp())
                        .deleted(false)
                        .timestampRange(Range.closedOpen(createdTimestamp, deletionTimestamp)))
                .persist();

        return entity;
    }

    private Entity accountPersistWithAccountBalances() {
        final var entity = accountEntityWithEvmAddressPersist();

        domainBuilder
                .accountBalance()
                .customize(
                        ab -> ab.id(new AccountBalance.Id(entity.getCreatedTimestamp(), systemEntity.treasuryAccount()))
                                .balance(entity.getBalance()))
                .persist();
        domainBuilder
                .accountBalance()
                .customize(ab -> ab.id(new AccountBalance.Id(entity.getCreatedTimestamp(), entity.toEntityId()))
                        .balance(entity.getBalance()))
                .persist();

        return entity;
    }

    /**
     * Opcode replay executes at the persisted transaction timestamp ({@code DomainBuilder} clock), not wall-clock
     * {@code Instant.now()}. Token expiry must stay within {@code entities.maxLifetime} (8_000_001s) of that
     * consensus time.
     */
    private long tokenExpiryEpochSecond() {
        return Instant.ofEpochSecond(0L, domainBuilder.timestamp()).getEpochSecond() + 8_000_000L;
    }

    private NestedCalls.HederaToken populateHederaToken(
            final String contractAddress,
            final TokenTypeEnum tokenType,
            final EntityId treasuryAccountId,
            Entity autoRenewAccount) {
        // expiration
        final var tokenEntity = domainBuilder
                .entity()
                .customize(e -> e.type(TOKEN).autoRenewAccountId(autoRenewAccount.getId()))
                .persist();
        final var token = domainBuilder
                .token()
                .customize(t -> t.tokenId(tokenEntity.getId()).type(tokenType).treasuryAccountId(treasuryAccountId))
                .persist();

        final var supplyKey = new NestedCalls.KeyValue(
                Boolean.FALSE,
                contractAddress,
                new byte[0],
                new byte[0],
                Address.ZERO.toHexString()); // the key needed for token minting or burning
        final var keys = new ArrayList<TokenKey>();
        keys.add(new NestedCalls.TokenKey(
                AbstractContractCallServiceTest.KeyType.SUPPLY_KEY.getKeyTypeNumeric(), supplyKey));
        return new NestedCalls.HederaToken(
                token.getName(),
                token.getSymbol(),
                getAddressFromEntityId(treasuryAccountId), // id of the account holding the initial token supply
                tokenEntity.getMemo(), // token description encoded in UTF-8 format
                true,
                BigInteger.valueOf(10_000L),
                false,
                keys,
                new NestedCalls.Expiry(
                        BigInteger.valueOf(tokenExpiryEpochSecond()),
                        getAddressFromEntity(autoRenewAccount),
                        BigInteger.valueOf(8_000_000)));
    }

    private HederaToken getHederaToken(
            final String contractAddress,
            final TokenTypeEnum tokenType,
            final boolean withKeys,
            final boolean inheritAccountKey,
            final boolean freezeDefault,
            final Entity treasuryEntity) {
        final List<TokenKey> tokenKeys = new LinkedList<>();
        final var keyType = inheritAccountKey ? KeyValueType.INHERIT_ACCOUNT_KEY : KeyValueType.ECDSA_SECPK256K1;
        if (withKeys) {
            tokenKeys.add(new TokenKey(KeyType.KYC_KEY.getKeyTypeNumeric(), getKeyValueForType(keyType, null)));
            tokenKeys.add(new TokenKey(KeyType.FREEZE_KEY.getKeyTypeNumeric(), getKeyValueForType(keyType, null)));
        }

        return populateHederaToken(contractAddress, tokenType, treasuryEntity.toEntityId(), freezeDefault, tokenKeys);
    }

    private NestedCalls.HederaToken populateHederaToken(
            final String contractAddress,
            final TokenTypeEnum tokenType,
            final EntityId treasuryAccountId,
            boolean freezeDefault,
            List<TokenKey> tokenKeys) {
        final var autoRenewAccount =
                accountEntityWithEvmAddressPersist(); // the account that is going to be charged for token renewal upon
        // expiration
        final var tokenEntity = domainBuilder
                .entity()
                .customize(e -> e.type(TOKEN).autoRenewAccountId(autoRenewAccount.getId()))
                .persist();
        final var token = domainBuilder
                .token()
                .customize(t -> t.tokenId(tokenEntity.getId()).type(tokenType).treasuryAccountId(treasuryAccountId))
                .persist();

        final var supplyKey = new NestedCalls.KeyValue(
                Boolean.FALSE,
                contractAddress,
                new byte[0],
                new byte[0],
                Address.ZERO.toHexString()); // the key needed for token minting or burning
        tokenKeys.add(new NestedCalls.TokenKey(
                AbstractContractCallServiceTest.KeyType.SUPPLY_KEY.getKeyTypeNumeric(), supplyKey));

        return new NestedCalls.HederaToken(
                token.getName(),
                token.getSymbol(),
                getAddressFromEntityId(treasuryAccountId), // id of the account holding the initial token supply
                tokenEntity.getMemo(), // token description encoded in UTF-8 format
                true,
                BigInteger.valueOf(10_000L),
                freezeDefault,
                tokenKeys,
                new NestedCalls.Expiry(
                        BigInteger.valueOf(tokenExpiryEpochSecond()),
                        getAliasFromEntity(autoRenewAccount),
                        BigInteger.valueOf(8_000_000)));
    }

    /**
     * Adjusts the default KYC status based on the modularized services flag.
     * <p>
     * In modularized services, the KYC status behaves inversely compared to mono: - Without a KYC key:
     * `KycNotApplicable` -> returns `TRUE`. - With a KYC key: Initial status is `Revoked` -> returns `FALSE`. This
     * method toggles the status when modularized services are enabled.
     *
     * @param defaultKycStatus The initial KYC status boolean.
     * @return The adjusted KYC status boolean.
     */
    private boolean calculateDefaultKycStatus(boolean defaultKycStatus) {
        return !defaultKycStatus;
    }
}
