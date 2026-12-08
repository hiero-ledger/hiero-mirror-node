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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.NOT_ACCEPTABLE;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.NOT_IMPLEMENTED;
import static org.springframework.http.HttpStatus.UNSUPPORTED_MEDIA_TYPE;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.annotation.Resource;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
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
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.ApiProperties;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.config.JacksonConfiguration;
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
import org.hiero.mirror.web3.throttle.ThrottleProperties;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EmptySource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.CannotCreateTransactionException;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith({MockitoExtension.class, SpringExtension.class, OutputCaptureExtension.class})
@WebMvcTest(controllers = ContractController.class)
final class ContractControllerTest {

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

    // Matches the snake_case naming used by the Jackson 3 HTTP message converter
    private ObjectMapper requestMapper;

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
        return GenericControllerAdvice.SERVER_RESPONSE_CODES.stream();
    }

    @BeforeEach
    void setUp() {
        evmProperties.setTraceMultipleTransactions(true);
        web3Properties.setEnableBlockOverrides(true);
        web3Properties.setEnableStateOverrides(true);
        throttleManager.throttle(any(ContractCallRequest.class));
        web3Properties.getApi(CALL).setEnabled(true);
        given(service.processCall(any(), any())).willReturn(new ContractExecutionResult(HEX_PREFIX, 0L));
    }

    @AfterEach
    void tearDown() {
        evmProperties.setTraceMultipleTransactions(false);
        setApiEnabled(ACTIONS, false);
        setApiEnabled(CALL, true);
    }

    private void enableActionsApi() {
        setApiEnabled(ACTIONS, true);
    }

    private void setApiEnabled(final ApiEndpointName name, final boolean enabled) {
        web3Properties.getApi().computeIfAbsent(name, _ -> new ApiProperties()).setEnabled(enabled);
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

    @SneakyThrows
    private ResultActions contractActionsCall(ActionTraceRequest request) {
        return contractActionsCall(request, null);
    }

    @SneakyThrows
    private ResultActions contractActionsCall(ActionTraceRequest request, final Boolean onlyTopCall) {
        if (onlyTopCall != null) {
            request.setOnlyTopCall(onlyTopCall);
        }
        return contractActionsCall(convert(request));
    }

    private void assertActionsCallUsesDefaults(final String body) throws Exception {
        enableActionsApi();
        given(contractDebugService.processTraceCall(any(), any())).willReturn(TRACE_RESPONSES);

        contractActionsCall(body).andExpect(status().isOk());

        verify(contractDebugService)
                .processTraceCall(
                        argThat((ActionTraceRequest call) -> BlockType.LATEST.equals(call.getBlock())
                                && !call.isOnlyTopCall()
                                && call.getStateOverrides().isEmpty()
                                && call.getTransactionIndex() == -1
                                && bundle(call).getBlockOverride().isEmpty()),
                        any());
    }

    /** Posts a raw JSON body, so the snake_case field names of the public API are checked as clients send them. */
    private ResultActions contractActionsCall(final String body) throws Exception {
        return mockMvc.perform(post(ACTIONS_CALL_URI)
                .accept(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.ACCEPT_ENCODING, "gzip")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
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

    @Test
    void actionsCallSuccess() throws Exception {
        enableActionsApi();
        clearInvocations(throttleManager);
        final var request = traceRequest();
        transaction(request).setValue(0);
        given(contractDebugService.processTraceCall(any(), any())).willReturn(TRACE_RESPONSES);

        contractActionsCall(request)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bundles[0].from").value("0x01"))
                .andExpect(content().string(convert(traceResponse(TRACE_RESPONSES))));

        verify(contractDebugService)
                .processTraceCall(argThat((ActionTraceRequest call) -> isSingleTrace(call, false)), any());
        verify(throttleManager).throttle(any(ActionTraceRequest.class));
    }

    @Test
    void actionsCallManySuccess() throws Exception {
        enableActionsApi();
        clearInvocations(throttleManager);
        final var request = traceRequest();
        transaction(request).setValue(0);
        final var second = transaction();
        second.setValue(0);
        second.setData("0x1079023b");
        request.getBundles().add(bundleOf(second));
        final var secondResponse = new ActionResponse().from("0x03").to("0x04");
        given(contractDebugService.processTraceCall(any(), any())).willReturn(List.of(TRACE_RESPONSE, secondResponse));

        contractActionsCall(request)
                .andExpect(status().isOk())
                .andExpect(content().string(convert(traceResponse(List.of(TRACE_RESPONSE, secondResponse)))));

        verify(contractDebugService)
                .processTraceCall(argThat((ActionTraceRequest call) -> transactionCount(call) == 2), any());
        verify(throttleManager).throttle(any(ActionTraceRequest.class));
    }

    @Test
    void traceMultipleTransactionsDisabledByDefault() {
        assertThat(new EvmProperties().isTraceMultipleTransactions()).isFalse();
    }

    @Test
    void actionsCallManyNotImplementedForMultipleBundlesWhenDisabled() throws Exception {
        enableActionsApi();
        evmProperties.setTraceMultipleTransactions(false);
        clearInvocations(throttleManager);
        final var request = traceRequest();
        transaction(request).setValue(0);
        final var second = transaction();
        second.setValue(0);
        request.getBundles().add(bundleOf(second));

        contractActionsCall(request).andExpect(status().isNotImplemented());

        verify(contractDebugService, never()).processTraceCall(any(), any());
        verify(throttleManager, never()).throttle(any(ActionTraceRequest.class));
    }

    @Test
    void actionsCallManyNotImplementedForMultipleTransactionsWhenDisabled() throws Exception {
        enableActionsApi();
        evmProperties.setTraceMultipleTransactions(false);
        clearInvocations(throttleManager);
        final var request = traceRequest();
        transaction(request).setValue(0);
        final var second = transaction();
        second.setValue(0);
        request.getBundles().getFirst().getTransactions().add(second);

        contractActionsCall(request).andExpect(status().isNotImplemented());

        verify(contractDebugService, never()).processTraceCall(any(), any());
        verify(throttleManager, never()).throttle(any(ActionTraceRequest.class));
    }

    @Test
    void actionsCallSingleTraceSucceedsWhenTraceCallManyDisabled() throws Exception {
        enableActionsApi();
        evmProperties.setTraceMultipleTransactions(false);
        final var request = traceRequest();
        transaction(request).setValue(0);
        given(contractDebugService.processTraceCall(any(), any())).willReturn(TRACE_RESPONSES);

        contractActionsCall(request)
                .andExpect(status().isOk())
                .andExpect(content().string(convert(traceResponse(TRACE_RESPONSES))));

        verify(contractDebugService)
                .processTraceCall(argThat((ActionTraceRequest call) -> isSingleTrace(call, false)), any());
    }

    @Test
    void actionsCallExceedingRateLimit() throws Exception {
        enableActionsApi();
        clearInvocations(throttleManager);
        final var request = traceRequest();
        transaction(request).setValue(0);
        doThrow(new ThrottleException("")).when(throttleManager).throttle(any(ActionTraceRequest.class));

        contractActionsCall(request).andExpect(status().isTooManyRequests());

        verify(contractDebugService, never()).processTraceCall(any(), any());
        verify(throttleManager).throttle(any(ActionTraceRequest.class));
        verify(throttleManager, never()).restore(anyLong());
    }

    @Test
    void actionsCallRejectsEmptyList() throws Exception {
        enableActionsApi();
        contractActionsCall(new ActionTraceRequest())
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(new StringContains("bundles field size must be between 1 and %d"
                                .formatted(ActionTraceRequest.MAX_TRACE_TRANSACTIONS))));
        verify(contractDebugService, never()).processTraceCall(any(), any());
    }

    @Test
    void actionsCallWithOnlyTopCall() throws Exception {
        enableActionsApi();
        clearInvocations(throttleManager);
        final var request = traceRequest();
        transaction(request).setValue(0);
        given(contractDebugService.processTraceCall(any(), any())).willReturn(TRACE_RESPONSES);

        contractActionsCall(request, true).andExpect(status().isOk());

        verify(contractDebugService)
                .processTraceCall(argThat((ActionTraceRequest call) -> isSingleTrace(call, true)), any());
    }

    @Test
    void actionsCallRestoresThrottleOnInvalidParameters() throws Exception {
        enableActionsApi();
        clearInvocations(throttleManager);
        final var request = traceRequest();
        transaction(request).setValue(0);
        // The service failed before any transaction started, so all the reserved gas is refundable.
        given(contractDebugService.processTraceCall(any(), any())).willAnswer(invocation -> {
            invocation.<LongConsumer>getArgument(1).accept(THROTTLE_GAS_LIMIT);
            throw new InvalidParametersException("invalid");
        });

        contractActionsCall(request).andExpect(status().isBadRequest());
        verify(contractDebugService).processTraceCall(any(), any());
        verify(throttleManager).throttle(any(ActionTraceRequest.class));
        verify(throttleManager).restore(THROTTLE_GAS_LIMIT);
    }

    @Test
    void actionsCallRequiresGzip() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);

        mockMvc.perform(post(ACTIONS_CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(convert(request)))
                .andExpect(status().isNotAcceptable())
                .andExpect(content().string(new StringContains(NOT_ACCEPTABLE.getReasonPhrase())))
                .andExpect(content().string(new StringContains(GzipEncoding.MISSING_GZIP_HEADER_MESSAGE)));
        verify(contractDebugService, never()).processTraceCall(any(), any());
    }

    @Test
    void actionsCallTimeoutReturnsServiceUnavailable() throws Exception {
        enableActionsApi();
        clearInvocations(throttleManager);
        final var request = traceRequest();
        transaction(request).setValue(0);
        given(contractDebugService.processTraceCall(any(), any()))
                .willThrow(new TraceTimeoutException(List.of(TRACE_RESPONSE)));

        contractActionsCall(request)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.bundles[0].from").value("0x01"))
                .andExpect(content().string(convert(traceResponse(TRACE_RESPONSES))));
    }

    @Test
    void actionsCallTimeoutManyReturnsPartialList() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);
        request.getBundles().add(bundleOf(transaction()));
        transaction(request).setValue(0);
        given(contractDebugService.processTraceCall(any(), any()))
                .willThrow(new TraceTimeoutException(List.of(TRACE_RESPONSE, TRACE_RESPONSE)));

        contractActionsCall(request)
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().string(convert(traceResponse(List.of(TRACE_RESPONSE, TRACE_RESPONSE)))));
    }

    @Test
    void actionsCallRejectsStateOverridesWhenDisabled() throws Exception {
        enableActionsApi();
        web3Properties.setEnableStateOverrides(false);
        final var request = traceRequest();
        transaction(request).setValue(0);
        final var override = new StateOverride();
        override.setAddress("00000000000000000000000000000000000004e4");
        request.setStateOverrides(List.of(override));

        contractActionsCall(request).andExpect(status().isBadRequest());
        verify(contractDebugService, never()).processTraceCall(any(), any());
    }

    @Test
    void actionsCallRejectsTransactionStateOverrides() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);
        transaction(request)
                .setStateOverrides(List.of(balanceOverride("00000000000000000000000000000000000004e4", 1L)));

        contractActionsCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(new StringContains(
                                "state_overrides must be set on the request, not on a transaction.")));
        verify(contractDebugService, never()).processTraceCall(any(), any());
    }

    @Test
    void actionsCallRejectsBundleStateOverrides() throws Exception {
        enableActionsApi();
        final var body = """
                {"bundles": [{"state_overrides": [{"address": "0x00000000000000000000000000000000000004e4", "balance": 1}],
                              "transactions": [{"to": "0x00000000000000000000000000000000000004e4"}]}]}
                """;

        mockMvc.perform(post(ACTIONS_CALL_URI)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.ACCEPT_ENCODING, "gzip")
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(new StringContains("state_overrides must be set on the request, not on a bundle.")));
        verify(contractDebugService, never()).processTraceCall(any(), any());
    }

    @Test
    void actionsCallAcceptsEmptyNestedStateOverrides() throws Exception {
        enableActionsApi();
        given(contractDebugService.processTraceCall(any(), any())).willReturn(TRACE_RESPONSES);
        final var body = """
                {"bundles": [{"state_overrides": [],
                              "transactions": [{"state_overrides": [], "to": "0x00000000000000000000000000000000000004e4"}]}]}
                """;

        mockMvc.perform(post(ACTIONS_CALL_URI)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.ACCEPT_ENCODING, "gzip")
                        .content(body))
                .andExpect(status().isOk());
    }

    @Test
    void actionsCallReadsSnakeCaseFields() throws Exception {
        enableActionsApi();
        given(contractDebugService.processTraceCall(any(), any())).willReturn(TRACE_RESPONSES);
        final var override =
                BlockOverride.builder().blockNumber(80L).time(1_793_619_195L).build();
        final var body = """
                {"block": "15", "only_top_call": true, "transaction_index": 3,
                 "bundles": [{"block_override": {"block_number": 80, "time": 1793619195},
                              "transactions": [{"to": "0x00000000000000000000000000000000000004e4"}]},
                             {"transactions": [{"to": "0x00000000000000000000000000000000000004e4"}]}]}
                """;

        contractActionsCall(body).andExpect(status().isOk());

        verify(contractDebugService)
                .processTraceCall(
                        argThat((ActionTraceRequest call) -> {
                            final var bundles = call.getBundles();
                            return BlockType.of("15").equals(call.getBlock())
                                    && call.isOnlyTopCall()
                                    && call.getTransactionIndex() == 3
                                    && transactionCount(call) == 2
                                    && override.equals(bundles.get(0).getBlockOverride())
                                    && bundles.get(1).getBlockOverride().isEmpty();
                        }),
                        any());
    }

    @Test
    void actionsCallDefaultsMissingFields() throws Exception {
        assertActionsCallUsesDefaults("""
                {"bundles": [{"transactions": [{"to": "0x00000000000000000000000000000000000004e4"}]}]}
                """);
    }

    @Test
    void actionsCallDefaultsNullFields() throws Exception {
        assertActionsCallUsesDefaults("""
                {"block": null, "only_top_call": null, "state_overrides": null, "transaction_index": null,
                 "bundles": [{"block_override": null, "state_overrides": null,
                              "transactions": [{"to": "0x00000000000000000000000000000000000004e4"}]}]}
                """);
    }

    // Only the snake_case names are bound; any other field is accepted but ignored as an unknown property
    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"blockOverride\":{\"time\":1}",
                "\"block_override\":{\"blockNumber\":1}",
                "\"stateOverrides\":[]",
                "\"unknown\":1",
            })
    void actionsCallIgnoresUnknownBundleField(final String field) throws Exception {
        assertActionsCallUsesDefaults("""
                {"bundles": [{%s, "transactions": [{"to": "0x00000000000000000000000000000000000004e4"}]}]}
                """.formatted(field));
    }

    @Test
    void actionsCallIgnoresUnknownNestedOverrideFields() throws Exception {
        enableActionsApi();
        given(contractDebugService.processTraceCall(any(), any())).willReturn(TRACE_RESPONSES);
        final var body = """
                {"state_overrides": [{"address": "0x00000000000000000000000000000000000004e2", "nonce": 42,
                                      "stateDiff": [], "unknown": 1}],
                 "bundles": [{"block_override": {"time": 1, "unknown": 1},
                              "transactions": [{"to": "0x00000000000000000000000000000000000004e4"}]}]}
                """;

        contractActionsCall(body).andExpect(status().isOk());

        verify(contractDebugService)
                .processTraceCall(
                        argThat((ActionTraceRequest call) -> {
                            final var stateOverrides = call.getStateOverrides();
                            final var blockOverride = bundle(call).getBlockOverride();
                            return stateOverrides.size() == 1
                                    && "0x00000000000000000000000000000000000004e2"
                                            .equals(stateOverrides.getFirst().getAddress())
                                    && Long.valueOf(42L)
                                            .equals(stateOverrides.getFirst().getNonce())
                                    && Long.valueOf(1L).equals(blockOverride.time());
                        }),
                        any());
    }

    // Only the snake_case names are bound; any other field is accepted but ignored as an unknown property
    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"onlyTopCall\":true",
                "\"stateOverrides\":[]",
                "\"timeout\":\"1ms\"",
                "\"transactionIndex\":1",
                "\"unknown\":1",
            })
    void actionsCallIgnoresUnknownRequestField(final String field) throws Exception {
        assertActionsCallUsesDefaults("""
                {%s, "bundles": [{"transactions": [{"to": "0x00000000000000000000000000000000000004e4"}]}]}
                """.formatted(field));
    }

    @Test
    void actionsCallForwardsSingleStateOverride() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);
        final var override = new StateOverride();
        override.setAddress("00000000000000000000000000000000000004e4");
        override.setBalance(1L);
        request.setStateOverrides(List.of(override));
        given(contractDebugService.processTraceCall(any(), any())).willReturn(TRACE_RESPONSES);

        contractActionsCall(request).andExpect(status().isOk());
        verify(contractDebugService)
                .processTraceCall(
                        argThat((ActionTraceRequest call) ->
                                isSingleTrace(call, false) && List.of(override).equals(call.getStateOverrides())),
                        any());
    }

    @Test
    void actionsCallForwardsMultipleStateOverrides() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);
        final var first = balanceOverride("00000000000000000000000000000000000004e4", 100L);
        final var second = balanceOverride("00000000000000000000000000000000000004e5", 200L);
        request.setStateOverrides(List.of(first, second));
        given(contractDebugService.processTraceCall(any(), any())).willReturn(TRACE_RESPONSES);

        contractActionsCall(request).andExpect(status().isOk());
        verify(contractDebugService)
                .processTraceCall(
                        argThat((ActionTraceRequest call) -> isSingleTrace(call, false)
                                && List.of(first, second).equals(call.getStateOverrides())),
                        any());
    }

    @Test
    void actionsCallManyForwardsMultipleStateOverrides() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);
        final var secondTransaction = transaction();
        secondTransaction.setValue(0);
        request.getBundles().add(bundleOf(secondTransaction));
        final var first = balanceOverride("00000000000000000000000000000000000004e4", 100L);
        final var second = balanceOverride("00000000000000000000000000000000000004e5", 200L);
        request.setStateOverrides(List.of(first, second));
        given(contractDebugService.processTraceCall(any(), any())).willReturn(TRACE_RESPONSES);

        contractActionsCall(request).andExpect(status().isOk());
        verify(contractDebugService)
                .processTraceCall(
                        argThat((ActionTraceRequest call) -> transactionCount(call) == 2
                                && List.of(first, second).equals(call.getStateOverrides())),
                        any());
    }

    @Test
    void actionsCallNotImplementedWhenDisabled() throws Exception {
        final var request = traceRequest();

        contractActionsCall(request).andExpect(status().isNotImplemented());
        verify(contractDebugService, never()).processTraceCall(any(), any());
    }

    @Test
    void actionsCallForwardsOnlyTopCallForTraceCallMany() throws Exception {
        enableActionsApi();
        given(contractDebugService.processTraceCall(any(), any())).willReturn(TRACE_RESPONSES);
        final var manyBundles = traceRequest();
        transaction(manyBundles).setValue(0);
        manyBundles.getBundles().add(bundleOf(transaction()));
        manyBundles.setOnlyTopCall(true);

        contractActionsCall(manyBundles).andExpect(status().isOk());

        final var manyTransactions = traceRequest();
        transaction(manyTransactions).setValue(0);
        manyTransactions.getBundles().getFirst().getTransactions().add(transaction());
        manyTransactions.setOnlyTopCall(true);

        contractActionsCall(manyTransactions).andExpect(status().isOk());

        // Both requests carry two transactions.
        verify(contractDebugService, times(2))
                .processTraceCall(
                        argThat((ActionTraceRequest call) -> call.isOnlyTopCall() && transactionCount(call) == 2),
                        any());
    }

    @Test
    void actionsCallPassesTransactionIndexForTraceCallMany() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);
        final var second = transaction();
        second.setValue(0);
        request.getBundles().add(bundleOf(second));
        request.setBlock(BlockType.of("15"));
        request.setTransactionIndex(5);
        given(contractDebugService.processTraceCall(any(), any())).willReturn(TRACE_RESPONSES);

        contractActionsCall(request).andExpect(status().isOk());

        verify(contractDebugService)
                .processTraceCall(
                        argThat((ActionTraceRequest call) ->
                                transactionCount(call) == 2 && call.getTransactionIndex() == 5),
                        any());
        verify(throttleManager).throttle(any(ActionTraceRequest.class));
    }

    @Test
    void actionsCallPassesMinusOneTransactionIndex() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);
        request.setTransactionIndex(-1);
        given(contractDebugService.processTraceCall(any(), any())).willReturn(TRACE_RESPONSES);

        contractActionsCall(request).andExpect(status().isOk());

        verify(contractDebugService)
                .processTraceCall(argThat((ActionTraceRequest call) -> call.getTransactionIndex() == -1), any());
        verify(throttleManager).throttle(any(ActionTraceRequest.class));
    }

    @ParameterizedTest
    @CsvSource({"latest,0", "latest,1", "pending,5", "safe,5", "finalized,5"})
    void actionsCallRejectsTransactionIndexAtLatest(final String block, final int transactionIndex) throws Exception {
        enableActionsApi();
        clearInvocations(throttleManager);
        final var body = """
                {"block": "%s", "transaction_index": %d,
                 "bundles": [{"transactions": [{"to": "0x00000000000000000000000000000000000004e4"}]}]}
                """.formatted(block, transactionIndex);

        contractActionsCall(body)
                .andExpect(status().isBadRequest())
                .andExpect(
                        content().string(new StringContains("transaction_index requires a block other than latest.")));
        verify(contractDebugService, never()).processTraceCall(any(), any());
        verify(throttleManager, never()).throttle(any(ActionTraceRequest.class));
    }

    @Test
    void actionsCallRejectsTransactionIndexWithoutBlock() throws Exception {
        enableActionsApi();
        final var body = """
                {"transaction_index": 1,
                 "bundles": [{"transactions": [{"to": "0x00000000000000000000000000000000000004e4"}]}]}
                """;

        contractActionsCall(body)
                .andExpect(status().isBadRequest())
                .andExpect(
                        content().string(new StringContains("transaction_index requires a block other than latest.")));
        verify(contractDebugService, never()).processTraceCall(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"earliest", "15", "0xf"})
    void actionsCallRejectsTransactionBlock(final String block) throws Exception {
        enableActionsApi();
        clearInvocations(throttleManager);
        final var body = """
                {"block": "15",
                 "bundles": [{"transactions": [{"to": "0x00000000000000000000000000000000000004e4", "block": "%s"}]}]}
                """.formatted(block);

        contractActionsCall(body)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(new StringContains("block must be set on the request, not on a transaction.")));
        verify(contractDebugService, never()).processTraceCall(any(), any());
        verify(throttleManager, never()).throttle(any(ActionTraceRequest.class));
    }

    @Test
    void actionsCallRejectsBlockOnALaterTransaction() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);
        final var second = transaction();
        second.setValue(0);
        second.setBlock(BlockType.EARLIEST);
        request.getBundles().add(bundleOf(second));

        contractActionsCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(new StringContains("block must be set on the request, not on a transaction.")));
        verify(contractDebugService, never()).processTraceCall(any(), any());
    }

    @Test
    void actionsCallRejectsEstimate() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);
        transaction(request).setEstimate(true);

        contractActionsCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(new StringContains("Estimate is not supported for tracing.")));
        verify(contractDebugService, never()).processTraceCall(any(), any());
    }

    @Test
    void actionsCallRejectsTransactionBlockOverride() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);
        transaction(request)
                .setBlockOverride(BlockOverride.builder().gasLimit(1L).build());

        contractActionsCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(new StringContains("block_override must be set on the bundle, not on a transaction.")));
        verify(contractDebugService, never()).processTraceCall(any(), any());
    }

    @Test
    void actionsCallPassesBundleBlockOverride() throws Exception {
        enableActionsApi();
        final var override =
                BlockOverride.builder().blockNumber(256L).time(1710874816L).build();
        final var request = traceRequest();
        transaction(request).setValue(0);
        final var sameBundle = transaction();
        sameBundle.setValue(0);
        bundle(request).getTransactions().add(sameBundle);
        bundle(request).setBlockOverride(override);
        final var nextBundle = transaction();
        nextBundle.setValue(0);
        request.getBundles().add(bundleOf(nextBundle));
        given(contractDebugService.processTraceCall(any(), any())).willReturn(TRACE_RESPONSES);

        contractActionsCall(request).andExpect(status().isOk());

        verify(contractDebugService)
                .processTraceCall(
                        argThat((ActionTraceRequest call) -> {
                            final var bundles = call.getBundles();
                            return transactionCount(call) == 3
                                    && override.equals(bundles.get(0).getBlockOverride())
                                    && bundles.get(1).getBlockOverride().isEmpty();
                        }),
                        any());
    }

    @Test
    void actionsCallRejectsBundleBlockOverrideWhenDisabled() throws Exception {
        enableActionsApi();
        web3Properties.setEnableBlockOverrides(false);
        final var request = traceRequest();
        transaction(request).setValue(0);
        bundle(request)
                .setBlockOverride(BlockOverride.builder().blockNumber(256L).build());

        contractActionsCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(new StringContains("Block overrides are not supported.")));
        verify(contractDebugService, never()).processTraceCall(any(), any());
    }

    @Test
    void actionsCallPassesRequestBlock() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);
        request.setBlock(BlockType.of("32"));
        final var second = transaction();
        second.setValue(0);
        request.getBundles().add(bundleOf(second));
        given(contractDebugService.processTraceCall(any(), any())).willReturn(TRACE_RESPONSES);

        contractActionsCall(request).andExpect(status().isOk());
        verify(contractDebugService)
                .processTraceCall(
                        argThat((ActionTraceRequest call) -> BlockType.of("32").equals(call.getBlock())
                                && transactionCount(call) == 2
                                && call.getTransactionIndex() == -1),
                        any());
    }

    @Test
    void actionsCallEvmRevertReturnsOkWithRevertPayload() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);
        final var reverted =
                new ActionResponse().from("0x01").to("0x02").error("REVERT").revertReason("0x08c379a0");
        given(contractDebugService.processTraceCall(any(), any())).willReturn(List.of(reverted));

        contractActionsCall(request)
                .andExpect(status().isOk())
                .andExpect(content().string(convert(traceResponse(List.of(reverted)))));
    }

    @Test
    void actionsCallTransactionFailureReturnsBadRequest() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);
        given(contractDebugService.processTraceCall(any(), any()))
                .willThrow(new MirrorEvmTransactionException(
                        ResponseCodeEnum.PAYER_ACCOUNT_NOT_FOUND, "sender not found", "0x"));

        contractActionsCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(convert(new GenericErrorResponse(
                                ResponseCodeEnum.PAYER_ACCOUNT_NOT_FOUND.name(), "sender not found", "0x"))));
    }

    @Test
    void actionsCallRestoresRefundableGasWhenTraceStopsEarly() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);
        transaction(request).setGas(30_000L);
        final var second = transaction();
        second.setValue(0);
        second.setGas(40_000L);
        final var third = transaction();
        third.setValue(0);
        third.setGas(50_000L);
        request.getBundles().add(bundleOf(second));
        request.getBundles().add(bundleOf(third));
        // The first two transactions run, then the second one fails. The service restores their unused gas plus the
        // whole gas limit of the third one.
        final long refundableGas = 10_000L + 20_000L + 50_000L;
        given(contractDebugService.processTraceCall(any(), any())).willAnswer(invocation -> {
            invocation.<LongConsumer>getArgument(1).accept(refundableGas);
            throw new MirrorEvmTransactionException(ResponseCodeEnum.PAYER_ACCOUNT_NOT_FOUND, "sender not found", "0x");
        });

        contractActionsCall(request).andExpect(status().isBadRequest());
        verify(throttleManager).restore(refundableGas);
        verify(throttleManager).restore(anyLong());
    }

    @Test
    void actionsCallSerializesDeeplyNestedCalls() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        transaction(request).setValue(0);
        // The tracer retains at most ActionContext.MAX_DEPTH frames, so that is the deepest response to serialize.
        var nested = new ActionResponse().from("0x1");
        for (int i = 1; i < ActionContext.MAX_DEPTH; i++) {
            nested = new ActionResponse().from("0x1").calls(List.of(nested));
        }
        given(contractDebugService.processTraceCall(any(), any())).willReturn(List.of(nested));

        contractActionsCall(request).andExpect(status().isOk());
    }

    @Test
    void callAcceptsGasPriceSnakeCaseAlias() throws Exception {
        given(service.processCall(any(), any())).willReturn(new ContractExecutionResult("0x0", 0L));
        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"to":"0x00000000000000000000000000000000000004e4","gas_price":100}
                                """))
                .andExpect(status().isOk());
        verify(service).processCall(argThat(params -> params.getGasPrice() == 100L), any());
    }

    @Test
    void actionsCallRejectsTooManyBundles() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        final var bundles = new ArrayList<ActionTraceBundle>();
        for (int i = 0; i < ActionTraceRequest.MAX_TRACE_TRANSACTIONS + 1; i++) {
            bundles.add(bundleOf(transaction()));
        }
        request.setBundles(bundles);

        contractActionsCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(new StringContains("bundles field size must be between 1 and %d"
                                .formatted(ActionTraceRequest.MAX_TRACE_TRANSACTIONS))));
        verify(contractDebugService, never()).processTraceCall(any(), any());
    }

    @Test
    void actionsCallRejectsTooManyTransactions() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        final var transactions = new ArrayList<ContractCallRequest>();
        for (int i = 0; i < ActionTraceRequest.MAX_TRACE_TRANSACTIONS + 1; i++) {
            transactions.add(transaction());
        }
        bundle(request).setTransactions(transactions);

        contractActionsCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(new StringContains("bundles[0].transactions field size must be between 1 and %d"
                                .formatted(ActionTraceRequest.MAX_TRACE_TRANSACTIONS))));
        verify(contractDebugService, never()).processTraceCall(any(), any());
    }

    @Test
    void actionsCallRejectsTransactionIndexBelowMinusOne() throws Exception {
        enableActionsApi();
        clearInvocations(throttleManager);
        final var request = traceRequest();
        transaction(request).setValue(0);
        request.setTransactionIndex(-2);

        contractActionsCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(new StringContains("transactionIndex")));
        verify(contractDebugService, never()).processTraceCall(any(), any());
        verify(throttleManager, never()).throttle(any(ActionTraceRequest.class));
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
        enableActionsApi();
        mockMvc.perform(post(ACTIONS_CALL_URI)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.ACCEPT_ENCODING, "gzip")
                        .content(body))
                .andExpect(status().isBadRequest());
        verify(contractDebugService, never()).processTraceCall(any(), any());
    }

    @Test
    void actionsCallRejectsTooManyTransactionsAcrossBundles() throws Exception {
        enableActionsApi();
        final var request = traceRequest();
        final var bundles = new ArrayList<ActionTraceBundle>();
        for (int i = 0; i < 8; i++) {
            final var transactions = new ArrayList<ContractCallRequest>();
            for (int j = 0; j < 3; j++) {
                transactions.add(transaction());
            }
            final var bundle = new ActionTraceBundle();
            bundle.setTransactions(transactions);
            bundles.add(bundle);
        }
        request.setBundles(bundles);

        contractActionsCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(new StringContains("transactions field size must be between 1 and %d"
                                .formatted(ActionTraceRequest.MAX_TRACE_TRANSACTIONS))));
        verify(contractDebugService, never()).processTraceCall(any(), any());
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
        final var errorString = "from field must not be empty";
        final var request = request();
        request.setFrom(null);

        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content()
                        .string(convert(new GenericErrorResponse(BAD_REQUEST.getReasonPhrase(), errorString))));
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
                        "Could not open JPA EntityManager for transaction",
                        new QueryTimeoutException("Query timeout")));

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
                        "Could not open JPA EntityManager for transaction",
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
                        "Could not open JPA EntityManager for transaction", new IllegalStateException("Pool closed")));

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
                .andExpect(content().string(new StringContains("stateOverrides field size must be between 0 and 10")));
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
                                "stateOverrides[0]." + field + " field must be greater than or equal to 0")));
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

        contractCall(request)
                .andExpect(status().isBadRequest())
                .andExpect(content().string(new StringContains("Block overrides are not supported.")));
        verify(service, never()).processCall(any(), any());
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

    private static StateOverride balanceOverride(final String address, final long balance) {
        final var override = new StateOverride();
        override.setAddress(address);
        override.setBalance(balance);
        return override;
    }

    private static boolean isSingleTrace(final ActionTraceRequest call, final boolean onlyTopCall) {
        return call.getBlock() == BlockType.LATEST
                && call.isOnlyTopCall() == onlyTopCall
                && transactionCount(call) == 1;
    }

    /** The response body of a trace: the action trees of its transactions under {@code bundles}. */
    private static ActionTraceResponse traceResponse(final List<ActionResponse> actions) {
        return new ActionTraceResponse().bundles(actions);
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

    private ActionTraceRequest traceRequest() {
        final var request = new ActionTraceRequest();
        request.setBlock(BlockType.LATEST);
        request.setBundles(new ArrayList<>(List.of(bundleOf(transaction()))));
        return request;
    }

    private ContractCallRequest transaction() {
        return request();
    }

    private static ContractCallRequest transaction(final ActionTraceRequest request) {
        return request.getBundles().getFirst().getTransactions().getFirst();
    }

    private static ActionTraceBundle bundle(final ActionTraceRequest request) {
        return request.getBundles().getFirst();
    }

    private static int transactionCount(final ActionTraceRequest request) {
        int count = 0;
        for (final var bundle : request.getBundles()) {
            count += bundle.getTransactions().size();
        }
        return count;
    }

    private static ActionTraceBundle bundleOf(final ContractCallRequest transaction) {
        final var bundle = new ActionTraceBundle();
        bundle.setTransactions(new ArrayList<>(List.of(transaction)));
        return bundle;
    }

    private String numberErrorString(String field, String direction, long num) {
        return String.format("%s field must be %s than or equal to %d", field, direction, num);
    }

    @AfterEach
    void resetWeb3Properties() {
        enableSimulate(false);
        web3Properties.setEnableStateOverrides(false);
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
    void simulateMultipleEntriesDisabledIsNotImplementedWithoutConsumingThrottle() throws Exception {
        enableSimulate(true);
        final var request = simulateRequest(1);
        request.setBlockStateCalls(List.of(
                request.getBlockStateCalls().getFirst(),
                simulateRequest(1).getBlockStateCalls().getFirst()));

        simulate(request).andExpect(status().isNotImplemented());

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

    @TestConfiguration
    @Import(JacksonConfiguration.class)
    public static class TestConfig {

        @Bean
        EvmProperties evmProperties() {
            return new EvmProperties();
        }

        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        Web3Properties web3Properties() {
            return new Web3Properties();
        }

        @Bean
        ThrottleProperties throttleProperties() {
            return new ThrottleProperties();
        }
    }
}
