// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.domain.contract;

import static org.assertj.core.api.Assertions.assertThat;

import org.hiero.mirror.common.util.CommonUtils;
import org.hiero.mirror.common.util.DomainUtils;
import org.junit.jupiter.api.Test;

final class ContractResultTest {

    @Test
    void setBloom() {
        final var contractResult = new ContractResult();

        // when, then
        final byte[] bloom = CommonUtils.nextBytes(256);
        contractResult.setBloom(bloom);
        assertThat(contractResult.getBloom()).isEqualTo(bloom);

        // when, then
        contractResult.setBloom(new byte[256]);
        assertThat(contractResult.getBloom()).isEmpty();
    }

    @Test
    void setErrorDetails() {
        final var errorDetailsPrefix = "error details";
        final var contractResult = new ContractResult();
        contractResult.setErrorDetails(errorDetailsPrefix + DomainUtils.NULL_CHARACTER);
        assertThat(contractResult.getErrorDetails())
                .startsWith(errorDetailsPrefix)
                .doesNotContain(String.valueOf(DomainUtils.NULL_CHARACTER));

        final var contractResult2 = ContractResult.builder()
                .errorDetails(errorDetailsPrefix + DomainUtils.NULL_CHARACTER)
                .build();
        assertThat(contractResult2.getErrorDetails())
                .startsWith(errorDetailsPrefix)
                .doesNotContain(String.valueOf(DomainUtils.NULL_CHARACTER));
    }

    @Test
    void setErrorMessage() {
        final var errorMessagePrefix = "error message";
        final var contractResult = new ContractResult();
        contractResult.setErrorMessage(errorMessagePrefix + DomainUtils.NULL_CHARACTER);
        assertThat(contractResult.getErrorMessage())
                .startsWith(errorMessagePrefix)
                .doesNotContain(String.valueOf(DomainUtils.NULL_CHARACTER));

        final var contractResult2 = ContractResult.builder()
                .errorMessage(errorMessagePrefix + DomainUtils.NULL_CHARACTER)
                .build();
        assertThat(contractResult2.getErrorMessage())
                .startsWith(errorMessagePrefix)
                .doesNotContain(String.valueOf(DomainUtils.NULL_CHARACTER));
    }
}
