// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.test.e2e.acceptance.config;

import static org.hiero.mirror.test.e2e.acceptance.config.RestProperties.URL_PREFIX;

import jakarta.inject.Named;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@ConfigurationProperties(prefix = "hiero.mirror.test.acceptance.web3")
@Data
@Named
@RequiredArgsConstructor
@Validated
public class Web3Properties implements ApiProperties {

    private String baseUrl;

    private boolean enabled = false;

    private boolean simulate = true;

    private boolean stateOverrides = true;

    private OpcodeTracerProperties opcodeTracer = new OpcodeTracerProperties();

    public String getBaseUrl() {
        if (baseUrl != null && !baseUrl.endsWith(URL_PREFIX)) {
            return baseUrl + URL_PREFIX;
        }
        return baseUrl;
    }

    @Data
    public static class OpcodeTracerProperties {

        private boolean enabled = true;
    }
}
