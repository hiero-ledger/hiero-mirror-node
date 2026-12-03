// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.test.e2e.acceptance.client;

import com.hedera.hashgraph.sdk.ContractExecuteTransaction;
import com.hedera.hashgraph.sdk.ContractFunctionParameters;
import com.hedera.hashgraph.sdk.ContractFunctionResult;
import com.hedera.hashgraph.sdk.ContractId;
import com.hedera.hashgraph.sdk.EthereumTransaction;
import com.hedera.hashgraph.sdk.Hbar;
import com.hedera.hashgraph.sdk.PrivateKey;
import com.hedera.hashgraph.sdk.TransactionId;
import com.hedera.hashgraph.sdk.TransactionRecord;
import com.hedera.hashgraph.sdk.TransactionRecordQuery;
import jakarta.inject.Named;
import java.math.BigInteger;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import lombok.SneakyThrows;
import org.hiero.mirror.rest.model.NetworkFee;
import org.hiero.mirror.test.e2e.acceptance.config.AcceptanceTestProperties;
import org.hiero.mirror.test.e2e.acceptance.props.ExpandedAccountId;
import org.hiero.mirror.test.e2e.acceptance.response.NetworkTransactionResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.retry.RetryTemplate;
import org.web3j.crypto.AuthorizationTuple;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.RawTransaction;
import org.web3j.crypto.TransactionEncoder;
import org.web3j.crypto.transaction.type.Transaction1559;
import org.web3j.crypto.transaction.type.TransactionType;
import org.web3j.utils.Numeric;

@Named
public class EthereumClient extends AbstractNetworkClient {

    public static final BigInteger WEIBARS_TO_TINYBARS = BigInteger.valueOf(10_000_000_000L);

    private static final String ETHEREUM_TRANSACTION = "EthereumTransaction";
    private static final long GAS_PRICE_BUFFER_PERCENT = 10L;

    private final Map<PrivateKey, BigInteger> accountNonce = new ConcurrentHashMap<>();
    private final BigInteger maxFeePerGas = WEIBARS_TO_TINYBARS.multiply(BigInteger.valueOf(60L));
    private final BigInteger gasPrice = WEIBARS_TO_TINYBARS.multiply(BigInteger.valueOf(50L));

    @Autowired
    private AcceptanceTestProperties acceptanceTestProperties;

    public EthereumClient(
            SDKClient sdkClient, RetryTemplate retryTemplate, AcceptanceTestProperties acceptanceTestProperties) {
        super(sdkClient, retryTemplate, acceptanceTestProperties);
    }

    @Override
    public void clean() {
        // Contracts created by ethereum transactions are immutable
        log.info("Can't delete contracts created by ethereum transactions");
    }

    protected BigInteger maxContractFunctionGas() {
        return BigInteger.valueOf(
                acceptanceTestProperties.getFeatureProperties().getMaxContractFunctionGas());
    }

    public NetworkTransactionResponse createContract(PrivateKey signerKey, String fileContents, long initialBalance) {
        final var value = WEIBARS_TO_TINYBARS.multiply(BigInteger.valueOf(initialBalance));
        final var rawTransaction = RawTransaction.createTransaction(
                getNonce(signerKey), gasPrice, maxContractFunctionGas(), "", value, fileContents);
        final var credentials = Credentials.create(signerKey.toStringRaw());
        final var signedTransaction = TransactionEncoder.signMessage(rawTransaction, credentials);

        final var ethereumTransaction = new EthereumTransaction()
                .setMaxGasAllowanceHbar(maxGasAllowance(rawTransaction))
                .setEthereumData(signedTransaction);
        final var memo = getMemo("Create contract");

        final var response = executeTransactionAndRetrieveReceipt(ethereumTransaction, null, null);
        final var contractId = response.getReceipt().contractId;
        log.info(
                "Created new contract {} with memo '{}' via {} in {}",
                contractId,
                memo,
                response.getTransactionId(),
                response.getStopwatch());

        final var transactionRecord = getTransactionRecord(response.getTransactionId());
        logContractFunctionResult("constructor", transactionRecord.contractFunctionResult);
        return response;
    }

    public NetworkTransactionResponse transferValue(
            ExpandedAccountId signerAccount, String toEvmAddress, BigInteger value, TransactionType type) {

        var rawTransaction = switch (type) {
            case EIP1559 ->
                RawTransaction.createTransaction(
                        acceptanceTestProperties.getNetwork().getChainId(),
                        getNonce(signerAccount.getPrivateKey()),
                        maxContractFunctionGas(),
                        toEvmAddress,
                        value,
                        "",
                        BigInteger.valueOf(20000L), // maxPriorityGas
                        maxFeePerGas);
            case EIP2930 ->
                RawTransaction.createTransaction(
                        acceptanceTestProperties.getNetwork().getChainId(),
                        getNonce(signerAccount.getPrivateKey()),
                        maxContractFunctionGas(),
                        toEvmAddress,
                        value,
                        "",
                        BigInteger.valueOf(20000L), // maxPriorityGas
                        maxFeePerGas,
                        Collections.emptyList());
            default ->
                RawTransaction.createEtherTransaction(
                        getNonce(signerAccount.getPrivateKey()),
                        gasPrice,
                        maxContractFunctionGas(),
                        toEvmAddress,
                        value);
        };

        Credentials credentials =
                Credentials.create(signerAccount.getPrivateKey().toStringRaw());
        EthereumTransaction ethereumTransaction = new EthereumTransaction()
                .setMaxGasAllowanceHbar(maxGasAllowance(rawTransaction))
                .setEthereumData(signEthereumData(rawTransaction, type, credentials));

        final var response = executeTransactionAndRetrieveReceipt(ethereumTransaction, null, signerAccount);
        log.info(
                "Transferred {} to {} via {} in {}",
                value,
                toEvmAddress,
                response.getTransactionId(),
                response.getStopwatch());
        return response;
    }

    public AuthorizationTuple createAuthorization(ExpandedAccountId authority, String delegateEvmAddress, long nonce) {
        // Chain ID 0 is valid on every chain (EIP-7702). Hedera silently ignores authorizations
        // whose chain ID is neither 0 nor the consensus network chain ID.
        return AuthorizationTuple.from(
                0L,
                Numeric.prependHexPrefix(delegateEvmAddress),
                BigInteger.valueOf(nonce),
                Credentials.create(authority.getPrivateKey().toStringRaw()));
    }

    public ContractClient.ExecuteContractResult executeContract(
            PrivateKey signerKey,
            ContractId contractId,
            String functionName,
            ContractFunctionParameters functionParameters,
            TransactionType type) {
        return executeContract(signerKey, contractId.toEvmAddress(), functionName, functionParameters, type, List.of());
    }

    public ContractClient.ExecuteContractResult executeContract(
            PrivateKey signerKey,
            String contractEvmAddress,
            String functionName,
            ContractFunctionParameters functionParameters,
            TransactionType type,
            List<AuthorizationTuple> authorizationList) {

        var callData = buildCallDataAsHexedString(functionName, functionParameters);
        var value = BigInteger.ZERO;
        var chainId = acceptanceTestProperties.getNetwork().getChainId();
        var nonce = getNonce(signerKey);
        var maxPriorityFeePerGas = BigInteger.valueOf(20000L);
        var toAddress = Numeric.prependHexPrefix(contractEvmAddress);

        // build raw transaction
        var rawTransaction = switch (type) {
            case EIP1559 ->
                RawTransaction.createTransaction(
                        chainId,
                        nonce,
                        maxContractFunctionGas(),
                        toAddress,
                        value,
                        callData,
                        maxPriorityFeePerGas,
                        maxFeePerGas);
            case EIP2930 ->
                RawTransaction.createTransaction(
                        chainId,
                        nonce,
                        maxContractFunctionGas(),
                        toAddress,
                        value,
                        callData,
                        maxPriorityFeePerGas,
                        maxFeePerGas,
                        Collections.emptyList());
            case EIP7702 ->
                RawTransaction.createTransaction(
                        chainId,
                        nonce,
                        maxPriorityFeePerGas,
                        maxFeePerGas,
                        maxContractFunctionGas(),
                        toAddress,
                        value,
                        callData,
                        Collections.emptyList(),
                        authorizationList);
            default -> RawTransaction.createTransaction(nonce, gasPrice, maxContractFunctionGas(), "", value, callData);
        };

        // sign and execute transaction
        Credentials credentials = Credentials.create(signerKey.toStringRaw());
        EthereumTransaction ethereumTransaction = new EthereumTransaction()
                .setMaxGasAllowanceHbar(maxGasAllowance(rawTransaction))
                .setEthereumData(signEthereumData(rawTransaction, type, credentials));

        var response = executeTransactionAndRetrieveReceipt(ethereumTransaction, null, null);

        TransactionRecord transactionRecord = getTransactionRecordWithChildren(response.getTransactionId());
        var contractFunctionResult = resolveContractFunctionResult(transactionRecord);
        logContractFunctionResult(functionName, contractFunctionResult);

        log.info(
                "Called contract {} function {} via {} in {}",
                toAddress,
                functionName,
                response.getTransactionId(),
                response.getStopwatch());
        return new ContractClient.ExecuteContractResult(contractFunctionResult, response);
    }

    @SneakyThrows
    private TransactionRecord getTransactionRecordWithChildren(TransactionId transactionId) {
        return retryTemplate.execute(() -> new TransactionRecordQuery()
                .setTransactionId(transactionId)
                .setIncludeChildren(true)
                .execute(client));
    }

    private static ContractFunctionResult resolveContractFunctionResult(TransactionRecord transactionRecord) {
        var result = transactionRecord.contractFunctionResult;
        if (hasOutput(result)) {
            return result;
        }
        return transactionRecord.children.stream()
                .map(child -> child.contractFunctionResult)
                .filter(EthereumClient::hasOutput)
                .findFirst()
                .orElse(result);
    }

    private static boolean hasOutput(ContractFunctionResult result) {
        return result != null && result.asBytes().length > 0;
    }

    private long getNetworkGasPrice() {
        final var fees = sdkClient.getMirrorNodeClient().getNetworkFees().getFees();
        for (final var fee : Objects.requireNonNullElse(fees, List.<NetworkFee>of())) {
            if (ETHEREUM_TRANSACTION.equals(fee.getTransactionType()) && fee.getGas() != null) {
                return fee.getGas();
            }
        }

        throw new IllegalStateException("Mirror node returned no gas price for " + ETHEREUM_TRANSACTION);
    }

    private void logContractFunctionResult(String functionName, ContractFunctionResult contractFunctionResult) {
        if (contractFunctionResult == null) {
            return;
        }

        log.trace(
                "ContractFunctionResult for function {}, contractId: {}, gasUsed: {}, logCount: {}",
                functionName,
                contractFunctionResult.contractId,
                contractFunctionResult.gasUsed,
                contractFunctionResult.logs.size());
    }

    /**
     * Returns the allowance the relayer needs to pay the gas the signed transaction doesn't cover at the network gas
     * price plus a buffer, since the network prices gas in USD and converts it at the current exchange rate.
     */
    private Hbar maxGasAllowance(final RawTransaction rawTransaction) {
        final var offeredGasPrice = rawTransaction.getTransaction() instanceof Transaction1559 transaction
                ? transaction.getMaxFeePerGas()
                : rawTransaction.getGasPrice();
        final long networkGasPrice = getNetworkGasPrice();
        final long bufferedGasPrice = Math.ceilDiv(networkGasPrice * (100L + GAS_PRICE_BUFFER_PERCENT), 100L);
        final var shortfall = BigInteger.valueOf(bufferedGasPrice)
                .subtract(offeredGasPrice.divide(WEIBARS_TO_TINYBARS))
                .max(BigInteger.ZERO);
        final var allowance = Hbar.fromTinybars(
                shortfall.multiply(rawTransaction.getGasLimit()).longValueExact());
        log.debug("Max gas allowance {} for network gas price {} tinybars", allowance, networkGasPrice);
        return allowance;
    }

    private byte[] signEthereumData(RawTransaction rawTransaction, TransactionType type, Credentials credentials) {
        return switch (type) {
            case EIP1559, EIP2930 ->
                TransactionEncoder.signMessage(
                        rawTransaction, acceptanceTestProperties.getNetwork().getChainId(), credentials);
            case EIP7702 -> TransactionEncoder.signMessage(rawTransaction, credentials);
            default -> TransactionEncoder.signMessage(rawTransaction, credentials);
        };
    }

    private BigInteger getNonce(PrivateKey accountKey) {
        return accountNonce.merge(accountKey, BigInteger.ONE, BigInteger::add).subtract(BigInteger.ONE);
    }

    private String buildCallDataAsHexedString(String functionName, ContractFunctionParameters functionParameters) {
        var parameters = functionParameters != null ? functionParameters : new ContractFunctionParameters();
        var encodedParameters = new ContractExecuteTransaction()
                .setFunction(functionName, parameters)
                .getFunctionParameters();
        return Numeric.toHexString(encodedParameters.toByteArray());
    }
}
