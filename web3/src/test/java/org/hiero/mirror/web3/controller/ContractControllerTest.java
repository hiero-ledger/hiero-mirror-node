// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.controller;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CONTRACT_REVERT_EXECUTED;
import static org.assertj.core.api.AssertionsForClassTypes.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.hiero.mirror.web3.ApiEndpointName.ACTIONS;
import static org.hiero.mirror.web3.ApiEndpointName.CALL;
import static org.hiero.mirror.web3.ApiEndpointName.SIMULATE;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;
import static org.hiero.mirror.web3.validation.HexValidator.MESSAGE;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.NOT_IMPLEMENTED;
import static org.springframework.http.HttpStatus.UNSUPPORTED_MEDIA_TYPE;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.hedera.hapi.node.base.ResponseCodeEnum;
import jakarta.annotation.Resource;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;
import java.util.stream.Stream;
import lombok.SneakyThrows;
import org.apache.commons.lang3.RandomStringUtils;
import org.apache.commons.lang3.StringUtils;
import org.hamcrest.core.StringContains;
import org.hiero.mirror.common.CommonProperties;
import org.hiero.mirror.rest.model.ActionResponse;
import org.hiero.mirror.rest.model.ActionTraceResponse;
import org.hiero.mirror.rest.model.SimulateCallError;
import org.hiero.mirror.rest.model.SimulateCallResult;
import org.hiero.mirror.rest.model.SimulateLog;
import org.hiero.mirror.rest.model.SimulateResponse;
import org.hiero.mirror.web3.ApiProperties;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.evm.contracts.execution.traceability.ActionContext;
import org.hiero.mirror.web3.evm.exception.PrecompileNotSupportedException;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.exception.BlockNumberNotFoundException;
import org.hiero.mirror.web3.exception.EntityNotFoundException;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hiero.mirror.web3.exception.MirrorEvmTransactionException;
import org.hiero.mirror.web3.exception.ThrottleException;
import org.hiero.mirror.web3.exception.TraceTimeoutException;
import org.hiero.mirror.web3.service.ContractDebugService;
import org.hiero.mirror.web3.service.ContractExecutionService;
import org.hiero.mirror.web3.service.ContractSimulateService;
import org.hiero.mirror.web3.service.model.ContractExecutionResult;
import org.hiero.mirror.web3.throttle.ThrottleManager;
import org.hiero.mirror.web3.viewmodel.ActionTraceBundle;
import org.hiero.mirror.web3.viewmodel.ActionTraceRequest;
import org.hiero.mirror.web3.viewmodel.BlockOverride;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.hiero.mirror.web3.viewmodel.GenericErrorResponse;
import org.hiero.mirror.web3.viewmodel.SimulateBlockStateCall;
import org.hiero.mirror.web3.viewmodel.SimulateRequest;
import org.hiero.mirror.web3.viewmodel.StateOverride;
import org.hiero.mirror.web3.viewmodel.StorageEntry;
import org.hiero.mirror.web3.web3j.generated.DynamicEthCalls;
import org.hiero.mirror.web3.web3j.generated.ERCTestContractHistorical;
import org.hiero.mirror.web3.web3j.generated.EthCall;
import org.hiero.mirror.web3.web3j.generated.EvmCodes;
import org.hiero.mirror.web3.web3j.generated.EvmCodesHistorical;
import org.hiero.mirror.web3.web3j.generated.ExchangeRatePrecompileHistorical;
import org.hiero.mirror.web3.web3j.generated.NestedCallsHistorical;
import org.hiero.mirror.web3.web3j.generated.PrecompileTestContractHistorical;
import org.hiero.mirror.web3.web3j.generated.TestAddressThis;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EmptySource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatcher;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@AutoConfigureMockMvc
@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
final class ContractControllerTest extends Web3IntegrationTest {

    private static final String ACTIONS_CALL_URI = "/api/v1/contracts/call/actions";
    private static final String CALL_URI = "/api/v1/contracts/call";
    private static final String SIMULATE_URI = "/api/v1/contracts/simulate";
    private static final long THROTTLE_GAS_LIMIT = 10_000_000L;
    private static final String INIT_CODE = "0x6080604052348015600f57600080fd5b5060a38061001c6000396000f3";
    private static final ActionResponse TRACE_RESPONSE =
            new ActionResponse().from("0x01").to("0x02");
    private static final List<ActionResponse> TRACE_RESPONSES = List.of(TRACE_RESPONSE);

    @Resource
    private MockMvc mockMvc;

    @Resource
    private JsonMapper jsonMapper;

    @Resource
    private EvmProperties evmProperties;

    @Resource
    private Web3Properties web3Properties;

    @MockitoBean
    private ContractExecutionService service;

    @MockitoBean
    private ContractDebugService contractDebugService;

    @MockitoBean
    private ContractSimulateService contractSimulateService;

    @MockitoBean
    private ThrottleManager throttleManager;

    private static java.util.stream.Stream<ResponseCodeEnum> serverResponseCodes() {
        return MirrorEvmTransactionException.SERVER_RESPONSE_CODES.stream();
    }

    @BeforeEach
    void setUp() {
        evmProperties.setTraceMultipleTransactions(true);
        web3Properties.setEnableBlockOverrides(true);
        web3Properties.setEnableStateOverrides(true);
        throttleManager.throttle(any(ContractCallRequest.class));
        web3Properties.getApi(CALL).setEnabled(true);
        enableActions(true);
        given(contractDebugService.processTraceCall(any(), anyLong(), any())).willReturn(TRACE_RESPONSES);
        given(service.processCall(any(), any())).willReturn(new ContractExecutionResult(HEX_PREFIX, 0L));
    }

    // The properties are beans of the shared context, so every one a test changes goes back to its configured default.
    @AfterEach
    void tearDown() {
        evmProperties.setSimulateMultipleBlocks(false);
        evmProperties.setTraceMultipleTransactions(false);
        web3Properties.setEnableBlockOverrides(false);
        web3Properties.setEnableStateOverrides(false);
        enableActions(false);
        enableSimulate(false);
    }

    @SneakyThrows
    private String convert(Object object) {
        return jsonMapper.writeValueAsString(object);
    }

    @SneakyThrows
    private ResultActions contractCall(ContractCallRequest request) {
        return mockMvc.perform(post(CALL_URI)
                .accept(MediaType.APPLICATION_JSON)
                .contentType(MediaType.APPLICATION_JSON)
                .content(convert(request)));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"0x00000000000000000000000000000000000007e7", "0x00000000000000000000000000000000000004e2"})
    void estimateGas(String to) throws Exception {
        final var request = request();
        request.setEstimate(true);
        request.setValue(0);
        request.setTo(to);
        contractCall(request).andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                DynamicEthCalls.BINARY,
                ERCTestContractHistorical.BINARY,
                EthCall.BINARY,
                EvmCodes.BINARY,
                EvmCodesHistorical.BINARY,
                ExchangeRatePrecompileHistorical.BINARY,
                NestedCallsHistorical.BINARY,
                PrecompileTestContractHistorical.BINARY,
                TestAddressThis.BINARY
            })
    void estimateGasContractDeploy(final String data) throws Exception {
        final var request = request();
        request.setEstimate(true);
        request.setValue(0);
        request.setTo(null);
        request.setData(data);
        contractCall(request).andExpect(status().isOk());
    }

    @ValueSource(longs = {2000, -2000, 16_000_000L, 0})
    @ParameterizedTest
    void estimateGasWithInvalidGasParameter(long gas) throws Exception {
        clearInvocations(throttleManager);
        final var errorString = gas < 21000L
                ? numberErrorString("gas", "greater", 21000L)
                : numberErrorString("gas", "less", 15_000_000L);
        final var request = request();
        request.setEstimate(true);
        request.setGas(gas);
        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(convert(new GenericErrorResponse(BAD_REQUEST.getReasonPhrase(), errorString))));
        verify(throttleManager, never()).throttle(any(ContractCallRequest.class));
        verify(throttleManager, never()).restore(anyLong());
    }

    @Test
    void exceedingRateLimit() throws Exception {
        var request = request();
        doThrow(new ThrottleException("")).when(throttleManager).throttle(any(ContractCallRequest.class));
        contractCall(request).andExpect(status().isTooManyRequests());
    }

    @ParameterizedTest
    @MethodSource("traceResponses")
    void actionsCallSuccess(
            final boolean traceMultipleTransactions, final int bundles, final List<ActionResponse> responses)
            throws Exception {
        evmProperties.setTraceMultipleTransactions(traceMultipleTransactions);
        given(contractDebugService.processTraceCall(any(), anyLong(), any())).willReturn(responses);

        contractActionsCall(traceRequest(bundles, 1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bundles[0].from").value("0x01"))
                .andExpect(content().string(convert(new ActionTraceResponse().bundles(responses))));

        verifyTraced(call -> call.getBlock() == BlockType.LATEST
                && !call.isOnlyTopCall()
                && call.getTransactionIndex() == -1
                && transactionCount(call) == bundles);
        verify(throttleManager).throttle(any(ActionTraceRequest.class));
    }

    @Test
    void actionsCallPassesTheThrottledGasToTheService() throws Exception {
        final var request = traceRequest(2, 1);
        final long throttledGas = 30_000_000L;
        given(throttleManager.throttle(any(ActionTraceRequest.class))).willReturn(throttledGas);

        contractActionsCall(request).andExpect(status().isOk());

        verify(contractDebugService).processTraceCall(any(ActionTraceRequest.class), eq(throttledGas), any());
    }

    @Test
    void traceMultipleTransactionsDisabledByDefault() {
        assertThat(new EvmProperties().isTraceMultipleTransactions()).isFalse();
    }

    @Test
    void actionsCallNotImplementedWhenDisabled() throws Exception {
        enableActions(false);

        contractActionsCall(traceRequest(1, 1))
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$._status.messages[0].detail").value(""));

        verify(contractDebugService, never()).processTraceCall(any(), anyLong(), any());
        verify(throttleManager, never()).throttle(any(ActionTraceRequest.class));
    }

    @ParameterizedTest
    @CsvSource({"2, 1", "1, 2"})
    void actionsCallRejectsMultipleTransactionsWhenDisabled(final int bundles, final int transactions)
            throws Exception {
        // 400, not 501, so the relay can tell this apart from a disabled endpoint and still send debug_traceCall.
        evmProperties.setTraceMultipleTransactions(false);

        assertActionsCallRejected(
                convert(traceRequest(bundles, transactions)), "debug_traceCallMany is not supported.");
    }

    @Test
    void actionsCallExceedingRateLimit() throws Exception {
        doThrow(new ThrottleException("")).when(throttleManager).throttle(any(ActionTraceRequest.class));

        contractActionsCall(traceRequest()).andExpect(status().isTooManyRequests());

        verify(contractDebugService, never()).processTraceCall(any(), anyLong(), any());
        verify(throttleManager).throttle(any(ActionTraceRequest.class));
        verify(throttleManager, never()).restore(anyLong());
    }

    @Test
    void actionsCallDoesNotRequireGzip() throws Exception {
        mockMvc.perform(post(ACTIONS_CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(convert(traceRequest())))
                .andExpect(status().isOk());
        verify(contractDebugService).processTraceCall(any(), anyLong(), any());
    }

    @Test
    void actionsCallAcceptsValueWithoutSender() throws Exception {
        contractActionsCall(traceBody("", "", "\"value\": 5,")).andExpect(status().isOk());

        // The controller leaves the missing sender to the service, which rejects the value as eth_call does.
        verifyTraced(call -> {
            final var transaction = bundle(call).getTransactions().getFirst();
            return transaction.getFrom() == null && transaction.getValue() == 5L;
        });
    }

    @Test
    void actionsCallRestoresThrottleOnInvalidParameters() throws Exception {
        // The service failed before any transaction started, so all the reserved gas is refundable.
        given(contractDebugService.processTraceCall(any(), anyLong(), any())).willAnswer(invocation -> {
            invocation.<LongConsumer>getArgument(2).accept(THROTTLE_GAS_LIMIT);
            throw new InvalidParametersException("invalid");
        });

        contractActionsCall(traceRequest()).andExpect(status().isBadRequest());
        verify(contractDebugService).processTraceCall(any(), anyLong(), any());
        verify(throttleManager).throttle(any(ActionTraceRequest.class));
        verify(throttleManager).restore(THROTTLE_GAS_LIMIT);
    }

    @Test
    void actionsCallTransactionFailureReturnsBadRequestAndRestoresRefundableGas() throws Exception {
        // The service reports the gas its transactions did not use, then fails.
        final long refundableGas = 80_000L;
        given(contractDebugService.processTraceCall(any(), anyLong(), any())).willAnswer(invocation -> {
            invocation.<LongConsumer>getArgument(2).accept(refundableGas);
            throw new MirrorEvmTransactionException(ResponseCodeEnum.PAYER_ACCOUNT_NOT_FOUND, "sender not found", "0x");
        });

        contractActionsCall(traceRequest(3, 1))
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(convert(new GenericErrorResponse(
                                ResponseCodeEnum.PAYER_ACCOUNT_NOT_FOUND.name(), "sender not found", "0x"))));
        verify(throttleManager).restore(refundableGas);
        verify(throttleManager).restore(anyLong());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void actionsCallTimeoutReturnsCollectedActions(final int bundles) throws Exception {
        final var collected = Collections.nCopies(bundles, TRACE_RESPONSE);
        given(contractDebugService.processTraceCall(any(), anyLong(), any()))
                .willThrow(new TraceTimeoutException(collected));

        contractActionsCall(traceRequest(bundles, 1))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.bundles[0].from").value("0x01"))
                .andExpect(content().string(convert(new ActionTraceResponse().bundles(collected))));
    }

    @Test
    void actionsCallReadsSnakeCaseFields() throws Exception {
        final var override =
                BlockOverride.builder().blockNumber(80L).time(1_793_619_195L).build();
        final var body = """
                {"block": "15", "only_top_call": true, "transaction_index": 3,
                 "bundles": [{"block_override": {"block_number": 80, "time": 1793619195},
                              "transactions": [{"to": "0x00000000000000000000000000000000000004e4"}]},
                             {"transactions": [{"to": "0x00000000000000000000000000000000000004e4"}]}]}
                """;

        contractActionsCall(body).andExpect(status().isOk());

        verifyTraced(call -> BlockType.of("15").equals(call.getBlock())
                && call.isOnlyTopCall()
                && call.getTransactionIndex() == 3
                && transactionCount(call) == 2
                && override.equals(call.getBundles().get(0).getBlockOverride())
                && call.getBundles().get(1).getBlockOverride().isEmpty());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            # request fields | bundle fields | transaction fields
            '' | '' | ''
            "block": null, "only_top_call": null, "state_overrides": null, "transaction_index": null, \
              | "block_override": null, "state_overrides": null, | ''
            '' | "state_overrides": [], | "state_overrides": [],
            # Only the snake_case names are bound; any other field is accepted but ignored as an unknown property
            "onlyTopCall":true, | '' | ''
            "stateOverrides":[], | '' | ''
            "timeout":"1ms", | '' | ''
            "transactionIndex":1, | '' | ''
            "unknown":1, | '' | ''
            '' | "blockOverride":{"time":1}, | ''
            '' | "block_override":{"blockNumber":1}, | ''
            '' | "stateOverrides":[], | ''
            '' | "unknown":1, | ''
            """)
    void actionsCallUsesDefaults(final String requestFields, final String bundleFields, final String transactionFields)
            throws Exception {
        contractActionsCall(traceBody(requestFields, bundleFields, transactionFields))
                .andExpect(status().isOk());

        verifyTraced(call -> BlockType.LATEST.equals(call.getBlock())
                && !call.isOnlyTopCall()
                && call.getStateOverrides().isEmpty()
                && call.getTransactionIndex() == -1
                && bundle(call).getBlockOverride().isEmpty());
    }

    @Test
    void actionsCallIgnoresUnknownNestedOverrideFields() throws Exception {
        final var body = """
                {"state_overrides": [{"address": "0x00000000000000000000000000000000000004e2", "nonce": 42,
                                      "stateDiff": [], "unknown": 1}],
                 "bundles": [{"block_override": {"time": 1, "unknown": 1},
                              "transactions": [{"to": "0x00000000000000000000000000000000000004e4"}]}]}
                """;

        contractActionsCall(body).andExpect(status().isOk());

        verifyTraced(call -> {
            final var stateOverrides = call.getStateOverrides();
            return stateOverrides.size() == 1
                    && "0x00000000000000000000000000000000000004e2"
                            .equals(stateOverrides.getFirst().getAddress())
                    && Long.valueOf(42L).equals(stateOverrides.getFirst().getNonce())
                    && Long.valueOf(1L).equals(bundle(call).getBlockOverride().time());
        });
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            # bundles, transactions, block, transaction_index, only_top_call, state overrides, bundle block_number, time
            1, 1, latest, -1, true,  0,    ,
            2, 1, latest, -1, true,  0,    ,
            1, 2, latest, -1, true,  0,    ,
            1, 1, latest, -1, false, 1,    ,
            1, 1, latest, -1, false, 2,    ,
            2, 1, latest, -1, false, 2,    ,
            2, 1, 15,      5, false, 0,    ,
            1, 1, latest,  0, false, 0,    ,
            1, 1, latest,  2, false, 0,    ,
            1, 1, pending, 5, false, 0,    ,
            2, 1, 32,     -1, false, 0,    ,
            2, 2, latest, -1, false, 0, 256, 1710874816
            """)
    void actionsCallForwardsRequest(
            final int bundles,
            final int transactions,
            final String block,
            final int transactionIndex,
            final boolean onlyTopCall,
            final int overrides,
            final Long blockNumber,
            final Long time)
            throws Exception {
        final var blockOverride =
                BlockOverride.builder().blockNumber(blockNumber).time(time).build();
        final var request = traceRequest(bundles, transactions);
        request.setBlock(BlockType.of(block));
        request.setOnlyTopCall(onlyTopCall);
        request.setStateOverrides(List.of(
                        balanceOverride("00000000000000000000000000000000000004e4", 100L),
                        balanceOverride("00000000000000000000000000000000000004e5", 200L))
                .subList(0, overrides));
        request.setTransactionIndex(transactionIndex);
        bundle(request).setBlockOverride(blockOverride);

        contractActionsCall(request).andExpect(status().isOk());

        // LATEST is recognized by identity, so it has to arrive as that constant and not as an equal copy
        verifyTraced(call -> request.equals(call)
                && (call.getBlock() == BlockType.LATEST) == (request.getBlock() == BlockType.LATEST));
        verify(throttleManager).throttle(any(ActionTraceRequest.class));
    }

    @ParameterizedTest
    @CsvSource({"0, 1, bundles", "17, 1, bundles", "1, 17, bundles[0].transactions"})
    void actionsCallRejectsInvalidSize(final int bundles, final int transactions, final String field) throws Exception {
        assertActionsCallRejected(
                convert(traceRequest(bundles, transactions)),
                "%s field size must be between 1 and %d".formatted(field, ActionTraceRequest.MAX_TRACE_TRANSACTIONS));
    }

    @ParameterizedTest
    @CsvSource({"8, 3, 24", "16, 2, 32", "2, 9, 18"})
    void actionsCallRejectsTooManyTransactionsInTotal(final int bundles, final int transactions, final int total)
            throws Exception {
        // Every bundle is within its own limit, so the message has to name the total.
        assertActionsCallRejected(
                convert(traceRequest(bundles, transactions)),
                "The request has %d transactions, but all bundles together can have %d."
                        .formatted(total, ActionTraceRequest.MAX_TRACE_TRANSACTIONS));
    }

    @Test
    void actionsCallRejectsStateOverridesWhenDisabled() throws Exception {
        web3Properties.setEnableStateOverrides(false);
        final var request = traceRequest();
        request.setStateOverrides(List.of(balanceOverride("00000000000000000000000000000000000004e4", 1L)));

        assertActionsCallRejected(convert(request), "State overrides are not supported.");
    }

    @Test
    void actionsCallRejectsBundleBlockOverrideWhenDisabled() throws Exception {
        web3Properties.setEnableBlockOverrides(false);
        final var request = traceRequest();
        bundle(request)
                .setBlockOverride(BlockOverride.builder().blockNumber(256L).build());

        assertActionsCallRejected(convert(request), "Block overrides are not supported.");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            # request fields | bundle fields | transaction fields | message
            "transaction_index": -2, | '' | '' | transaction_index field must be greater than or equal to -1
            '' | "block_override": {"block_number": -1}, | '' \
              | bundles[0].block_override.block_number field must be greater than or equal to 0
            "block": "15", | '' | "block": "earliest", | block must be set on the request, not on a transaction.
            "block": "15", | '' | "block": "15", | block must be set on the request, not on a transaction.
            "block": "15", | '' | "block": "0xf", | block must be set on the request, not on a transaction.
            "block": "15", | '' | "block_override": {"gas_limit": 1}, \
              | block_override must be set on the bundle, not on a transaction.
            "block": "15", | '' | "estimate": true, | Estimate is not supported for tracing.
            "block": "15", | '' | "state_overrides": [{"address": "0x00000000000000000000000000000000000004e4", "balance": 1}], \
              | state_overrides must be set on the request, not on a transaction.
            """)
    void actionsCallRejectsInvalidFields(
            final String requestFields, final String bundleFields, final String transactionFields, final String message)
            throws Exception {
        assertActionsCallRejected(traceBody(requestFields, bundleFields, transactionFields), message);
    }

    @Test
    void actionsCallBelowMinGasReportsTheErrorOnce() throws Exception {
        final var request = traceRequest(2, 1);
        request.getBundles().getLast().getTransactions().getFirst().setGas(1_000L);

        contractActionsCall(convert(request))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$._status.messages.length()").value(1))
                .andExpect(content().string(containsString(numberErrorString("gas", "greater", 21_000L))));
        verify(contractDebugService, never()).processTraceCall(any(), anyLong(), any());
    }

    @Test
    void actionsCallRejectsBlockOnALaterTransaction() throws Exception {
        final var request = traceRequest(2, 1);
        request.getBundles().getLast().getTransactions().getFirst().setBlock(BlockType.EARLIEST);

        assertActionsCallRejected(convert(request), "block must be set on the request, not on a transaction.");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"to\":\"0x00000000000000000000000000000000000004e4\",\"state_overrides\":[null]}",
                "{\"to\":\"0x00000000000000000000000000000000000004e4\",\"state_overrides\":[{\"address\":\"0x0000000000000000000000000000000000000001\",\"state\":[null]}]}"
            })
    void callRejectsNullElements(final String body) throws Exception {
        mockMvc.perform(post(CALL_URI).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(new StringContains("must not be null")));
        verify(service, never()).processCall(any(), any());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"bundles\":[null]}",
                "{\"bundles\":[{\"transactions\":[null]}]}",
                "{\"bundles\":[{\"transactions\":[{}]}],\"state_overrides\":[null]}",
                "{\"bundles\":[{\"transactions\":[{}]}],\"state_overrides\":[{\"address\":\"0x0000000000000000000000000000000000000001\",\"state\":[null]}]}"
            })
    void actionsCallRejectsNullElements(final String body) throws Exception {
        assertActionsCallRejected(body, "must not be null");
    }

    @ValueSource(
            strings = {
                " ",
                "0x",
                "0xghijklmno",
                "0x00000000000000000000000000000000000004e",
                "0x00000000000000000000000000000000000004e2a",
                "0x000000000000000000000000000000Z0000007e7",
                "00000000001239847e"
            })
    @ParameterizedTest
    void callInvalidTo(String to) throws Exception {
        final var request = request();
        request.setValue(0);
        request.setTo(to);
        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(new StringContains("to field")));
    }

    @Test
    void callInvalidToDueToTransfer() throws Exception {
        final var request = request();
        request.setTo(null);
        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(new StringContains("to field")));
    }

    @Test
    void callMissingTo() throws Exception {
        final var exceptionMessage = "No such contract or token";
        final var request = request();

        given(service.processCall(any(), any())).willThrow(new EntityNotFoundException(exceptionMessage));

        contractCall(request)
                .andExpect(status().isNotFound())
                .andExpect(content()
                        .string(convert(new GenericErrorResponse(NOT_FOUND.getReasonPhrase(), exceptionMessage))));
    }

    @Test
    void notFound() throws Exception {
        final var request = request();
        mockMvc.perform(post("/invalid")
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(convert(request)))
                .andExpect(status().isNotFound())
                .andExpect(content()
                        .string(convert(new GenericErrorResponse(
                                NOT_FOUND.getReasonPhrase(), "No static resource invalid for request '/invalid'."))));
    }

    @EmptySource
    @ValueSource(
            strings = {
                " ",
                "0x",
                "0xghijklmno",
                "0x00000000000000000000000000000000000004e",
                "0x00000000000000000000000000000000000004e2a",
                "0x000000000000000000000000000000Z0000007e7",
                "00000000001239847e"
            })
    @ParameterizedTest
    void callInvalidFrom(String from) throws Exception {
        final var errorString = "from field ".concat(MESSAGE);
        final var request = request();
        request.setFrom(from);
        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(convert(new GenericErrorResponse(BAD_REQUEST.getReasonPhrase(), errorString))));
    }

    @Test
    void callInvalidValue() throws Exception {
        final var error = "value field must be greater than or equal to 0";
        final var request = request();
        request.setValue(-1L);
        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(convert(new GenericErrorResponse(BAD_REQUEST.getReasonPhrase(), error))));
    }

    @Test
    void callWithExplicitNullValue() throws Exception {
        // Test contract call with explicit null value in JSON (reproduces the curl issue)
        // With spring.jackson.use-jackson2-defaults=true, Jackson should treat null as the default
        // value (0L) for primitive long fields
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"to\": \"0x00000000000000000000000000000000000004e4\", "
                                + "\"estimate\": null, "
                                + "\"value\": null, "
                                + "\"from\": null, "
                                + "\"block\": \"latest\", "
                                + "\"data\": \"0x1079023a\", "
                                + "\"gas\": " + THROTTLE_GAS_LIMIT + ", "
                                + "\"gasPrice\": null}"))
                .andExpect(status().isOk());

        // Verify that the value field defaults to 0 when explicitly set to null
        verify(service).processCall(argThat(params -> params.getValue() == 0L), any());
    }

    @Test
    void callWithMalformedJsonBody() throws Exception {
        var request = "{from: 0x00000000000000000000000000000000000004e2\"";
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request))
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(convert(new GenericErrorResponse(
                                "Bad Request",
                                "JSON parse error: Unexpected character ('f' (code 102)): was expecting double-quote to start property name",
                                StringUtils.EMPTY))));
    }

    @Test
    void callWithUnsupportedMediaTypeBody() throws Exception {
        final var request = request();
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(convert(request)))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(content()
                        .string(convert(new GenericErrorResponse(
                                UNSUPPORTED_MEDIA_TYPE.getReasonPhrase(),
                                "Content-Type 'text/plain;charset=UTF-8' is not supported"))));
    }

    @Test
    void callRevertMethodAndExpectDetailMessage() throws Exception {
        final var detailedErrorMessage = "Custom revert message";
        final var hexDataErrorMessage =
                "0x08c379a000000000000000000000000000000000000000000000000000000000000000200000000000000000000000000000000000000000000000000000000000000015437573746f6d20726576657274206d6573736167650000000000000000000000";
        final var request = request();
        request.setData("0xa26388bb");

        given(service.processCall(any(), any()))
                .willThrow(new MirrorEvmTransactionException(
                        CONTRACT_REVERT_EXECUTED, detailedErrorMessage, hexDataErrorMessage));

        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(convert(new GenericErrorResponse(
                                CONTRACT_REVERT_EXECUTED.name(), detailedErrorMessage, hexDataErrorMessage))));
    }

    @Test
    void callWithInvalidParameter() throws Exception {
        final var error = "No such contract or token";
        final var request = request();

        given(service.processCall(any(), any())).willThrow(new InvalidParametersException(error));
        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(convert(new GenericErrorResponse(BAD_REQUEST.getReasonPhrase(), error))));
    }

    @Test
    void callWithIllegalArgumentExceptionAfterExecutionRestoresRefundableGas() throws Exception {
        final var request = request();
        final long refundableGas = 21_000L;

        given(service.processCall(any(), any())).willAnswer(invocation -> {
            invocation.<LongConsumer>getArgument(1).accept(refundableGas);
            throw new IllegalArgumentException("Invalid hex value");
        });
        contractCall(request).andExpect(status().isBadRequest());
        verify(throttleManager).restore(refundableGas);
        verify(throttleManager).restore(anyLong());
    }

    @Test
    void callRestoresRefundableGas() throws Exception {
        final var request = request();
        final long refundableGas = 21_000L;

        given(service.processCall(any(), any())).willAnswer(invocation -> {
            invocation.<LongConsumer>getArgument(1).accept(refundableGas);
            return new ContractExecutionResult(HEX_PREFIX, 0L);
        });
        contractCall(request).andExpect(status().isOk());
        verify(throttleManager).restore(refundableGas);
        verify(throttleManager).restore(anyLong());
    }

    @Test
    void callWithRevertRestoresRefundableGas() throws Exception {
        final var request = request();
        final long refundableGas = 21_000L;

        given(service.processCall(any(), any())).willAnswer(invocation -> {
            invocation.<LongConsumer>getArgument(1).accept(refundableGas);
            throw new MirrorEvmTransactionException(CONTRACT_REVERT_EXECUTED, "detail", HEX_PREFIX);
        });
        contractCall(request).andExpect(status().isBadRequest());
        verify(throttleManager).restore(refundableGas);
        verify(throttleManager).restore(anyLong());
    }

    @Test
    void callWithNotSupportedPrecompile() throws Exception {
        final var request = request();

        given(service.processCall(any(), any())).willThrow(new PrecompileNotSupportedException(StringUtils.EMPTY));
        contractCall(request)
                .andExpect(status().isNotImplemented())
                .andExpect(content()
                        .string(convert(
                                new GenericErrorResponse(NOT_IMPLEMENTED.getReasonPhrase(), StringUtils.EMPTY))));
    }

    @Test
    void callInvalidGasPrice() throws Exception {
        final var errorString = numberErrorString("gasPrice", "greater", 0);
        final var request = request();
        request.setGasPrice(-1L);

        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(convert(new GenericErrorResponse(BAD_REQUEST.getReasonPhrase(), errorString))));
    }

    @Test
    void transferWithoutSender() throws Exception {
        final var request = request();
        request.setFrom(null);

        // The controller leaves the missing sender to the service, which rejects the value as no default payer pays
        // it.
        contractCall(request).andExpect(status().isOk());
        verify(service).processCall(any(), any());
    }

    @Test
    void callValidBlockTypeWithBlockHash() throws Exception {
        final var request = request();
        request.setBlock(new BlockType(HEX_PREFIX + "ef".repeat(48), BlockType.BLOCK_HASH_SENTINEL));

        contractCall(request).andExpect(status().isOk());
    }

    @Test
    void callBlockTypeNull() throws Exception {
        final var request = request();
        request.setBlock(null);
        contractCall(request).andExpect(status().isOk());
    }

    @NullAndEmptySource
    @ParameterizedTest
    @ValueSource(strings = {"earliest", "latest", "0", "pending", "safe", "finalized"})
    void callValidBlockType(String value) throws Exception {
        final var request = request();
        request.setBlock(BlockType.of(value));

        contractCall(request).andExpect(status().isOk());
    }

    @Test
    void callNegativeBlock() throws Exception {
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"block\": \"-1\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void callWithBlockNumberNotFoundExceptionTest() throws Exception {
        final var request = request();
        given(service.processCall(any(), any())).willThrow(new BlockNumberNotFoundException());

        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(convert(
                                new GenericErrorResponse(BAD_REQUEST.getReasonPhrase(), "Unknown block number"))));
    }

    @ParameterizedTest
    @MethodSource("serverResponseCodes")
    void serverErrorStatusesDoNotLeakErrorDetailsToClient(ResponseCodeEnum responseCode) throws Exception {
        final var request = request();
        request.setData("0xa26388bb");

        given(service.processCall(any(), any()))
                .willThrow(new MirrorEvmTransactionException(responseCode, "internal detail", "0xdeadbeef"));

        // On 5xx the detail and data must be redacted so internal server-side state is never leaked to the client.
        contractCall(request)
                .andExpect(status().isInternalServerError())
                .andExpect(content()
                        .string(convert(
                                new GenericErrorResponse(responseCode.name(), StringUtils.EMPTY, StringUtils.EMPTY))));
    }

    @Test
    void callSuccess() throws Exception {
        final var request = request();
        request.setData("0x1079023a0000000000000000000000000000000000000000000000000000000000000156");
        request.setValue(0);

        contractCall(request).andExpect(status().isOk());
    }

    @NullSource
    @ValueSource(strings = {"", "0x"})
    @ParameterizedTest
    void callSuccessWithNullAndEmptyData(String data) throws Exception {
        final var request = request();
        request.setData(data);
        request.setValue(0);

        contractCall(request).andExpect(status().isOk());
    }

    @Test
    void callSuccessOnContractCreateWithMissingFrom() throws Exception {
        final var request = request();
        request.setFrom(null);
        request.setData(INIT_CODE);
        request.setValue(0);
        request.setEstimate(false);

        contractCall(request).andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "1aa", "0x1aa"})
    void callBadRequestWithInvalidHexData(String data) throws Exception {
        clearInvocations(throttleManager);
        final var request = request();
        request.setData(data);
        request.setValue(0);

        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(new StringContains("data field invalid hexadecimal string")));

        verify(throttleManager, never()).throttle(any(ContractCallRequest.class));
        verify(throttleManager, never()).restore(anyLong());
        verify(service, never()).processCall(any(), any());
    }

    @Test
    void callFromWithUpperCaseHexPrefixDoesNotThrottle() throws Exception {
        clearInvocations(throttleManager);
        final var request = request();
        request.setFrom("0X00000000000000000000000000000000000004e2");
        request.setValue(0);

        contractCall(request).andExpect(status().isBadRequest());

        verify(throttleManager, never()).throttle(any(ContractCallRequest.class));
        verify(throttleManager, never()).restore(anyLong());
        verify(service, never()).processCall(any(), any());
    }

    @Test
    void callToWithUpperCaseHexPrefixDoesNotThrottle() throws Exception {
        clearInvocations(throttleManager);
        final var request = request();
        request.setTo("0X00000000000000000000000000000000000004e4");
        request.setValue(0);

        contractCall(request).andExpect(status().isBadRequest());

        verify(throttleManager, never()).throttle(any(ContractCallRequest.class));
        verify(throttleManager, never()).restore(anyLong());
        verify(service, never()).processCall(any(), any());
    }

    @Test
    void callBadRequestWithInvalidHexData() throws Exception {
        var invalidHexData = "0x12345z";

        var request = request();
        request.setData(invalidHexData);

        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(new StringContains("data field invalid hexadecimal string")));
    }

    @Test
    void callOkWithMixedCharactersHexData() throws Exception {
        var mixedCharactersData = "0xaBeCd0";

        var request = request();
        request.setData(mixedCharactersData);

        contractCall(request).andExpect(status().isOk());
    }

    @Test
    void transferSuccess() throws Exception {
        final var request = request();
        request.setData(null);

        contractCall(request).andExpect(status().isOk());
    }

    /*
     * https://stackoverflow.com/questions/62723224/webtestclient-cors-with-spring-boot-and-webflux
     * The Spring WebTestClient CORS testing requires that the URI contain any hostname and port.
     */
    @Test
    void callSuccessCors() throws Exception {
        mockMvc.perform(options(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Origin", "http://example.com")
                        .header("Access-Control-Request-Method", "POST"))
                .andExpect(header().string("Access-Control-Allow-Origin", "*"))
                .andExpect(header().string("Access-Control-Allow-Methods", "GET,HEAD,POST"))
                .andExpect(header().string("Access-Control-Expose-Headers", CommonProperties.CLUSTER_ID_HEADER));
    }

    @Test
    void callSuccessReturnsClusterIdHeader() throws Exception {
        contractCall(request())
                .andExpect(status().isOk())
                .andExpect(header().string(
                                CommonProperties.CLUSTER_ID_HEADER,
                                CommonProperties.getInstance().getClusterId()));
    }

    @Test
    @SneakyThrows
    void handlesQueryTimeoutBeginningTransaction(final CapturedOutput capturedOutput) {
        final var request = request();
        given(service.processCall(any(), any()))
                .willThrow(new CannotCreateTransactionException(
                        "Could not open JDBC Connection for transaction", new QueryTimeoutException("Query timeout")));

        contractCall(request)
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().string(convert(new GenericErrorResponse("Service Unavailable"))));
        assertThat(capturedOutput.getOut()).contains("503 Query timeout");
    }

    @Test
    @SneakyThrows
    void handlesQueryTimeoutException(CapturedOutput capturedOutput) {
        final var request = request();
        given(service.processCall(any(), any())).willThrow(new QueryTimeoutException("Query timeout"));

        contractCall(request)
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(
                                CommonProperties.CLUSTER_ID_HEADER,
                                CommonProperties.getInstance().getClusterId()))
                .andExpect(content().string(convert(new GenericErrorResponse("Service Unavailable"))));
        assertThat(capturedOutput.getOut()).contains("503 Query timeout");
    }

    @Test
    @SneakyThrows
    void handlesQueryTimeoutWithCauseBeginningTransaction(final CapturedOutput capturedOutput) {
        final var request = request();
        given(service.processCall(any(), any()))
                .willThrow(new CannotCreateTransactionException(
                        "Could not open JDBC Connection for transaction",
                        new QueryTimeoutException("Query timeout", new SQLException("canceling statement", "57014"))));

        contractCall(request)
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().string(convert(new GenericErrorResponse("Service Unavailable"))));
        assertThat(capturedOutput.getOut()).contains("503 Query timeout");
    }

    @Test
    @SneakyThrows
    void handlesUnrelatedTransactionFailure() {
        final var request = request();
        given(service.processCall(any(), any()))
                .willThrow(new CannotCreateTransactionException(
                        "Could not open JDBC Connection for transaction", new IllegalStateException("Pool closed")));

        contractCall(request).andExpect(status().isInternalServerError());
    }

    // ── State override tests ──────────────────────────────────────────────────

    @Test
    void callWithStateOverrideDisabled() throws Exception {
        web3Properties.setEnableStateOverrides(false);
        final var override = new StateOverride();
        override.setAddress("0x00000000000000000000000000000000000004e4");
        override.setCode("0x6080604052");
        final var request = request();
        request.setStateOverrides(List.of(override));
        contractCall(request).andExpect(status().isBadRequest());
    }

    @Test
    void callWithMaxStateOverrides() throws Exception {
        final var overrides = new ArrayList<StateOverride>();
        for (int i = 0; i < 11; i++) {
            final var override = new StateOverride();
            override.setAddress("0x00000000000000000000000000000000000004e4");
            overrides.add(override);
        }
        final var request = request();
        request.setStateOverrides(overrides);
        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(new StringContains("state_overrides field size must be between 0 and 10")));
    }

    @Test
    void callWithStateOverrideBalance() throws Exception {
        final var override = new StateOverride();
        override.setAddress("0x00000000000000000000000000000000000004e2");
        override.setBalance(100_000_000L); // 1 HBAR in tinybars
        final var request = request();
        request.setStateOverrides(List.of(override));
        contractCall(request).andExpect(status().isOk());
    }

    @Test
    void callWithStateOverrideNonce() throws Exception {
        final var override = new StateOverride();
        override.setAddress("0x00000000000000000000000000000000000004e2");
        override.setNonce(42L);
        final var request = request();
        request.setStateOverrides(List.of(override));
        contractCall(request).andExpect(status().isOk());
    }

    @Test
    void callWithStateOverrideCode() throws Exception {
        final var override = new StateOverride();
        override.setAddress("0x00000000000000000000000000000000000004e4");
        override.setCode("0x6080604052");
        final var request = request();
        request.setStateOverrides(List.of(override));
        contractCall(request).andExpect(status().isOk());
    }

    @Test
    void callWithStateOverrideCodeExceedsMax() throws Exception {
        final var override = new StateOverride();
        override.setAddress("0x00000000000000000000000000000000000004e4");
        override.setCode("0x" + RandomStringUtils.secure().next(StateOverride.CODE_MAX_LENGTH + 1, "0123456789abcdef"));
        final var request = request();
        request.setStateOverrides(List.of(override));
        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(new StringContains("code field invalid hexadecimal string")));
    }

    @Test
    void callWithStateOverrideStateDiff() throws Exception {
        final var entry = new StorageEntry();
        entry.setKey("0x0000000000000000000000000000000000000000000000000000000000000001");
        entry.setValue("0x0000000000000000000000000000000000000000000000000000000000000064");
        final var override = new StateOverride();
        override.setAddress("0x00000000000000000000000000000000000004e4");
        override.setStateDiff(List.of(entry));
        final var request = request();
        request.setStateOverrides(List.of(override));
        contractCall(request).andExpect(status().isOk());
    }

    @Test
    void callWithStateOverrideFullState() throws Exception {
        final var entry = new StorageEntry();
        entry.setKey("0x0000000000000000000000000000000000000000000000000000000000000000");
        entry.setValue("0x00000000000000000000000000000000000000000000000000000000deadbeef");
        final var override = new StateOverride();
        override.setAddress("0x00000000000000000000000000000000000004e4");
        override.setState(List.of(entry));
        final var request = request();
        request.setStateOverrides(List.of(override));
        contractCall(request).andExpect(status().isOk());
    }

    @Test
    void callWithStateOverrideMutuallyExclusiveStateAndStateDiff() throws Exception {
        final var stateEntry = new StorageEntry();
        stateEntry.setKey("0x0000000000000000000000000000000000000000000000000000000000000001");
        stateEntry.setValue("0x0000000000000000000000000000000000000000000000000000000000000001");
        final var diffEntry = new StorageEntry();
        diffEntry.setKey("0x0000000000000000000000000000000000000000000000000000000000000002");
        diffEntry.setValue("0x0000000000000000000000000000000000000000000000000000000000000002");
        final var override = new StateOverride();
        override.setAddress("0x00000000000000000000000000000000000004e4");
        override.setState(List.of(stateEntry));
        override.setStateDiff(List.of(diffEntry));
        final var request = request();
        request.setStateOverrides(List.of(override));

        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(new StringContains("state and state_diff are mutually exclusive")));
    }

    @Test
    void callWithStateOverrideInvalidAddressKey() throws Exception {
        final var override = new StateOverride();
        override.setAddress("0x1234"); // too short (not 40 hex chars)
        override.setBalance(1L);
        final var request = request();
        request.setStateOverrides(List.of(override));

        contractCall(request).andExpect(status().isBadRequest());
    }

    @Test
    void callWithStateOverrideUpperCaseAddressPrefix() throws Exception {
        final var override = new StateOverride();
        override.setAddress("0X00000000000000000000000000000000000004e4");
        override.setBalance(1L);
        final var request = request();
        request.setStateOverrides(List.of(override));

        contractCall(request).andExpect(status().isOk());

        web3Properties.setEnableStateOverrides(false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"balance", "nonce"})
    void callWithStateOverrideNegativeNumber(final String field) throws Exception {
        final var override = new StateOverride();
        override.setAddress("0x00000000000000000000000000000000000004e2");
        if ("balance".equals(field)) {
            override.setBalance(-1L);
        } else {
            override.setNonce(-1L);
        }
        final var request = request();
        request.setStateOverrides(List.of(override));

        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(new StringContains(
                                "state_overrides[0]." + field + " field must be greater than or equal to 0")));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "null",
                "{\"address\":\"0x1234\"}",
                "{\"address\":\"0x00000000000000000000000000000000000004e2\",\"balance\":-1}",
                "{\"address\":\"0x00000000000000000000000000000000000004e2\",\"state\":[null]}",
                "{\"address\":\"0x00000000000000000000000000000000000004e2\",\"state\":[{\"key\":\"0x1\",\"value\":\"0x0000000000000000000000000000000000000000000000000000000000000001\"}]}",
                "{\"address\":\"0x00000000000000000000000000000000000004e2\",\"state_diff\":[{\"key\":\"0x1\",\"value\":\"0x0000000000000000000000000000000000000000000000000000000000000001\"}]}"
            })
    void stateOverrideErrorIsReportedOnce(final String override) throws Exception {
        final var call = "{\"to\":\"0x00000000000000000000000000000000000004e4\",\"state_overrides\":[%s]}";
        final var actions =
                "{\"bundles\":[{\"transactions\":[{\"to\":\"0x00000000000000000000000000000000000004e4\"}]}],\"state_overrides\":[%s]}";

        for (final var request :
                Map.of(CALL_URI, call, ACTIONS_CALL_URI, actions).entrySet()) {
            mockMvc.perform(post(request.getKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(request.getValue().formatted(override)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$._status.messages.length()").value(1));
        }
    }

    @ParameterizedTest
    @CsvSource({
        "balance, \"0x1\"",
        "balance, \"abc\"",
        "balance, \"100\"",
        "balance, \"\"",
        "balance, 1.5",
        "balance, 1.0",
        "balance, 1e2",
        "balance, 9223372036854775808",
        "balance, 18446744073709551615",
        "balance, true",
        "balance, []",
        "nonce, \"0x2a\"",
        "nonce, \"abc\"",
        "nonce, \"5\"",
        "nonce, \" 7 \"",
        "nonce, 1.5",
        "nonce, 1.0",
        "nonce, 9223372036854775808",
        "nonce, 18446744073709551615",
        "nonce, true",
        "nonce, {}"
    })
    void callWithStateOverrideInvalidNumber(final String field, final String value) throws Exception {
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(stateOverrideJson(field, value)))
                .andExpect(status().isBadRequest());
    }

    @ParameterizedTest
    @CsvSource({"balance, 0", "balance, 9223372036854775807", "nonce, 0", "nonce, 9223372036854775807"})
    void callWithStateOverrideBoundaryNumber(final String field, final String value) throws Exception {
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(stateOverrideJson(field, value)))
                .andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(strings = {"balance", "nonce"})
    void callWithStateOverrideNullNumber(final String field) throws Exception {
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(stateOverrideJson(field, "null")))
                .andExpect(status().isOk());
    }

    @Test
    void callRejectsBlockOverrideWhenDisabled() throws Exception {
        web3Properties.setEnableBlockOverrides(false);
        final var request = request();
        final var override = BlockOverride.builder().blockNumber(256L).build();
        request.setBlockOverride(override);

        // The reason is the detail, without the status prefix of the exception message.
        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(convert(new GenericErrorResponse(
                                BAD_REQUEST.getReasonPhrase(), "Block overrides are not supported.", ""))));
        verify(service, never()).processCall(any(), any());
    }

    @ParameterizedTest
    @EnumSource(
            value = HttpStatus.class,
            names = {"INTERNAL_SERVER_ERROR", "NOT_IMPLEMENTED", "SERVICE_UNAVAILABLE"})
    void callServerErrorReasonIsNotReturned(final HttpStatus httpStatus) throws Exception {
        given(service.processCall(any(), any()))
                .willThrow(new ResponseStatusException(httpStatus, "internal reason at 10.0.0.1"));

        contractCall(request())
                .andExpect(status().is(httpStatus.value()))
                .andExpect(content().string(convert(new GenericErrorResponse(httpStatus.getReasonPhrase(), "", ""))));
    }

    @Test
    void callWithoutBlockOverrideSucceedsWhenBlockOverridesDisabled() throws Exception {
        web3Properties.setEnableBlockOverrides(false);
        given(service.processCall(any(), any())).willReturn(new ContractExecutionResult("0x0", 0L));

        contractCall(request()).andExpect(status().isOk());
        verify(service).processCall(argThat(params -> params.getBlockOverride().isEmpty()), any());
    }

    @Test
    void callAcceptsBlockOverrideNumber() throws Exception {
        given(service.processCall(any(), any())).willReturn(new ContractExecutionResult("0x0", 0L));
        final var request = request();
        final var override = BlockOverride.builder().blockNumber(256L).build();
        request.setBlockOverride(override);

        contractCall(request).andExpect(status().isOk());
        verify(service)
                .processCall(
                        argThat(params -> {
                            final var blockOverride = params.getBlockOverride();
                            return Long.valueOf(256L).equals(blockOverride.blockNumber())
                                    && blockOverride.time() == null;
                        }),
                        any());
    }

    @Test
    void callAcceptsBlockOverrideTime() throws Exception {
        given(service.processCall(any(), any())).willReturn(new ContractExecutionResult("0x0", 0L));
        final var request = request();
        final var override = BlockOverride.builder().time(1710874816L).build();
        request.setBlockOverride(override);

        contractCall(request).andExpect(status().isOk());
        verify(service)
                .processCall(
                        argThat(params -> {
                            final var blockOverride = params.getBlockOverride();
                            return Long.valueOf(1710874816L).equals(blockOverride.time())
                                    && blockOverride.blockNumber() == null;
                        }),
                        any());
    }

    @Test
    void callAcceptsBlockOverrideNumberAndTime() throws Exception {
        given(service.processCall(any(), any())).willReturn(new ContractExecutionResult("0x0", 0L));
        final var request = request();
        final var override =
                BlockOverride.builder().blockNumber(256L).time(1710874816L).build();
        request.setBlockOverride(override);

        contractCall(request).andExpect(status().isOk());
        verify(service)
                .processCall(
                        argThat(params -> {
                            final var blockOverride = params.getBlockOverride();
                            return Long.valueOf(256L).equals(blockOverride.blockNumber())
                                    && Long.valueOf(1710874816L).equals(blockOverride.time());
                        }),
                        any());
    }

    @Test
    void callAcceptsEveryBlockOverrideField() throws Exception {
        given(service.processCall(any(), any())).willReturn(new ContractExecutionResult("0x0", 0L));
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"to":"0x00000000000000000000000000000000000004e4",
                                 "block_override":{"base_fee_per_gas":0,"blob_base_fee":1,"block_number":80,
                                 "fee_recipient":"0x0000000000000000000000000000000000000062","gas_limit":15000000,
                                 "prev_randao":123456789,"time":1793619195}}
                                """))
                .andExpect(status().isOk());
        verify(service)
                .processCall(
                        argThat(params -> {
                            final var blockOverride = params.getBlockOverride();
                            return Long.valueOf(0L).equals(blockOverride.baseFeePerGas())
                                    && Long.valueOf(1L).equals(blockOverride.blobBaseFee())
                                    && Long.valueOf(80L).equals(blockOverride.blockNumber())
                                    && "0x0000000000000000000000000000000000000062".equals(blockOverride.feeRecipient())
                                    && Long.valueOf(15_000_000L).equals(blockOverride.gasLimit())
                                    && Long.valueOf(123_456_789L).equals(blockOverride.prevRandao())
                                    && Long.valueOf(1_793_619_195L).equals(blockOverride.time());
                        }),
                        any());
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "base_fee_per_gas | -1",
                "base_fee_per_gas | \"abc\"",
                "base_fee_per_gas | 9223372036854775808",
                "blob_base_fee    | 0",
                "blob_base_fee    | -1",
                "block_number     | -1",
                "block_number     | true",
                "block_number     | \"80\"",
                "block_number     | 80.0",
                "fee_recipient    | \"0x62\"",
                "fee_recipient    | \"0x00000000000000000000000000000000000000zz\"",
                "gas_limit        | 0",
                "gas_limit        | -1",
                "prev_randao      | -1",
                "prev_randao      | 18446744073709551615",
                "time             | -1",
                "time             | 9223372036854775808",
                "time             | []",
                "time             | 1.5",
                "time             | 1e2",
            })
    void callRejectsInvalidBlockOverrideField(final String field, final String value) throws Exception {
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"to":"0x00000000000000000000000000000000000004e4","block_override":{"%s":%s}}
                                """.formatted(field, value)))
                .andExpect(status().isBadRequest());
        verify(service, never()).processCall(any(), any());
    }

    // Only the snake_case name is bound; the camelCase name is accepted but ignored as an unknown property
    @ParameterizedTest
    @CsvSource({"block_override, true", "blockOverride, false"})
    void callAcceptsBlockOverrideFieldName(final String field, final boolean applied) throws Exception {
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"to":"0x00000000000000000000000000000000000004e4","%s":{"block_number":80,"time":1}}
                                """.formatted(field)))
                .andExpect(status().isOk());
        verify(service)
                .processCall(
                        argThat(params -> {
                            final var blockOverride = params.getBlockOverride();
                            if (!applied) {
                                return blockOverride.isEmpty();
                            }
                            return Long.valueOf(80L).equals(blockOverride.blockNumber())
                                    && Long.valueOf(1L).equals(blockOverride.time());
                        }),
                        any());
    }

    // Only the snake_case name is bound; the camelCase name is accepted but ignored as an unknown property
    @ParameterizedTest
    @CsvSource({"state_overrides, true", "stateOverrides, false"})
    void callAcceptsStateOverridesFieldName(final String field, final boolean applied) throws Exception {
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"to":"0x00000000000000000000000000000000000004e4",
                                 "%s":[{"address":"0x00000000000000000000000000000000000004e2","nonce":42}]}
                                """.formatted(field)))
                .andExpect(status().isOk());
        verify(service)
                .processCall(
                        argThat(params -> {
                            final var stateOverrides = params.getStateOverrides();
                            if (!applied) {
                                return stateOverrides.isEmpty();
                            }
                            return stateOverrides.size() == 1
                                    && "0x00000000000000000000000000000000000004e2"
                                            .equals(stateOverrides.getFirst().getAddress())
                                    && Long.valueOf(42L)
                                            .equals(stateOverrides.getFirst().getNonce());
                        }),
                        any());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"nonce\":\"0x1\"",
                "\"nonce\":1",
                "\"input\":\"0x1079023a\"",
                "\"chainId\":\"0x128\"",
                "\"type\":\"0x2\"",
                "\"accessList\":[]",
                "\"maxFeePerGas\":\"0x1\"",
                "\"maxPriorityFeePerGas\":\"0x1\"",
                "\"unknown\":{\"nested\":[1,2,3]}",
            })
    void callIgnoresUnknownField(final String field) throws Exception {
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"to":"0x00000000000000000000000000000000000004e4","gasPrice":100,%s}
                                """.formatted(field)))
                .andExpect(status().isOk());
        verify(service)
                .processCall(
                        argThat(params -> params.getGasPrice() == 100L
                                && "0x00000000000000000000000000000000000004e4"
                                        .equals(params.getReceiver().toHexString())),
                        any());
    }

    @Test
    void callIgnoresUnknownNestedOverrideFields() throws Exception {
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"to":"0x00000000000000000000000000000000000004e4",
                                 "block_override":{"time":1,"unknown":1},
                                 "state_overrides":[{"address":"0x00000000000000000000000000000000000004e2",
                                                     "nonce":42,"unknown":1}]}
                                """))
                .andExpect(status().isOk());
        verify(service)
                .processCall(
                        argThat(params -> Long.valueOf(1L)
                                        .equals(params.getBlockOverride().time())
                                && params.getStateOverrides().size() == 1
                                && Long.valueOf(42L)
                                        .equals(params.getStateOverrides()
                                                .getFirst()
                                                .getNonce())),
                        any());
    }

    @Test
    void callRejectsRequestExceedingJsonConstraints() throws Exception {
        final var overrides = String.join(",", Collections.nCopies(1_800, "{\"address\":\"a\"}"));
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"to":"0x00000000000000000000000000000000000004e4","state_overrides":[%s]}
                                """.formatted(overrides)))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(new StringContains("Token count")));
        verify(service, never()).processCall(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"gasPrice", "gas_price"})
    void callAcceptsGasPriceCamelCaseAndSnakeCase(final String field) throws Exception {
        given(service.processCall(any(), any())).willReturn(new ContractExecutionResult("0x0", 0L));
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"to":"0x00000000000000000000000000000000000004e4","%s":100}
                                """.formatted(field)))
                .andExpect(status().isOk());
        verify(service).processCall(argThat(params -> params.getGasPrice() == 100L), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"gasPrice", "gas_price"})
    void callRejectsNegativeGasPriceForEitherName(final String field) throws Exception {
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"to":"0x00000000000000000000000000000000000004e4","%s":-1}
                                """.formatted(field)))
                .andExpect(status().isBadRequest());
        verify(service, never()).processCall(any(), any());
    }

    /** Expects a 400 with the message, returned before the request is throttled or traced. */
    private void assertActionsCallRejected(final String body, final String message) throws Exception {
        contractActionsCall(body)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(new StringContains(message)));
        verify(contractDebugService, never()).processTraceCall(any(), anyLong(), any());
        verify(throttleManager, never()).throttle(any(ActionTraceRequest.class));
    }

    private static StateOverride balanceOverride(final String address, final long balance) {
        final var override = new StateOverride();
        override.setAddress(address);
        override.setBalance(balance);
        return override;
    }

    private static ActionTraceBundle bundle(final ActionTraceRequest request) {
        return request.getBundles().getFirst();
    }

    private ResultActions contractActionsCall(final ActionTraceRequest request) throws Exception {
        return contractActionsCall(convert(request));
    }

    /** Posts a raw JSON body, so the snake_case field names of the public API are checked as clients send them. */
    private ResultActions contractActionsCall(final String body) throws Exception {
        return mockMvc.perform(post(ACTIONS_CALL_URI)
                .accept(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.ACCEPT_ENCODING, "gzip")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private void enableActions(final boolean enabled) {
        web3Properties
                .getApi()
                .computeIfAbsent(ACTIONS, _ -> new ApiProperties())
                .setEnabled(enabled);
    }

    private ContractCallRequest request() {
        final var request = new ContractCallRequest();
        request.setBlock(BlockType.LATEST);
        request.setData("0x1079023a");
        request.setFrom("0x00000000000000000000000000000000000004e2");
        request.setGas(THROTTLE_GAS_LIMIT);
        request.setGasPrice(78282329L);
        request.setTo("0x00000000000000000000000000000000000004e4");
        request.setValue(23);
        return request;
    }

    private String stateOverrideJson(final String field, final String value) {
        return """
                {"to": "0x00000000000000000000000000000000000004e4",
                 "state_overrides": [{"address": "0x00000000000000000000000000000000000004e2", "%s": %s}]}
                """.formatted(field, value);
    }

    /** A single-transaction trace body. Each argument is empty or holds extra JSON fields ending with a comma. */
    private static String traceBody(final String request, final String bundle, final String transaction) {
        return """
                {%s "bundles": [{%s "transactions": [{%s "to": "0x00000000000000000000000000000000000004e4"}]}]}
                """.formatted(request, bundle, transaction);
    }

    private ActionTraceRequest traceRequest() {
        return traceRequest(1, 1);
    }

    private ActionTraceRequest traceRequest(final int bundles, final int transactions) {
        final var request = new ActionTraceRequest();
        for (int i = 0; i < bundles; i++) {
            final var bundle = new ActionTraceBundle();
            bundle.setTransactions(
                    Stream.generate(this::request).limit(transactions).toList());
            request.getBundles().add(bundle);
        }
        return request;
    }

    private static Stream<Arguments> traceResponses() {
        final var second = new ActionResponse().from("0x03").to("0x04");
        final var reverted =
                new ActionResponse().from("0x01").to("0x02").error("REVERT").revertReason("0x08c379a0");
        // The tracer retains at most ActionContext.MAX_DEPTH frames, so that is the deepest response to serialize.
        var nested = new ActionResponse().from("0x01");
        for (int i = 1; i < ActionContext.MAX_DEPTH; i++) {
            nested = new ActionResponse().from("0x01").calls(List.of(nested));
        }
        return Stream.of(
                argumentSet("one transaction", true, 1, TRACE_RESPONSES),
                argumentSet("one transaction, multiple transactions disabled", false, 1, TRACE_RESPONSES),
                argumentSet("two bundles", true, 2, List.of(TRACE_RESPONSE, second)),
                argumentSet("revert payload", true, 1, List.of(reverted)),
                argumentSet("deeply nested calls", true, 1, List.of(nested)));
    }

    private static int transactionCount(final ActionTraceRequest request) {
        return request.getBundles().stream()
                .mapToInt(bundle -> bundle.getTransactions().size())
                .sum();
    }

    private void verifyTraced(final ArgumentMatcher<ActionTraceRequest> matcher) {
        verify(contractDebugService).processTraceCall(argThat(matcher), anyLong(), any());
    }

    private String numberErrorString(String field, String direction, long num) {
        return String.format("%s field must be %s than or equal to %d", field, direction, num);
    }

    private void enableSimulate(final boolean enabled) {
        web3Properties
                .getApi()
                .computeIfAbsent(SIMULATE, _ -> new ApiProperties())
                .setEnabled(enabled);
    }

    @SneakyThrows
    private ResultActions simulate(SimulateRequest request) {
        return simulate(convert(request));
    }

    @SneakyThrows
    private ResultActions simulate(String requestBody) {
        return mockMvc.perform(post(SIMULATE_URI)
                .accept(MediaType.APPLICATION_JSON)
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody));
    }

    private SimulateRequest simulateRequest(int callCount) {
        final var calls = new ArrayList<ContractCallRequest>();
        for (int i = 0; i < callCount; i++) {
            final var call = new ContractCallRequest();
            call.setTo("0x00000000000000000000000000000000000004e4");
            calls.add(call);
        }
        final var blockStateCall = new SimulateBlockStateCall();
        blockStateCall.setCalls(calls);
        final var request = new SimulateRequest();
        request.setBlockStateCalls(List.of(blockStateCall));
        return request;
    }

    @Test
    void simulateSuccess() throws Exception {
        enableSimulate(true);
        final var request = simulateRequest(1);
        final var response = new SimulateResponse().result(List.of());
        given(contractSimulateService.simulate(eq(request), anyLong(), any())).willReturn(response);

        simulate(request).andExpect(status().isOk()).andExpect(content().string(convert(response)));
    }

    @Test
    void simulateThrottlesOnceAndRestoresRefundableGas() throws Exception {
        enableSimulate(true);
        final var request = simulateRequest(2);
        final long refundableGas = 21_000L;
        given(contractSimulateService.simulate(any(SimulateRequest.class), anyLong(), any()))
                .willAnswer(invocation -> {
                    invocation.<LongConsumer>getArgument(2).accept(refundableGas);
                    return new SimulateResponse().result(List.of());
                });

        simulate(request).andExpect(status().isOk());

        verify(throttleManager).throttle(request);
        verify(throttleManager, never()).throttle(any(ContractCallRequest.class));
        verify(throttleManager).restore(refundableGas);
        verify(throttleManager).restore(anyLong());
    }

    @Test
    void simulatePassesTheThrottledGasToTheService() throws Exception {
        enableSimulate(true);
        final var request = simulateRequest(2);
        final long throttledGas = 30_000_000L;
        given(throttleManager.throttle(any(SimulateRequest.class))).willReturn(throttledGas);
        given(contractSimulateService.simulate(any(SimulateRequest.class), anyLong(), any()))
                .willReturn(new SimulateResponse().result(List.of()));

        simulate(request).andExpect(status().isOk());

        verify(contractSimulateService).simulate(eq(request), eq(throttledGas), any());
    }

    @Test
    void simulateMultipleEntriesDisabledIsBadRequestWithoutConsumingThrottle() throws Exception {
        final var errorString = "Multiple block_state_calls entries are not supported.";
        enableSimulate(true);
        final var request = simulateRequest(1);
        request.setBlockStateCalls(List.of(
                request.getBlockStateCalls().getFirst(),
                simulateRequest(1).getBlockStateCalls().getFirst()));

        simulate(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(convert(new GenericErrorResponse(BAD_REQUEST.getReasonPhrase(), errorString))));

        verify(throttleManager, never()).throttle(any(SimulateRequest.class));
        verify(contractSimulateService, never()).simulate(any(SimulateRequest.class), anyLong(), any());
    }

    @Test
    void simulateMultipleEntriesEnabled() throws Exception {
        enableSimulate(true);
        evmProperties.setSimulateMultipleBlocks(true);
        final var request = simulateRequest(1);
        request.setBlockStateCalls(List.of(
                request.getBlockStateCalls().getFirst(),
                simulateRequest(1).getBlockStateCalls().getFirst()));
        given(contractSimulateService.simulate(any(SimulateRequest.class), anyLong(), any()))
                .willReturn(new SimulateResponse().result(List.of()));

        try {
            simulate(request).andExpect(status().isOk());
        } finally {
            evmProperties.setSimulateMultipleBlocks(false);
        }

        verify(throttleManager).throttle(request);
    }

    @Test
    void simulateDisabledIsNotImplementedWithoutConsumingThrottle() throws Exception {
        enableSimulate(false);
        final var request = simulateRequest(1);

        simulate(request).andExpect(status().isNotImplemented());

        verify(throttleManager, never()).throttle(any(SimulateRequest.class));
    }

    @Test
    void simulateWithStateOverridesDisabledIsBadRequestWithoutConsumingThrottle() throws Exception {
        enableSimulate(true);
        web3Properties.setEnableStateOverrides(false);
        final var request = simulateRequest(1);
        final var override = new StateOverride();
        override.setAddress("0x00000000000000000000000000000000000004e4");
        override.setBalance(1L);
        request.getBlockStateCalls().getFirst().setStateOverrides(List.of(override));

        simulate(request).andExpect(status().isBadRequest());

        verify(throttleManager, never()).throttle(any(SimulateRequest.class));
    }

    @Test
    void simulateExceedingMaxGasIsBadRequestWithoutConsumingThrottle() throws Exception {
        enableSimulate(true);
        final var request = simulateRequest(1);
        request.getBlockStateCalls().getFirst().getCalls().getFirst().setGas(15_000_001L);

        simulate(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(containsString(numberErrorString("gas", "less", 15_000_000L))));

        verify(throttleManager, never()).throttle(any(SimulateRequest.class));
    }

    @Test
    void simulateWithOneInvalidCallFailsTheWholeBatch() throws Exception {
        enableSimulate(true);
        final var request = simulateRequest(2);
        request.getBlockStateCalls().getFirst().getCalls().getLast().setFrom("0x12");

        simulate(request).andExpect(status().isBadRequest());

        verify(throttleManager, never()).throttle(any(SimulateRequest.class));
        verify(contractSimulateService, never()).simulate(any(SimulateRequest.class), anyLong(), any());
    }

    @Test
    void simulateAcceptsEntryBlockOverride() throws Exception {
        enableSimulate(true);
        given(contractSimulateService.simulate(any(SimulateRequest.class), anyLong(), any()))
                .willReturn(new SimulateResponse().result(List.of()));

        simulate("""
                {
                    "block_state_calls": [
                        {
                            "block_override": {"block_number": 1, "time": 2},
                            "calls": [{"to": "0x00000000000000000000000000000000000004e4"}]
                        }
                    ]
                }
                """).andExpect(status().isOk());

        verify(contractSimulateService)
                .simulate(
                        argThat(request -> {
                            final var blockOverride =
                                    request.getBlockStateCalls().getFirst().getBlockOverride();
                            return blockOverride.blockNumber() == 1L && blockOverride.time() == 2L;
                        }),
                        anyLong(),
                        any());
    }

    @Test
    void simulateWithBlockOverridesDisabledIsBadRequestWithoutConsumingThrottle() throws Exception {
        enableSimulate(true);
        web3Properties.setEnableBlockOverrides(false);
        final var request = simulateRequest(1);
        request.getBlockStateCalls()
                .getFirst()
                .setBlockOverride(BlockOverride.builder().blockNumber(1L).build());

        simulate(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(containsString("Block overrides are not supported.")));

        verify(throttleManager, never()).throttle(any(SimulateRequest.class));
    }

    @Test
    void simulateWithCallBlockOverrideIsBadRequest() throws Exception {
        enableSimulate(true);
        final var request = simulateRequest(1);
        request.getBlockStateCalls()
                .getFirst()
                .getCalls()
                .getFirst()
                .setBlockOverride(BlockOverride.builder().blockNumber(1L).build());

        simulate(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(containsString("block_override is only supported on the entry")));

        verify(contractSimulateService, never()).simulate(any(SimulateRequest.class), anyLong(), any());
    }

    @Test
    void simulateBelowMinGasReportsTheErrorOnce() throws Exception {
        enableSimulate(true);
        final var request = simulateRequest(1);
        request.getBlockStateCalls().getFirst().getCalls().getFirst().setGas(1_000L);

        simulate(request)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$._status.messages.length()").value(1))
                .andExpect(content().string(containsString(numberErrorString("gas", "greater", 21_000L))));
    }

    @Test
    void simulateBindsSnakeCaseGasPriceAndIntegerBalance() throws Exception {
        enableSimulate(true);
        given(contractSimulateService.simulate(any(SimulateRequest.class), anyLong(), any()))
                .willReturn(new SimulateResponse().result(List.of()));

        simulate("""
                {
                    "block_state_calls": [
                        {
                            "calls": [
                                {
                                    "from": "0x00000000000000000000000000000000000004e2",
                                    "gas_price": 16,
                                    "to": "0x00000000000000000000000000000000000004e4",
                                    "value": 1
                                }
                            ],
                            "state_overrides": [
                                {
                                    "address": "0x00000000000000000000000000000000000004e4",
                                    "balance": 1208925819
                                }
                            ]
                        }
                    ]
                }
                """).andExpect(status().isOk());

        verify(contractSimulateService)
                .simulate(
                        argThat(request -> {
                            final var entry = request.getBlockStateCalls().getFirst();
                            final var call = entry.getCalls().getFirst();
                            return call.getGas() == 15_000_000L
                                    && call.getGasPrice() == 16L
                                    && call.getValue() == 1L
                                    && entry.getStateOverrides().getFirst().getBalance() == 1_208_925_819L;
                        }),
                        anyLong(),
                        any());
    }

    @Test
    void simulateResponseMatchesTheHipShape() throws Exception {
        enableSimulate(true);
        final var log = new SimulateLog()
                .address("0xeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee")
                .blockHash("0x5e28f54a56dc9df973a058cd54b3eeef8c67a1a613cb5db1df8a0a434c931d56")
                .blockNumber(20784968L)
                .data("0x01")
                .index(1L)
                .topics(List.of())
                .transactionHash("0xe7217784e0c3f7b35d39303b1165046e9b7e8af9b9cf80d5d5f96c3163de8f51")
                .transactionIndex(0L);
        final var response = new SimulateResponse()
                .result(List.of(
                        new SimulateCallResult()
                                .error(new SimulateCallError()
                                        .code(3)
                                        .data("0x08c379a0")
                                        .message("execution reverted"))
                                .gasUsed(21_000L)
                                .logs(List.of())
                                .returnData("0x08c379a0")
                                .success(false),
                        new SimulateCallResult()
                                .gasUsed(25_352L)
                                .logs(List.of(log))
                                .returnData("0x")
                                .success(true)));
        given(contractSimulateService.simulate(any(SimulateRequest.class), anyLong(), any()))
                .willReturn(response);

        simulate(simulateRequest(1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.length()").value(2))
                .andExpect(jsonPath("$.result[0].success").value(false))
                .andExpect(jsonPath("$.result[0].gas_used").value(21_000))
                .andExpect(jsonPath("$.result[0].error.code").value(3))
                .andExpect(jsonPath("$.result[0].error.message").value("execution reverted"))
                .andExpect(jsonPath("$.result[0].error.data").value("0x08c379a0"))
                .andExpect(jsonPath("$.result[1].success").value(true))
                .andExpect(jsonPath("$.result[1].error").value(nullValue()))
                .andExpect(jsonPath("$.result[1].logs[0].block_number").value(20784968L))
                .andExpect(jsonPath("$.result[1].logs[0].index").value(1))
                .andExpect(jsonPath("$.result[1].logs[0].removed").doesNotExist())
                .andExpect(jsonPath("$.result[1].logs[0].transaction_index").value(0));
    }

    @ParameterizedTest
    @MethodSource("invalidSimulateBodies")
    void simulateInvalidBodyIsBadRequestWithoutConsumingThrottle(final String body) throws Exception {
        enableSimulate(true);

        simulate(body).andExpect(status().isBadRequest());

        verify(throttleManager, never()).throttle(any(SimulateRequest.class));
    }

    private static Stream<String> invalidSimulateBodies() {
        final var call = "{\"to\": \"0x00000000000000000000000000000000000004e4\"}";
        final var tooManyCalls = String.join(",", Collections.nCopies(SimulateBlockStateCall.MAX_CALLS + 1, call));
        final var tooManyEntries = String.join(
                ",", Collections.nCopies(SimulateRequest.MAX_BLOCK_STATE_CALLS + 1, "{\"calls\": [" + call + "]}"));
        final var override = "{\"address\": \"0x00000000000000000000000000000000000004e4\"}";
        final var tooManyOverrides = String.join(",", Collections.nCopies(11, override));
        return Stream.of(
                "{\"block_state_calls\": null}",
                "{\"block_state_calls\": []}",
                "{\"block_state_calls\": [{\"calls\": null}]}",
                "{\"block_state_calls\": [{\"calls\": []}]}",
                "{\"block_state_calls\": [{\"calls\": [" + tooManyCalls + "]}]}",
                "{\"block_state_calls\": [" + tooManyEntries + "]}",
                "{\"block_state_calls\": [{\"calls\": [" + call + "], \"state_overrides\": [" + tooManyOverrides
                        + "]}]}",
                "{\"block_state_calls\": [{\"calls\": [" + call
                        + "], \"state_overrides\": [{\"address\": \"0x00000000000000000000000000000000000004e4\", \"balance\": -1}]}]}",
                "{\"block_state_calls\": [{\"calls\": [{\"state_overrides\": [" + override
                        + "], \"to\": \"0x00000000000000000000000000000000000004e4\"}]}]}");
    }

    @Test
    void simulateAtMaxCallsIsAccepted() throws Exception {
        enableSimulate(true);
        final var request = simulateRequest(SimulateBlockStateCall.MAX_CALLS);
        given(contractSimulateService.simulate(eq(request), anyLong(), any()))
                .willReturn(new SimulateResponse().result(List.of()));

        simulate(request).andExpect(status().isOk());
    }
}
