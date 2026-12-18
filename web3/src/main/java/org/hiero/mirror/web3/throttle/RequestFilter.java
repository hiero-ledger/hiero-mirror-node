// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.throttle;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.nio.CharBuffer;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import lombok.AccessLevel;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.hiero.mirror.web3.viewmodel.BlockType;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.jspecify.annotations.Nullable;
import org.springframework.validation.annotation.Validated;

@Data
@Validated
final class RequestFilter implements Predicate<ContractCallRequest> {

    private static final String HEX_PREFIX = "0x";

    @EqualsAndHashCode.Exclude
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    @ToString.Exclude
    private volatile String canonicalExpression;

    @NotBlank
    private String expression;

    @NotNull
    private FilterField field = FilterField.DATA;

    @NotNull
    private FilterType type = FilterType.CONTAINS;

    // A CONTAINS expression that is empty once canonicalized would match every request. EQUALS with an empty
    // canonical expression is allowed and matches a missing value, e.g. EQUALS "0x" on TO targets contract creation.
    @AssertTrue(message = "expression must not be empty after normalization unless the type is EQUALS")
    public boolean isExpressionNormalizable() {
        return expression == null
                || field == null
                || type != FilterType.CONTAINS
                || !normalizeExpression().isEmpty();
    }

    public void setExpression(String expression) {
        this.expression = expression;
        canonicalExpression = null;
    }

    public void setField(FilterField field) {
        this.field = field;
        canonicalExpression = null;
    }

    public void setType(FilterType type) {
        this.type = type;
        canonicalExpression = null;
    }

    @Override
    public boolean test(ContractCallRequest request) {
        final var canonical = canonicalExpression();
        if (type == FilterType.CONTAINS && canonical.isEmpty()) {
            return false;
        }

        return type.getPredicate().test(field.getExtractor().apply(request), canonical);
    }

    // Matches how the request's block is rendered: tags and numbers collapse to the block that is executed.
    private static String canonicalBlock(String value) {
        final var stripped = StringUtils.strip(value);
        try {
            return BlockType.of(stripped).toString();
        } catch (IllegalArgumentException e) {
            return stripped;
        }
    }

    private static String canonicalHexExpression(String value) {
        return stripHexPrefix(StringUtils.strip(value));
    }

    // A view past the prefix, so a large value such as calldata is not copied for every rule. Prefixed and unprefixed
    // hex execute identically, and null and empty both mean no value.
    private static CharSequence hexValue(@Nullable String value) {
        if (value == null) {
            return "";
        }

        if (!Strings.CI.startsWith(value, HEX_PREFIX)) {
            return value;
        }

        return CharBuffer.wrap(value, HEX_PREFIX.length(), value.length());
    }

    private static String stripHexPrefix(String value) {
        return Strings.CI.removeStart(StringUtils.defaultString(value), HEX_PREFIX);
    }

    private String canonicalExpression() {
        var canonical = canonicalExpression;
        if (canonical != null) {
            return canonical;
        }

        canonical = normalizeExpression();
        canonicalExpression = canonical;
        return canonical;
    }

    // A BLOCK substring is matched against the rendered block as written, since a partial value has no block meaning.
    private String normalizeExpression() {
        if (field == FilterField.BLOCK && type == FilterType.CONTAINS) {
            return StringUtils.strip(expression);
        }

        return field.getExpressionNormalizer().apply(expression);
    }

    @Getter
    @RequiredArgsConstructor
    enum FilterField {
        BLOCK(request -> String.valueOf(request.getBlock()), RequestFilter::canonicalBlock),
        DATA(request -> hexValue(request.getData()), RequestFilter::canonicalHexExpression),
        ESTIMATE(request -> String.valueOf(request.isEstimate()), UnaryOperator.identity()),
        FROM(request -> hexValue(request.getFrom()), RequestFilter::canonicalHexExpression),
        GAS(request -> String.valueOf(request.getGas()), UnaryOperator.identity()),
        TO(request -> hexValue(request.getTo()), RequestFilter::canonicalHexExpression),
        VALUE(request -> String.valueOf(request.getValue()), UnaryOperator.identity());

        private final Function<ContractCallRequest, CharSequence> extractor;
        private final UnaryOperator<String> expressionNormalizer;
    }

    @Getter
    @RequiredArgsConstructor
    enum FilterType {
        CONTAINS(Strings.CI::contains),
        EQUALS(Strings.CI::equals);

        private final BiPredicate<CharSequence, CharSequence> predicate;
    }
}
