// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.throttle;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.springframework.validation.annotation.Validated;

@Data
@Validated
final class RequestFilter implements Predicate<ContractCallRequest> {

    private static final String HEX_PREFIX = "0x";

    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private volatile String canonicalExpression;

    @NotBlank
    private String expression;

    @NotNull
    private FilterField field = FilterField.DATA;

    @NotNull
    private FilterType type = FilterType.CONTAINS;

    // A hex expression that is only a prefix would be empty once canonicalized and match every request.
    @AssertTrue(message = "expression must not be empty after normalization")
    public boolean isExpressionNormalizable() {
        return expression == null
                || field == null
                || !field.getExpressionNormalizer().apply(expression).isEmpty();
    }

    public void setExpression(String expression) {
        this.expression = expression;
        canonicalExpression = null;
    }

    public void setField(FilterField field) {
        this.field = field;
        canonicalExpression = null;
    }

    @Override
    public boolean test(ContractCallRequest request) {
        return type.getPredicate().test(field.getExtractor().apply(request), canonicalExpression());
    }

    // Matches how the request's block is rendered: tags and numbers collapse to the block that is executed.
    private static String canonicalBlock(String value) {
        try {
            return BlockType.of(value).toString();
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    private String canonicalExpression() {
        var canonical = canonicalExpression;
        if (canonical != null) {
            return canonical;
        }

        canonical = field.getExpressionNormalizer().apply(expression);
        canonicalExpression = canonical;
        return canonical;
    }

    // Prefixed and unprefixed hex execute identically, and null and empty both mean no value.
    private static String stripHexPrefix(String value) {
        return Strings.CI.removeStart(StringUtils.defaultString(value), HEX_PREFIX);
    }

    @Getter
    @RequiredArgsConstructor
    enum FilterField {
        BLOCK(request -> String.valueOf(request.getBlock()), RequestFilter::canonicalBlock),
        DATA(request -> stripHexPrefix(request.getData()), RequestFilter::stripHexPrefix),
        ESTIMATE(request -> String.valueOf(request.isEstimate()), UnaryOperator.identity()),
        FROM(request -> stripHexPrefix(request.getFrom()), RequestFilter::stripHexPrefix),
        GAS(request -> String.valueOf(request.getGas()), UnaryOperator.identity()),
        TO(request -> stripHexPrefix(request.getTo()), RequestFilter::stripHexPrefix),
        VALUE(request -> String.valueOf(request.getValue()), UnaryOperator.identity());

        private final Function<ContractCallRequest, String> extractor;
        private final UnaryOperator<String> expressionNormalizer;
    }

    @Getter
    @RequiredArgsConstructor
    enum FilterType {
        CONTAINS(Strings.CI::contains),
        EQUALS(String::equalsIgnoreCase);

        private final BiPredicate<String, String> predicate;
    }
}
