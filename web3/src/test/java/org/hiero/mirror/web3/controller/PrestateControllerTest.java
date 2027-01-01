// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.controller;

import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasEntry;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.nullValue;
import static org.hiero.mirror.common.domain.transaction.TransactionType.CONTRACTCALL;
import static org.hiero.mirror.common.domain.transaction.TransactionType.CRYPTOTRANSFER;
import static org.hiero.mirror.common.util.CommonUtils.instant;
import static org.hiero.mirror.common.util.DomainUtils.HEX_PREFIX;
import static org.hiero.mirror.common.util.DomainUtils.NANOS_PER_SECOND;
import static org.hiero.mirror.common.util.DomainUtils.bytesToHex;
import static org.hiero.mirror.web3.controller.GzipEncoding.MISSING_GZIP_HEADER_MESSAGE;
import static org.hiero.mirror.web3.utils.Constants.MAX_TRANSACTION_CONSENSUS_TIMESTAMP_RANGE_NS;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.http.HttpStatus.NOT_ACCEPTABLE;
import static org.springframework.http.HttpStatus.TOO_MANY_REQUESTS;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.common.collect.Range;
import jakarta.annotation.Resource;
import java.time.Instant;
import java.util.List;
import org.apache.tuweni.bytes.Bytes;
import org.hamcrest.core.StringContains;
import org.hiero.mirror.common.CommonProperties;
import org.hiero.mirror.common.domain.balance.AccountBalance;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.common.domain.entity.EntityType;
import org.hiero.mirror.common.domain.transaction.RecordItem;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.ApiProperties;
import org.hiero.mirror.web3.ApiProperties.ResponseProperties;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.TransactionHashParameter;
import org.hiero.mirror.web3.common.TransactionIdOrHashParameter;
import org.hiero.mirror.web3.common.TransactionIdParameter;
import org.hiero.mirror.web3.exception.ThrottleException;
import org.hiero.mirror.web3.service.prestate.PrestateService;
import org.hiero.mirror.web3.utils.TransactionProviderEnum;
import org.hiero.mirror.web3.viewmodel.GenericErrorResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.HandlerInterceptor;
import tools.jackson.databind.json.JsonMapper;

@AutoConfigureMockMvc
final class PrestateControllerTest extends Web3IntegrationTest {

    private static final String PRESTATE_URI = "/api/v1/contracts/results/{transactionIdOrHash}/prestate";

    @Resource
    private MockMvc mockMvc;

    @Resource
    private JsonMapper jsonMapper;

    @Resource
    private Web3Properties web3Properties;

    @MockitoBean
    private HandlerInterceptor requestThrottleInterceptor;

    @MockitoSpyBean
    private PrestateService prestateService;

    @BeforeEach
    void setUp() throws Exception {
        when(requestThrottleInterceptor.preHandle(any(), any(), any())).thenReturn(true);

        final var response = new ResponseProperties();
        response.getHeaders()
                .putAll(web3Properties
                        .getApi(ApiEndpointName.DEFAULT)
                        .getResponse()
                        .getHeaders());
        response.getHeaders().put("Access-Control-Allow-Origin", "*");
        response.getHeaders().put("Cache-Control", "public, max-age=600");
        final var api = new ApiProperties();
        api.setEnabled(true);
        api.setResponse(response);
        web3Properties.getApi().put(ApiEndpointName.PRESTATE, api);
        web3Properties.getApi(ApiEndpointName.PRESTATE).setEnabled(true);
    }

    @AfterEach
    void tearDown() {
        web3Properties.getApi(ApiEndpointName.PRESTATE).setEnabled(true);
    }

    TransactionIdOrHashParameter persistTransaction(final TransactionProviderEnum provider) {
        provider.init(domainBuilder);

        final var transaction = provider.getTransaction().persist();
        provider.getContractTransactionHash().persist();
        provider.getContractResult().persist();

        if (provider.hasEthTransaction()) {
            return new TransactionHashParameter(Bytes.of(provider.getHash()));
        }
        return new TransactionIdParameter(transaction.getPayerAccountId(), instant(transaction.getValidStartNs()));
    }

    // --- Positive tests ---

    @ParameterizedTest
    @EnumSource(TransactionProviderEnum.class)
    void successfulCallReturnsOk(final TransactionProviderEnum providerEnum) throws Exception {
        final var transactionIdOrHash = persistTransaction(providerEnum);

        mockMvc.perform(prestateRequest(transactionIdOrHash))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "*"))
                .andExpect(header().string("Cache-Control", "public, max-age=600"))
                .andExpect(header().string(
                                CommonProperties.CLUSTER_ID_HEADER,
                                CommonProperties.getInstance().getClusterId()));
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
    void callWithDifferentCombinationsOfFlags(final boolean diff, final boolean code, final boolean storage)
            throws Exception {
        final var transactionIdOrHash = persistTransaction(TransactionProviderEnum.CONTRACT_CALL);

        mockMvc.perform(prestateRequest(transactionIdOrHash)
                        .queryParam("diff", String.valueOf(diff))
                        .queryParam("code", String.valueOf(code))
                        .queryParam("storage", String.valueOf(storage)))
                .andExpect(status().isOk());
    }

    @ParameterizedTest
    @EnumSource(TransactionProviderEnum.class)
    void callWithDefaultQueryParams(final TransactionProviderEnum providerEnum) throws Exception {
        final var transactionIdOrHash = persistTransaction(providerEnum);

        mockMvc.perform(prestateRequest(transactionIdOrHash)).andExpect(status().isOk());
    }

    @ParameterizedTest
    @EnumSource(TransactionProviderEnum.class)
    void callSuccessCors(final TransactionProviderEnum providerEnum) throws Exception {
        final var transactionIdOrHash = persistTransaction(providerEnum);

        final String param = switch (transactionIdOrHash) {
            case TransactionHashParameter hashParameter -> hashParameter.hash().toHexString();
            case TransactionIdParameter transactionIdParameter ->
                transactionIdString(transactionIdParameter.payerAccountId(), transactionIdParameter.validStart());
        };

        mockMvc.perform(options(PRESTATE_URI, param)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Origin", "https://example.com")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "*"))
                .andExpect(header().string("Access-Control-Allow-Methods", "GET,HEAD,POST"))
                .andExpect(header().string("Access-Control-Expose-Headers", CommonProperties.CLUSTER_ID_HEADER));
    }

    // --- Negative / Error tests ---

    @ParameterizedTest
    @ValueSource(
            strings = {
                " ",
                "0x",
                "0xghijklmno",
                "0x00000000000000000000000000000000000004e",
                "0x00000000000000000000000000000000000004e2a",
                "00000000001239847e",
                "0.0.1234-1234567890",
                "0.0.1234-0-1234567890",
                "0.0.1234-1-123456789-",
            })
    void callInvalidTransactionIdOrHash(final String transactionIdOrHash) throws Exception {
        final var expectedMessage = StringUtils.hasText(transactionIdOrHash)
                ? "Unsupported transaction ID or hash format"
                : "Missing transaction ID or hash";

        mockMvc.perform(prestateRequest(transactionIdOrHash))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(new StringContains(expectedMessage)));
    }

    @Test
    void callWhenTracerDisabled() throws Exception {
        web3Properties.getApi(ApiEndpointName.PRESTATE).setEnabled(false);
        final var transactionIdOrHash = persistTransaction(TransactionProviderEnum.CONTRACT_CALL);

        mockMvc.perform(prestateRequest(transactionIdOrHash)).andExpect(status().isNotImplemented());
    }

    @Test
    void callWhenApiDisabled() throws Exception {
        web3Properties.getApi(ApiEndpointName.PRESTATE).setEnabled(false);
        final var transactionIdOrHash = persistTransaction(TransactionProviderEnum.CONTRACT_CALL);

        mockMvc.perform(prestateRequest(transactionIdOrHash)).andExpect(status().isNotImplemented());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "deflate",
                "identity",
                "br",
                "",
                ";",
                "*;q=0",
                "gzip;q=0, *",
                "x-gzip",
                "gzip;q=0",
                "gzip;q=0.0",
                "gzip; Q=0.000",
                "gzip;q=abc",
                "br, gzip;q=0"
            })
    void rejectsWhenAcceptEncodingIsNotGzip(final String acceptEncoding) throws Exception {
        final var transactionIdOrHash = persistTransaction(TransactionProviderEnum.CONTRACT_CALL);
        final String param = switch (transactionIdOrHash) {
            case TransactionHashParameter hashParameter -> hashParameter.hash().toHexString();
            case TransactionIdParameter transactionIdParameter ->
                transactionIdString(transactionIdParameter.payerAccountId(), transactionIdParameter.validStart());
        };

        mockMvc.perform(get(PRESTATE_URI, param)
                        .header(HttpHeaders.ACCEPT_ENCODING, acceptEncoding)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isNotAcceptable())
                .andExpect(responseBody(
                        new GenericErrorResponse(NOT_ACCEPTABLE.getReasonPhrase(), MISSING_GZIP_HEADER_MESSAGE)));
    }

    @Test
    void rejectsWhenAcceptEncodingIsMissing() throws Exception {
        final var transactionIdOrHash = persistTransaction(TransactionProviderEnum.CONTRACT_CALL);
        final String param = switch (transactionIdOrHash) {
            case TransactionHashParameter hashParameter -> hashParameter.hash().toHexString();
            case TransactionIdParameter transactionIdParameter ->
                transactionIdString(transactionIdParameter.payerAccountId(), transactionIdParameter.validStart());
        };

        mockMvc.perform(get(PRESTATE_URI, param).contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isNotAcceptable())
                .andExpect(responseBody(
                        new GenericErrorResponse(NOT_ACCEPTABLE.getReasonPhrase(), MISSING_GZIP_HEADER_MESSAGE)));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "gzip",
                "GZIP",
                "gzip, deflate, br",
                "br;q=1.0, gzip;q=0.8",
                "gzip; q=0.001",
                "gzip;q=1",
                "*",
                "br, *;q=0.5",
                "*;q=0, gzip"
            })
    void acceptsWhenAcceptEncodingIncludesGzip(final String acceptEncoding) throws Exception {
        final var transactionIdOrHash = persistTransaction(TransactionProviderEnum.CONTRACT_CALL);
        final String param = switch (transactionIdOrHash) {
            case TransactionHashParameter hashParameter -> hashParameter.hash().toHexString();
            case TransactionIdParameter transactionIdParameter ->
                transactionIdString(transactionIdParameter.payerAccountId(), transactionIdParameter.validStart());
        };

        mockMvc.perform(get(PRESTATE_URI, param)
                        .header(HttpHeaders.ACCEPT_ENCODING, acceptEncoding)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk());
    }

    @ParameterizedTest
    @EnumSource(TransactionProviderEnum.class)
    void exceedingRateLimit(final TransactionProviderEnum providerEnum) throws Exception {
        final var transactionIdOrHash = persistTransaction(providerEnum);

        for (var i = 0; i < 3; i++) {
            mockMvc.perform(prestateRequest(transactionIdOrHash)).andExpect(status().isOk());
        }

        doThrow(new ThrottleException("Requests per second rate limit exceeded."))
                .when(requestThrottleInterceptor)
                .preHandle(any(), any(), any());

        mockMvc.perform(prestateRequest(transactionIdOrHash))
                .andExpect(status().isTooManyRequests())
                .andExpect(responseBody(new GenericErrorResponse(
                        TOO_MANY_REQUESTS.getReasonPhrase(), "Requests per second rate limit exceeded.")));
    }

    // --- Corner case tests ---

    @Test
    void callWithOnlyDiffParamSet() throws Exception {
        final var transactionIdOrHash = persistTransaction(TransactionProviderEnum.CONTRACT_CALL);

        mockMvc.perform(prestateRequest(transactionIdOrHash).queryParam("diff", "true"))
                .andExpect(status().isOk());
    }

    @Test
    void callWithOnlyCodeParamSet() throws Exception {
        final var transactionIdOrHash = persistTransaction(TransactionProviderEnum.CONTRACT_CALL);

        mockMvc.perform(prestateRequest(transactionIdOrHash).queryParam("code", "true"))
                .andExpect(status().isOk());
    }

    @Test
    void callWithOnlyStorageParamSet() throws Exception {
        final var transactionIdOrHash = persistTransaction(TransactionProviderEnum.CONTRACT_CALL);

        mockMvc.perform(prestateRequest(transactionIdOrHash).queryParam("storage", "true"))
                .andExpect(status().isOk());
    }

    @ParameterizedTest
    @EnumSource(TransactionProviderEnum.class)
    void callWithAllFlagsEnabled(final TransactionProviderEnum providerEnum) throws Exception {
        final var transactionIdOrHash = persistTransaction(providerEnum);

        mockMvc.perform(prestateRequest(transactionIdOrHash)
                        .queryParam("diff", "true")
                        .queryParam("code", "true")
                        .queryParam("storage", "true"))
                .andExpect(status().isOk());
    }

    @ParameterizedTest
    @EnumSource(TransactionProviderEnum.class)
    void callWithServiceThrowingRuntimeException(final TransactionProviderEnum providerEnum) throws Exception {
        final var transactionIdOrHash = persistTransaction(providerEnum);

        doThrow(new RuntimeException("Unexpected error")).when(prestateService).processPrestateCall(any());

        mockMvc.perform(prestateRequest(transactionIdOrHash)).andExpect(status().isInternalServerError());
    }

    @Test
    void prestateFindsScheduledContractCallAfterNormalWindow() throws Exception {
        final var payerAccountId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var validStartNs = domainBuilder.timestamp();
        final var createdTimestamp = validStartNs - 10L;
        final var consensusTimestamp = validStartNs + MAX_TRANSACTION_CONSENSUS_TIMESTAMP_RANGE_NS + NANOS_PER_SECOND;
        final var payerAddress = domainBuilder.evmAddress();

        persistTouchedAccount(payerAccountId, createdTimestamp, payerAddress, EntityType.ACCOUNT);
        persistTouchedAccount(contractId, createdTimestamp, domainBuilder.evmAddress(), EntityType.CONTRACT);
        persistBalances(payerAccountId, createdTimestamp);
        persistContractExecution(payerAccountId, contractId, consensusTimestamp);
        domainBuilder
                .transaction()
                .customize(transaction -> transaction
                        .consensusTimestamp(consensusTimestamp)
                        .entityId(contractId)
                        .nonce(0)
                        .parentConsensusTimestamp(null)
                        .payerAccountId(payerAccountId)
                        .scheduled(true)
                        .type(CONTRACTCALL.getProtoId())
                        .validStartNs(validStartNs))
                .persist();

        mockMvc.perform(prestateRequest(transactionIdString(payerAccountId, instant(validStartNs))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pre[*].address", hasItem(HEX_PREFIX + bytesToHex(payerAddress))));
    }

    @Test
    void prestateSerializesUnchangedFieldsAsNullAndStorageAsEmpty() throws Exception {
        final var payerAccountId = domainBuilder.entityId();
        final var contractId = domainBuilder.entityId();
        final var validStartNs = domainBuilder.timestamp();
        final var createdTimestamp = validStartNs - 10L;
        final var consensusTimestamp = validStartNs + 1_000L;
        final var payerEvmAddress = domainBuilder.evmAddress();

        persistTouchedAccount(payerAccountId, createdTimestamp, payerEvmAddress, EntityType.ACCOUNT);
        persistTouchedAccount(contractId, createdTimestamp, domainBuilder.evmAddress(), EntityType.CONTRACT);
        persistBalances(payerAccountId, createdTimestamp);
        persistContractExecution(payerAccountId, contractId, consensusTimestamp);
        domainBuilder
                .cryptoTransfer()
                .customize(transfer -> transfer.amount(-20L)
                        .consensusTimestamp(consensusTimestamp)
                        .entityId(payerAccountId.getId())
                        .payerAccountId(payerAccountId))
                .persist();
        domainBuilder
                .transaction()
                .customize(transaction -> transaction
                        .consensusTimestamp(consensusTimestamp)
                        .entityId(contractId)
                        .nonce(0)
                        .parentConsensusTimestamp(null)
                        .payerAccountId(payerAccountId)
                        .scheduled(false)
                        .type(CONTRACTCALL.getProtoId())
                        .validStartNs(validStartNs))
                .persist();

        // Only the payer's balance changed, so its code and nonce are serialized as null and its storage as empty
        mockMvc.perform(prestateRequest(transactionIdString(payerAccountId, instant(validStartNs)))
                        .queryParam("diff", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.post.length()").value(1))
                .andExpect(jsonPath("$.post[0].address").value(HEX_PREFIX + bytesToHex(payerEvmAddress)))
                .andExpect(jsonPath("$.post[0].balance").value(80))
                .andExpect(jsonPath("$.post[0]", hasEntry(equalTo("code"), nullValue())))
                .andExpect(jsonPath("$.post[0]", hasEntry(equalTo("nonce"), nullValue())))
                .andExpect(jsonPath("$.post[0].storage", anEmptyMap()))
                .andExpect(jsonPath("$.pre[0].storage", anEmptyMap()));

        // Both the account and the contract, whose storage is not requested, report an empty storage
        mockMvc.perform(prestateRequest(transactionIdString(payerAccountId, instant(validStartNs))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pre.length()").value(2))
                .andExpect(jsonPath("$.pre[0].storage", anEmptyMap()))
                .andExpect(jsonPath("$.pre[1].storage", anEmptyMap()));
    }

    @Test
    void prestateNotFoundForHookDispatch() throws Exception {
        final var payerAccountId = domainBuilder.entityId();
        final var hookContractId = hookContractEntityId();
        final var validStartNs = domainBuilder.timestamp();
        final var createdTimestamp = validStartNs - 10L;
        final var parentConsensusTimestamp = validStartNs + 1_000L;
        final var hookConsensusTimestamp = parentConsensusTimestamp + 1L;

        persistTouchedAccount(payerAccountId, createdTimestamp, domainBuilder.evmAddress(), EntityType.ACCOUNT);
        persistTouchedAccount(hookContractId, createdTimestamp, domainBuilder.evmAddress(), EntityType.CONTRACT);
        persistBalances(payerAccountId, createdTimestamp);
        persistContractExecution(payerAccountId, hookContractId, hookConsensusTimestamp);
        domainBuilder
                .transaction()
                .customize(transaction -> transaction
                        .consensusTimestamp(parentConsensusTimestamp)
                        .entityId(payerAccountId)
                        .nonce(0)
                        .parentConsensusTimestamp(null)
                        .payerAccountId(payerAccountId)
                        .type(CRYPTOTRANSFER.getProtoId())
                        .validStartNs(validStartNs))
                .persist();
        domainBuilder
                .transaction()
                .customize(transaction -> transaction
                        .consensusTimestamp(hookConsensusTimestamp)
                        .entityId(hookContractId)
                        .nonce(1)
                        .parentConsensusTimestamp(parentConsensusTimestamp)
                        .payerAccountId(payerAccountId)
                        .scheduled(false)
                        .type(CONTRACTCALL.getProtoId())
                        .validStartNs(validStartNs))
                .persist();

        mockMvc.perform(prestateRequest(transactionIdString(payerAccountId, instant(validStartNs))))
                .andExpect(status().isNotFound());
    }

    // --- Helper methods ---

    private MockHttpServletRequestBuilder prestateRequest(final TransactionIdOrHashParameter parameter) {
        final String transactionIdOrHash = switch (parameter) {
            case TransactionHashParameter hashParameter -> hashParameter.hash().toHexString();
            case TransactionIdParameter transactionIdParameter ->
                transactionIdString(transactionIdParameter.payerAccountId(), transactionIdParameter.validStart());
        };

        return prestateRequest(transactionIdOrHash);
    }

    private MockHttpServletRequestBuilder prestateRequest(final String transactionIdOrHash) {
        return get(PRESTATE_URI, transactionIdOrHash)
                .accept(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.ACCEPT_ENCODING, "gzip")
                .contentType(MediaType.APPLICATION_JSON);
    }

    private ResultMatcher responseBody(final Object expectedBody) {
        return content().string(jsonMapper.writeValueAsString(expectedBody));
    }

    private static String transactionIdString(final EntityId payerAccountId, final Instant validStart) {
        return "%s-%d-%d".formatted(payerAccountId, validStart.getEpochSecond(), validStart.getNano());
    }

    private void persistTouchedAccount(
            final EntityId entityId, final long createdTimestamp, final byte[] evmAddress, final EntityType type) {
        domainBuilder
                .entity(entityId, createdTimestamp)
                .customize(entity -> entity.evmAddress(evmAddress)
                        .timestampRange(Range.atLeast(createdTimestamp))
                        .type(type))
                .persist();
    }

    private void persistBalances(final EntityId accountId, final long timestamp) {
        domainBuilder
                .accountBalance()
                .customize(balance -> balance.id(new AccountBalance.Id(timestamp, systemEntity.treasuryAccount()))
                        .balance(1L))
                .persist();
        domainBuilder
                .accountBalance()
                .customize(balance ->
                        balance.id(new AccountBalance.Id(timestamp, accountId)).balance(100L))
                .persist();
    }

    private void persistContractExecution(
            final EntityId payerAccountId, final EntityId contractId, final long consensusTimestamp) {
        domainBuilder
                .contractAction()
                .customize(action -> action.consensusTimestamp(consensusTimestamp)
                        .payerAccountId(payerAccountId)
                        .caller(payerAccountId)
                        .callerType(EntityType.ACCOUNT)
                        .recipientAccount(null)
                        .recipientContract(contractId)
                        .value(0L)
                        .index(0))
                .persist();
        domainBuilder
                .contractResult()
                .customize(result -> result.consensusTimestamp(consensusTimestamp)
                        .contractId(contractId.getId())
                        .payerAccountId(payerAccountId)
                        .senderId(payerAccountId)
                        .createdContractIds(List.of())
                        .functionResult(new byte[0])
                        .amount(0L))
                .persist();
    }

    private static EntityId hookContractEntityId() {
        final var commonProperties = CommonProperties.getInstance();
        return EntityId.of(commonProperties.getShard(), commonProperties.getRealm(), RecordItem.HOOK_CONTRACT_NUM);
    }
}
