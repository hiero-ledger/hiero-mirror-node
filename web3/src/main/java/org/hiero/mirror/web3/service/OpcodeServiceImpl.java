// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service;

import static org.hiero.mirror.common.domain.transaction.TransactionType.CONTRACTCREATEINSTANCE;
import static org.hiero.mirror.common.util.DomainUtils.EVM_ADDRESS_LENGTH;
import static org.hiero.mirror.common.util.DomainUtils.convertToNanosMax;
import static org.hiero.mirror.web3.ApiEndpointName.OPCODES;
import static org.hiero.mirror.web3.evm.utils.EvmTokenUtils.toAddress;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;

import com.hedera.node.app.service.contract.impl.utils.ConversionUtils;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.tuweni.bytes.Bytes;
import org.hiero.mirror.common.converter.WeiBarTinyBarConverter;
import org.hiero.mirror.common.domain.contract.ContractResult;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.file.FileData;
import org.hiero.mirror.common.domain.transaction.EthereumTransaction;
import org.hiero.mirror.common.domain.transaction.Transaction;
import org.hiero.mirror.rest.model.Opcode;
import org.hiero.mirror.rest.model.OpcodesResponse;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.common.TransactionHashParameter;
import org.hiero.mirror.web3.common.TransactionIdOrHashParameter;
import org.hiero.mirror.web3.common.TransactionIdParameter;
import org.hiero.mirror.web3.controller.OpcodesProperties;
import org.hiero.mirror.web3.evm.contracts.execution.OpcodesProcessingResult;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.OpcodeContext;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.TraceMemoryBudget;
import org.hiero.mirror.web3.exception.EntityNotFoundException;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hiero.mirror.web3.repository.ContractRepository;
import org.hiero.mirror.web3.repository.ContractResultRepository;
import org.hiero.mirror.web3.repository.EthereumTransactionRepository;
import org.hiero.mirror.web3.repository.FileDataRepository;
import org.hiero.mirror.web3.repository.TransactionRepository;
import org.hiero.mirror.web3.service.model.ContractDebugParameters;
import org.hiero.mirror.web3.service.model.ContractDebugParameters.ContractDebugParametersBuilder;
import org.hiero.mirror.web3.service.model.OpcodeRequest;
import org.hiero.mirror.web3.state.CommonEntityAccessor;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.hyperledger.besu.datatypes.Address;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class OpcodeServiceImpl implements OpcodeService {

    static final String EXECUTED_OPCODES_METRIC = "hiero.mirror.web3.opcodes.executed";
    static final String MEMORY_WORDS_METRIC = "hiero.mirror.web3.opcodes.memory";
    static final String STACK_METRIC = "hiero.mirror.web3.opcodes.stack";
    static final String STORAGE_METRIC = "hiero.mirror.web3.opcodes.storage";

    private static final Address EMPTY_ADDRESS = Address.ZERO;

    private final RecordFileService recordFileService;
    private final ContractDebugService contractDebugService;
    private final TransactionExecutionService transactionExecutionService;
    private final EthereumTransactionRepository ethereumTransactionRepository;
    private final TransactionRepository transactionRepository;
    private final ContractRepository contractRepository;
    private final ContractResultRepository contractResultRepository;
    private final FileDataRepository fileDataRepository;
    private final CommonEntityAccessor commonEntityAccessor;
    private final OpcodesProperties opcodesProperties;
    private final TraceMemoryBudget traceMemoryBudget;
    private final MeterRegistry meterRegistry;
    private Counter opcodesCounter;
    private Counter memoryWordsCounter;
    private Counter stackCounter;
    private Counter storageCounter;

    @PostConstruct
    void init() {
        opcodesCounter = Counter.builder(EXECUTED_OPCODES_METRIC)
                .description("The cumulative number of opcodes executed across opcode trace requests")
                .register(meterRegistry);
        memoryWordsCounter = Counter.builder(MEMORY_WORDS_METRIC)
                .description("The cumulative number of 32-byte memory words captured across opcode trace requests")
                .register(meterRegistry);
        stackCounter = Counter.builder(STACK_METRIC)
                .description("The cumulative number of stack items captured across opcode trace requests")
                .register(meterRegistry);
        storageCounter = Counter.builder(STORAGE_METRIC)
                .description("The cumulative number of storage entries captured across opcode trace requests")
                .register(meterRegistry);
    }

    @Override
    public OpcodesResponse processOpcodeCall(@NonNull OpcodeRequest opcodeRequest) {
        return ContractCallContext.run(ctx -> {
            ctx.setApi(OPCODES);
            final var params = buildCallServiceParameters(opcodeRequest.getTransactionIdOrHashParameter());
            final var opcodeContext =
                    new OpcodeContext(opcodeRequest, (int) params.getGas() / 3, opcodesProperties, traceMemoryBudget);

            ctx.setOpcodeContext(opcodeContext);

            try {
                final OpcodesProcessingResult result = contractDebugService.processOpcodeCall(params, opcodeContext);
                return buildOpcodesResponse(result, params.getConsensusTimestamp());
            } finally {
                // Recorded regardless of outcome, so a failed trace's captured memory/stack/storage isn't missed.
                opcodesCounter.increment(opcodeContext.getExecutedOpcodes());
                memoryWordsCounter.increment(opcodeContext.getCapturedMemoryWords());
                stackCounter.increment(opcodeContext.getCapturedStack());
                storageCounter.increment(opcodeContext.getCapturedStorage());
                opcodeContext.releaseReservedBudget();
            }
        });
    }

    private ContractDebugParameters buildCallServiceParameters(
            @NonNull TransactionIdOrHashParameter transactionIdOrHash) {
        final long payerAccountId;
        final Long consensusTimestamp;
        final Transaction transaction;
        final EthereumTransaction ethereumTransaction;

        switch (transactionIdOrHash) {
            case TransactionHashParameter transactionHash -> {
                final var contractTransactionHash =
                        transactionExecutionService.resolveContractTransactionHash(transactionHash);

                consensusTimestamp = contractTransactionHash.getConsensusTimestamp();
                payerAccountId = contractTransactionHash.getPayerAccountId();
                transaction = transactionRepository
                        .findByConsensusTimestampAndPayerAccountId(consensusTimestamp, EntityId.of(payerAccountId))
                        .orElseThrow(() -> new EntityNotFoundException("Transaction not found: " + transactionHash));
                ethereumTransaction = ethereumTransactionRepository
                        .findByConsensusTimestampAndPayerAccountId(consensusTimestamp, EntityId.of(payerAccountId))
                        .orElse(null);
            }
            case TransactionIdParameter transactionId -> {
                final var validStartNs = convertToNanosMax(transactionId.validStart());
                final var requestPayerAccountId = transactionId.payerAccountId();

                final var transactionList =
                        transactionRepository.findByPayerAccountIdAndValidStartNsOrderByConsensusTimestampAsc(
                                requestPayerAccountId, validStartNs);
                if (transactionList.isEmpty()) {
                    throw new EntityNotFoundException("Transaction not found: " + transactionId);
                }

                final var parentTransaction = transactionList.getFirst();
                transaction = parentTransaction;
                consensusTimestamp = parentTransaction.getConsensusTimestamp();
                payerAccountId = requestPayerAccountId.getId();
                ethereumTransaction = ethereumTransactionRepository
                        .findByConsensusTimestampAndPayerAccountId(
                                consensusTimestamp, parentTransaction.getPayerAccountId())
                        .orElse(null);
            }
        }

        return buildCallServiceParameters(consensusTimestamp, payerAccountId, transaction, ethereumTransaction);
    }

    private OpcodesResponse buildOpcodesResponse(@NonNull OpcodesProcessingResult result, long consensusTimestamp) {
        final var recipientAddress = result.recipient();
        Entity recipientEntity = null;
        if (recipientAddress != null && !recipientAddress.equals(EMPTY_ADDRESS)) {
            recipientEntity = commonEntityAccessor
                    .get(recipientAddress, Optional.of(consensusTimestamp))
                    .orElse(null);
        }

        var address = EMPTY_ADDRESS.toHexString();
        String contractId = null;
        if (recipientEntity != null) {
            address = getEntityAddress(recipientEntity).toHexString();
            contractId = recipientEntity.toEntityId().toString();
        }

        final var txnResult = result.transactionProcessingResult();
        var returnValue = txnResult != null ? txnResult.contractCallResult() : HEX_PREFIX;
        if (returnValue == null || returnValue.isEmpty()) {
            returnValue = HEX_PREFIX;
        }

        final var opcodes = result.opcodes() != null ? result.opcodes() : new ArrayList<Opcode>();

        return new OpcodesResponse()
                .address(address)
                .contractId(contractId)
                .failed(txnResult == null || !txnResult.isSuccessful())
                .gas(txnResult != null ? txnResult.gasUsed() : 0L)
                .opcodes(opcodes)
                .returnValue(returnValue);
    }

    private ContractDebugParameters buildCallServiceParameters(
            Long consensusTimestamp, long payerAccountId, Transaction transaction, EthereumTransaction ethTransaction) {
        final var contractResult = contractResultRepository
                .findById(consensusTimestamp)
                .orElseThrow(() -> new EntityNotFoundException("Contract result not found: " + consensusTimestamp));

        final var blockType = recordFileService
                .findByTimestamp(consensusTimestamp)
                .map(recordFile -> BlockType.of(recordFile.getIndex().toString()))
                .orElse(BlockType.LATEST);

        final var transactionType = transaction.getType();
        final var params = ContractDebugParameters.builder()
                .block(blockType)
                .ethereumData(getEthereumDataBytes(ethTransaction))
                .consensusTimestamp(consensusTimestamp)
                .payerAccountId(payerAccountId)
                .gas(getGasLimit(ethTransaction, contractResult))
                .receiver(getReceiverAddress(ethTransaction, contractResult, transactionType, consensusTimestamp))
                .sender(getSenderAddress(contractResult, consensusTimestamp))
                .value(getValue(ethTransaction, contractResult));
        setCallData(params, ethTransaction, contractResult, transactionType);
        return params.build();
    }

    private Address getSenderAddress(ContractResult contractResult, long consensusTimestamp) {
        final var address =
                commonEntityAccessor.evmAddressFromId(contractResult.getSenderId(), Optional.of(consensusTimestamp));
        return address != null ? address : EMPTY_ADDRESS;
    }

    private Address getReceiverAddress(
            EthereumTransaction ethereumTransaction,
            ContractResult contractResult,
            int transactionType,
            long consensusTimestamp) {
        if (ethereumTransaction != null) {
            if (ArrayUtils.isEmpty(ethereumTransaction.getToAddress())) {
                return EMPTY_ADDRESS;
            }
            final var address = Address.wrap(Bytes.wrap(ethereumTransaction.getToAddress()));
            if (ConversionUtils.isLongZero(address)) {
                final var entity = commonEntityAccessor
                        .get(address, Optional.of(consensusTimestamp))
                        .orElse(null);
                if (entity != null) {
                    return getEntityAddress(entity);
                }
            }
            return address;
        }

        if (transactionType == CONTRACTCREATEINSTANCE.getProtoId()) {
            return EMPTY_ADDRESS;
        }
        final var contractId = EntityId.of(contractResult.getContractId());
        final var address = commonEntityAccessor.evmAddressFromId(contractId, Optional.of(consensusTimestamp));
        return address != null ? address : EMPTY_ADDRESS;
    }

    private Long getGasLimit(EthereumTransaction ethereumTransaction, ContractResult contractResult) {
        return ethereumTransaction != null ? ethereumTransaction.getGasLimit() : contractResult.getGasLimit();
    }

    /**
     * Returns the value sent with the transaction in tinybars, the unit the simulation expects. Ethereum transactions
     * store the raw RLP value in weibars, while other contract transactions already store tinybars.
     */
    private long getValue(EthereumTransaction ethereumTransaction, ContractResult contractResult) {
        if (ethereumTransaction != null) {
            return weibarToTinybar(ethereumTransaction.getValue());
        }
        final var amount = contractResult.getAmount();
        return amount != null ? amount : 0L;
    }

    /**
     * Sets the call data the network executed or, if it was offloaded, the file to read it from. The function parameters
     * of a contract create are only its constructor parameters, so its init code comes from the contract or, if the
     * create failed, from the contract result.
     */
    private void setCallData(
            ContractDebugParametersBuilder params,
            EthereumTransaction ethereumTransaction,
            ContractResult contractResult,
            int transactionType) {
        if (ethereumTransaction != null) {
            final var callData = ArrayUtils.nullToEmpty(ethereumTransaction.getCallData());
            params.callData(callData);
            // Like the consensus node, ignore the file if the transaction itself has call data
            if (callData.length == 0 && !EntityId.isEmpty(ethereumTransaction.getCallDataId())) {
                params.callDataFileId(requireFile(ethereumTransaction.getCallDataId(), contractResult));
            }
            return;
        }

        params.callData(ArrayUtils.nullToEmpty(contractResult.getFunctionParameters()));
        if (transactionType != CONTRACTCREATEINSTANCE.getProtoId()) {
            return;
        }

        if (ArrayUtils.isNotEmpty(contractResult.getFailedInitcode())) {
            params.callData(contractResult.getFailedInitcode());
            return;
        }

        final var contract =
                contractRepository.findById(contractResult.getContractId()).orElse(null);
        if (contract != null && !EntityId.isEmpty(contract.getFileId())) {
            params.callDataFileId(requireFile(contract.getFileId(), contractResult));
        } else if (contract != null && ArrayUtils.isNotEmpty(contract.getInitcode())) {
            params.callData(contract.getInitcode());
        } else {
            throw new EntityNotFoundException(
                    "Contract init code not found: " + contractResult.getConsensusTimestamp());
        }
    }

    // Without this check, a contract create whose file is missing is reported as a failed execution instead of an error
    private EntityId requireFile(EntityId fileId, ContractResult contractResult) {
        return fileDataRepository
                .getFileAtTimestamp(fileId.getId(), contractResult.getConsensusTimestamp())
                .map(FileData::getEntityId)
                .orElseThrow(() -> new EntityNotFoundException("File not found: " + fileId));
    }

    private byte[] getEthereumDataBytes(EthereumTransaction ethereumTransaction) {
        if (ethereumTransaction == null) {
            return new byte[0];
        }
        final var data = ethereumTransaction.getData();
        return data != null ? data : new byte[0];
    }

    private Address getEntityAddress(Entity entity) {
        if (entity.getEvmAddress() != null && entity.getEvmAddress().length == EVM_ADDRESS_LENGTH) {
            return Address.wrap(Bytes.wrap(entity.getEvmAddress()));
        }
        if (entity.getAlias() != null && entity.getAlias().length == EVM_ADDRESS_LENGTH) {
            return Address.wrap(Bytes.wrap(entity.getAlias()));
        }
        return EntityId.isEmpty(entity.toEntityId()) ? EMPTY_ADDRESS : toAddress(entity.toEntityId());
    }

    /**
     * Converts an Ethereum value in weibars to tinybars (1 tinybar = 10^10 weibars), rounding down like the importer
     * does for the contract result amount. The value is an unsigned RLP integer, so the bytes are read as a magnitude
     * rather than two's complement. Every amount that can exist on ledger fits in a long once converted, so a value
     * that does not is rejected explicitly instead of being truncated.
     */
    private long weibarToTinybar(byte @Nullable [] weibar) {
        final var tinybar = WeiBarTinyBarConverter.INSTANCE.convert(weibar, false);
        if (tinybar == null) {
            return 0L;
        }
        if (tinybar.bitLength() >= Long.SIZE) {
            throw new InvalidParametersException(
                    "Transaction value of %s weibars exceeds the maximum supported value of %d tinybars"
                            .formatted(new BigInteger(1, weibar), Long.MAX_VALUE));
        }
        return tinybar.longValueExact();
    }
}
