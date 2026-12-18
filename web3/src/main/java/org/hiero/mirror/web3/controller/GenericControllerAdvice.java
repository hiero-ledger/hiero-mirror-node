// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.controller;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static org.springframework.http.HttpStatus.NOT_ACCEPTABLE;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.NOT_IMPLEMENTED;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.springframework.http.HttpStatus.TOO_MANY_REQUESTS;
import static org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST;
import static org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.hiero.mirror.common.CommonProperties;
import org.hiero.mirror.rest.model.ActionTraceResponse;
import org.hiero.mirror.web3.ApiEndpointName;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.evm.exception.PrecompileNotSupportedException;
import org.hiero.mirror.web3.exception.EntityNotFoundException;
import org.hiero.mirror.web3.exception.InvalidInputException;
import org.hiero.mirror.web3.exception.MirrorEvmTransactionException;
import org.hiero.mirror.web3.exception.ThrottleException;
import org.hiero.mirror.web3.exception.TraceTimeoutException;
import org.hiero.mirror.web3.viewmodel.GenericErrorResponse;
import org.hiero.mirror.web3.viewmodel.GenericErrorResponse.ErrorMessage;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.TypeMismatchException;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageConversionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.util.WebUtils;

@ControllerAdvice
@CustomLog
@Order(Ordered.HIGHEST_PRECEDENCE)
@RequiredArgsConstructor
class GenericControllerAdvice extends ResponseEntityExceptionHandler {

    /** JSON names are snake_case, except the ones the API keeps in camelCase. */
    private static final Set<String> CAMEL_CASE_JSON_NAMES = Set.of("gasPrice");

    private static final Pattern PROPERTY_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9]*");

    /** Where a camelCase name starts its next word. */
    private static final Pattern WORD_START = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])");

    private final Web3Properties properties;

    @Bean
    @SuppressWarnings("java:S5122") // Make sure that enabling CORS is safe here.
    public WebMvcConfigurer corsConfigurer() {
        return new WebMvcConfigurer() {
            @Override
            public void addCorsMappings(CorsRegistry registry) {
                registry.addMapping("/api/v1/contracts/**")
                        .allowedOrigins("*")
                        .exposedHeaders(CommonProperties.CLUSTER_ID_HEADER);
            }
        };
    }

    @ModelAttribute
    private void responseHeaders(HttpServletRequest request, HttpServletResponse response) {
        if (request.getAttribute(BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String requestMapping) {
            var endpoint = ApiEndpointName.fromPath(requestMapping);
            if (endpoint != null) {
                properties.getApi(endpoint).getResponse().getHeaders().forEach(response::setHeader);
            }
        }
    }

    @ExceptionHandler
    private ResponseEntity<?> defaultExceptionHandler(final Exception e, WebRequest request) {
        log.error("Generic error: ", e);
        var headers = e instanceof ErrorResponse er ? er.getHeaders() : null;
        return handleExceptionInternal(e, null, headers, INTERNAL_SERVER_ERROR, request);
    }

    @ExceptionHandler({HttpMessageConversionException.class, IllegalArgumentException.class, InvalidInputException.class
    })
    private ResponseEntity<?> badRequest(final Exception e, final WebRequest request) {
        return handleExceptionInternal(e, null, null, BAD_REQUEST, request);
    }

    // A transaction obtains its connection when it begins, so a deadline that passes before then surfaces wrapped
    @ExceptionHandler
    private ResponseEntity<?> cannotCreateTransactionException(
            final CannotCreateTransactionException e, final WebRequest request) {
        final var queryTimeoutException = ExceptionUtils.throwableOfType(e, QueryTimeoutException.class);
        if (queryTimeoutException != null) {
            return queryTimeoutException(queryTimeoutException, request);
        }

        return defaultExceptionHandler(e, request);
    }

    @ExceptionHandler
    private ResponseEntity<?> mirrorEvmTransactionError(
            final MirrorEvmTransactionException e, final WebRequest request) {
        request.setAttribute(WebUtils.ERROR_EXCEPTION_ATTRIBUTE, e, SCOPE_REQUEST);
        final var childTransactionErrors = e.getChildTransactionErrors().stream()
                .map(message -> new ErrorMessage(message, StringUtils.EMPTY, StringUtils.EMPTY))
                .toList();

        if (e.isServerError()) {
            return new ResponseEntity<>(
                    new GenericErrorResponse(e.getMessage(), StringUtils.EMPTY, StringUtils.EMPTY),
                    INTERNAL_SERVER_ERROR);
        } else {
            return new ResponseEntity<>(
                    new GenericErrorResponse(e.getMessage(), e.getDetail(), e.getData(), childTransactionErrors),
                    BAD_REQUEST);
        }
    }

    @ExceptionHandler
    private ResponseEntity<?> notFoundException(final EntityNotFoundException e, final WebRequest request) {
        return handleExceptionInternal(e, null, null, NOT_FOUND, request);
    }

    @ExceptionHandler
    private ResponseEntity<?> queryTimeoutException(final QueryTimeoutException e, WebRequest request) {
        return handleExceptionInternal(e, null, null, SERVICE_UNAVAILABLE, request);
    }

    /** A trace timeout has the same status as any other timeout, and returns the actions collected before it. */
    @ExceptionHandler
    private ResponseEntity<?> traceTimeoutException(final TraceTimeoutException e, final WebRequest request) {
        request.setAttribute(WebUtils.ERROR_EXCEPTION_ATTRIBUTE, e, SCOPE_REQUEST);
        return new ResponseEntity<>(new ActionTraceResponse().bundles(e.getActionResponses()), SERVICE_UNAVAILABLE);
    }

    /**
     * Temporary handler, intended for dealing with forthcoming features that are not yet available, such as the absence
     * of a precompile
     **/
    @ExceptionHandler
    private ResponseEntity<?> precompileNotSupportedException(
            final PrecompileNotSupportedException e, WebRequest request) {
        return handleExceptionInternal(e, null, null, NOT_IMPLEMENTED, request);
    }

    @ExceptionHandler
    private ResponseEntity<?> throttleException(final ThrottleException e, final WebRequest request) {
        return handleExceptionInternal(e, null, null, TOO_MANY_REQUESTS, request);
    }

    @ExceptionHandler
    private ResponseEntity<?> httpClientErrorException(final HttpClientErrorException e, final WebRequest request) {
        return handleExceptionInternal(e, null, null, NOT_ACCEPTABLE, request);
    }

    @Nullable
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        var messages = ex.getAllErrors().stream().map(this::formatErrorMessage).toList();
        request.setAttribute(WebUtils.ERROR_EXCEPTION_ATTRIBUTE, ex, SCOPE_REQUEST);
        return new ResponseEntity<>(new GenericErrorResponse(messages), headers, status);
    }

    @Nullable
    @Override
    protected ResponseEntity<Object> handleTypeMismatch(
            TypeMismatchException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        final var cause = ex.getRootCause() instanceof Exception rc ? rc : ex;
        return handleExceptionInternal(cause, null, headers, status, request);
    }

    /**
     * Builds the error response of every endpoint. Its message is the reason phrase of the status. Its detail is the
     * message of the exception, except in two cases:
     * <ul>
     *   <li>A 5xx response has an empty detail, so that it does not leak server errors. This includes the reason of a
     *       {@link ResponseStatusException}.</li>
     *   <li>A 4xx {@link ResponseStatusException} with a reason has the reason alone as its detail, as it is written
     *       for the client. Its message adds the status, so a block override on {@code /contracts/call} with block
     *       overrides disabled returns {@code Block overrides are not supported.} and not
     *       {@code 400 BAD_REQUEST "Block overrides are not supported."}.</li>
     * </ul>
     */
    @Nullable
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex, @Nullable Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        var message = statusCode instanceof HttpStatus hs ? hs.getReasonPhrase() : statusCode.toString();
        var detail = !statusCode.is5xxServerError() ? ex.getMessage() : StringUtils.EMPTY; // Don't leak server errors
        if (!statusCode.is5xxServerError()
                && ex instanceof ResponseStatusException responseStatusException
                && responseStatusException.getReason() != null) {
            detail = responseStatusException.getReason();
        }
        var genericErrorResponse = new GenericErrorResponse(message, detail, StringUtils.EMPTY);
        request.setAttribute(WebUtils.ERROR_EXCEPTION_ATTRIBUTE, ex, SCOPE_REQUEST);
        var responseHeaders = new HttpHeaders();
        if (headers != null) {
            responseHeaders.addAll(headers);
        }
        var servletResponse = request instanceof ServletWebRequest servletRequest ? servletRequest.getResponse() : null;
        properties.getApi(ApiEndpointName.DEFAULT).getResponse().getHeaders().forEach((name, value) -> {
            if (servletResponse == null || !servletResponse.containsHeader(name)) {
                responseHeaders.set(name, value);
            }
        });
        return new ResponseEntity<>(genericErrorResponse, responseHeaders, statusCode);
    }

    private ErrorMessage formatErrorMessage(ObjectError error) {
        var detail = error.getDefaultMessage();

        if (error instanceof FieldError fieldError) {
            detail = jsonPath(fieldError.getField()) + " field " + fieldError.getDefaultMessage();
        }

        return new ErrorMessage(BAD_REQUEST.getReasonPhrase(), detail, StringUtils.EMPTY);
    }

    /** Spells a Java property path such as {@code bundles[0].blockOverride.blockNumber} as the request JSON does. */
    private static String jsonPath(final String propertyPath) {
        return PROPERTY_NAME.matcher(propertyPath).replaceAll(match -> {
            final var name = match.group();
            return CAMEL_CASE_JSON_NAMES.contains(name)
                    ? name
                    : WORD_START.matcher(name).replaceAll("_").toLowerCase(Locale.ROOT);
        });
    }
}
