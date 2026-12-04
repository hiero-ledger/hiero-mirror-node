// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.controller;

import static org.hiero.mirror.web3.ApiEndpointName.ACTIONS;
import static org.hiero.mirror.web3.viewmodel.ActionTraceRequest.MAX_TRACE_TRANSACTIONS;

import jakarta.validation.Valid;
import java.util.List;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.rest.model.ActionTraceResponse;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hiero.mirror.web3.exception.ThrottleException;
import org.hiero.mirror.web3.service.ContractDebugService;
import org.hiero.mirror.web3.service.ContractExecutionService;
import org.hiero.mirror.web3.service.model.ContractExecutionParameters;
import org.hiero.mirror.web3.throttle.ThrottleManager;
import org.hiero.mirror.web3.viewmodel.ActionTraceBundle;
import org.hiero.mirror.web3.viewmodel.ActionTraceRequest;
import org.hiero.mirror.web3.viewmodel.BlockOverride;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.hiero.mirror.web3.viewmodel.ContractCallResponse;
import org.hiero.mirror.web3.viewmodel.StateOverride;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@CustomLog
@RequestMapping("/api/v1/contracts")
@RequiredArgsConstructor
@RestController
class ContractController {

    private final ContractDebugService contractDebugService;
    private final ContractExecutionService contractExecutionService;
    private final EvmProperties evmProperties;
    private final ThrottleManager throttleManager;
    private final Web3Properties web3Properties;

    @PostMapping(value = "/call/actions")
    ActionTraceResponse actions(
            @RequestBody @Valid final ActionTraceRequest request,
            @RequestHeader(value = HttpHeaders.ACCEPT_ENCODING, required = false) final String acceptEncoding) {
        if (!web3Properties.getApi(ACTIONS).isEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED);
        }
        validateTraceCallMany(request.getBundles());
        validateTransactionLimit(request.getBundles());
        GzipEncoding.validate(acceptEncoding);
        validateStateOverrides(request.getStateOverrides());
        validateBundles(request.getBundles());

        throttleActions(request);
        return new ActionTraceResponse()
                .bundles(contractDebugService.processTraceCall(request, throttleManager::restore));
    }

    @PostMapping(value = "/call")
    ContractCallResponse call(@RequestBody @Valid final ContractCallRequest request) {
        validateContractMaxGasLimit(request);
        validateBlockOverrides(request.getBlockOverride());
        validateStateOverrides(request.getStateOverrides());
        final var params = ContractExecutionParameters.of(request, request.getBlock(), request.getBlockOverride());

        throttleManager.throttle(request);
        return new ContractCallResponse(contractExecutionService
                .processCall(params, throttleManager::restore)
                .result());
    }

    /** Trace state overrides are allowed only at the request level, not on a bundle or a transaction. */
    private static void rejectNestedStateOverrides(final List<StateOverride> stateOverrides, final String level) {
        if (!stateOverrides.isEmpty()) {
            throw new InvalidParametersException(
                    "state_overrides must be set on the request, not on a %s.".formatted(level));
        }
    }

    /**
     * Charges each transaction with the same limits eth_call uses. A rejection returns the request tokens and the gas
     * taken by the transactions before it.
     */
    private void throttleActions(final ActionTraceRequest request) {
        int throttledCount = 0;
        long throttledGas = 0L;
        try {
            for (final var bundle : request.getBundles()) {
                for (final var transaction : bundle.getTransactions()) {
                    throttleManager.throttle(transaction);
                    throttledCount++;
                    throttledGas += transaction.getGas();
                }
            }
        } catch (final ThrottleException exception) {
            for (int i = 0; i < throttledCount; i++) {
                throttleManager.restoreRequest();
            }
            if (throttledGas > 0) {
                throttleManager.restore(throttledGas);
            }
            throw exception;
        }
    }

    private void validateBlockOverrides(final BlockOverride blockOverride) {
        if (!blockOverride.isEmpty() && !web3Properties.isEnableBlockOverrides()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Block overrides are not supported.");
        }
    }

    /** Validates every bundle and its transactions. The trace service runs them as they are in the request. */
    private void validateBundles(final List<ActionTraceBundle> bundles) {
        for (final var bundle : bundles) {
            validateBlockOverrides(bundle.getBlockOverride());
            rejectNestedStateOverrides(bundle.getStateOverrides(), "bundle");
            for (final var transaction : bundle.getTransactions()) {
                validateTraceTransaction(transaction);
            }
        }
    }

    private void validateContractMaxGasLimit(final ContractCallRequest request) {
        if (request.getGas() > evmProperties.getMaxGasLimit()) {
            throw new InvalidParametersException(
                    "gas field must be less than or equal to %d".formatted(evmProperties.getMaxGasLimit()));
        }
    }

    private void validateStateOverrides(final List<StateOverride> stateOverrides) {
        if (!stateOverrides.isEmpty() && !web3Properties.isEnableStateOverrides()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "State overrides are not supported.");
        }
    }

    /** More than one bundle, or more than one transaction in a bundle, is a {@code debug_traceCallMany} request. */
    private void validateTraceCallMany(final List<ActionTraceBundle> bundles) {
        if (evmProperties.isTraceMultipleTransactions()) {
            return;
        }
        if (bundles.size() > 1 || bundles.getFirst().getTransactions().size() > 1) {
            throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED, "debug_traceCallMany is not supported.");
        }
    }

    /**
     * A trace runs every transaction in the request block, with the request state overrides and the bundle block
     * override, so a transaction cannot set its own overrides. Estimation is not traced.
     */
    private void validateTraceTransaction(final ContractCallRequest transaction) {
        if (transaction.isEstimate()) {
            throw new InvalidParametersException("Estimate is not supported for tracing.");
        }
        if (!transaction.getBlockOverride().isEmpty()) {
            throw new InvalidParametersException("block_override must be set on the bundle, not on a transaction.");
        }
        rejectNestedStateOverrides(transaction.getStateOverrides(), "transaction");
        validateContractMaxGasLimit(transaction);
    }

    /**
     * Each bundle is limited to {@link ActionTraceRequest#MAX_TRACE_TRANSACTIONS} transactions on the request itself.
     * The same limit applies to the transactions of all bundles together.
     */
    private static void validateTransactionLimit(final List<ActionTraceBundle> bundles) {
        int count = 0;
        for (final var bundle : bundles) {
            count += bundle.getTransactions().size();
        }
        if (count > MAX_TRACE_TRANSACTIONS) {
            throw new InvalidParametersException(
                    "transactions field size must be between 1 and %d".formatted(MAX_TRACE_TRANSACTIONS));
        }
    }
}
