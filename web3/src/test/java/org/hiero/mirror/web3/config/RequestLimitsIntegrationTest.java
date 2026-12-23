// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.mirror.web3.ApiEndpointName.CALL;
import static org.hiero.mirror.web3.validation.HexValidator.HEX_PREFIX;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.annotation.Resource;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.service.ContractExecutionService;
import org.hiero.mirror.web3.service.model.ContractExecutionResult;
import org.hiero.mirror.web3.throttle.ThrottleManager;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.filter.FormContentFilter;
import org.springframework.web.multipart.MultipartResolver;

@AutoConfigureMockMvc
final class RequestLimitsIntegrationTest extends Web3IntegrationTest {

    private static final String CALL_URI = "/api/v1/contracts/call";
    private static final int REQUEST_SIZE = 256 * 1024;

    @Resource
    private ApplicationContext applicationContext;

    @Resource
    private MockMvc mockMvc;

    @MockitoBean
    private ContractExecutionService service;

    @MockitoBean
    private ThrottleManager throttleManager;

    @Resource
    private Web3Properties web3Properties;

    @BeforeEach
    void setUp() {
        throttleManager.throttle(any(ContractCallRequest.class));
        web3Properties.getApi(CALL).setEnabled(true);
        given(service.processCall(any(), any())).willReturn(new ContractExecutionResult(HEX_PREFIX, 0L));
    }

    @Test
    void accepts256KiBContractCall() throws Exception {
        final var body = requestBody(REQUEST_SIZE);
        assertThat(body).hasSize(REQUEST_SIZE);

        mockMvc.perform(post(CALL_URI)
                        .accept(MediaType.APPLICATION_JSON)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());
    }

    @Test
    void disablesUnusedFormAndMultipartParsing() {
        assertThat(applicationContext.getBeansOfType(FormContentFilter.class)).isEmpty();
        assertThat(applicationContext.getBeansOfType(MultipartResolver.class)).isEmpty();
    }

    private static String requestBody(final int size) {
        final var prefix =
                "{\"data\":\"0x\",\"from\":\"0x00000000000000000000000000000000000004e2\",\"gas\":21000,\"to\":\"0x00000000000000000000000000000000000004e4\",\"value\":0}";
        final int pad = size - prefix.length();
        if (pad < 0) {
            throw new IllegalArgumentException("size is smaller than the request envelope");
        }

        // Keep the hex data length even while growing the JSON body to the requested size.
        final int hexPad = pad - (pad % 2);
        final var body = prefix.replace("\"data\":\"0x\"", "\"data\":\"0x" + "a".repeat(hexPad) + "\"");
        if (body.length() == size) {
            return body;
        }

        return body.substring(0, body.length() - 1) + " ".repeat(size - body.length()) + "}";
    }
}
