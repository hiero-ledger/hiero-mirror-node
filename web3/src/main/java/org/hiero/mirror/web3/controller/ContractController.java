// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.controller;

import static org.hiero.mirror.web3.ApiEndpointName.SIMULATE;
import static org.hiero.mirror.web3.service.model.CallServiceParameters.CallType.ETH_CALL;
import static org.hiero.mirror.web3.service.model.CallServiceParameters.CallType.ETH_ESTIMATE_GAS;

import jakarta.validation.Valid;
import java.util.List;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.rest.model.SimulateResponse;
import org.hiero.mirror.web3.Web3Properties;
import org.hiero.mirror.web3.common.ContractCallContext;
import org.hiero.mirror.web3.evm.properties.EvmProperties;
import org.hiero.mirror.web3.exception.InvalidParametersException;
import org.hiero.mirror.web3.service.ContractExecutionService;
import org.hiero.mirror.web3.service.ContractSimulateService;
import org.hiero.mirror.web3.service.model.ContractExecutionParameters;
import org.hiero.mirror.web3.throttle.ThrottleManager;
import org.hiero.mirror.web3.viewmodel.BlockOverride;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.hiero.mirror.web3.viewmodel.ContractCallResponse;
import org.hiero.mirror.web3.viewmodel.SimulateRequest;
import org.hiero.mirror.web3.viewmodel.StateOverride;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@CustomLog
@RequestMapping("/api/v1/contracts")
@RequiredArgsConstructor
@RestController
class ContractController {

    private final ContractExecutionService contractExecutionService;
    private final ContractSimulateService contractSimulateService;
    private final EvmProperties evmProperties;
    private final Web3Properties web3Properties;
    private final ThrottleManager throttleManager;

    @PostMapping(value = "/call")
    ContractCallResponse call(@RequestBody @Valid ContractCallRequest request) {
        validateContractMaxGasLimit(request);
        validateBlockOverrides(request.getBlockOverride());
        validateStateOverrides(request.getStateOverrides());
        final var callType = request.isEstimate() ? ETH_ESTIMATE_GAS : ETH_CALL;
        final var params = ContractExecutionParameters.from(request, request.getBlock(), callType);

        throttleManager.throttle(request);
        return ContractCallContext.run(ctx -> {
            // Until the EVM runs, none of the reserved gas has been used, so all of it is refundable.
            ctx.setRefundableGas(request.getGas());
            try {
                return new ContractCallResponse(contractExecutionService.processCall(params, ctx));
            } finally {
                throttleManager.restore(ctx.getRefundableGas());
            }
        });
    }

    @PostMapping(value = "/simulate")
    SimulateResponse simulate(@RequestBody @Valid SimulateRequest request) {
        if (!web3Properties.getApi(SIMULATE).isEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED);
        }
        validateSimulateRequest(request);

        final long gas = throttleManager.throttle(request);
        return ContractCallContext.run(context -> {
            // Until the EVM runs, none of the reserved gas has been used, so all of it is refundable.
            context.setRefundableGas(gas);
            try {
                return contractSimulateService.simulate(request, context);
            } finally {
                throttleManager.restore(context.getRefundableGas());
            }
        });
    }

    private void validateBlockOverrides(final BlockOverride blockOverride) {
        if (!blockOverride.isEmpty() && !web3Properties.isEnableBlockOverrides()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Block overrides are not supported.");
        }
    }

    private void validateContractMaxGasLimit(ContractCallRequest request) {
        if (request.getGas() > evmProperties.getMaxGasLimit()) {
            throw new InvalidParametersException(
                    "gas field must be less than or equal to %d".formatted(evmProperties.getMaxGasLimit()));
        }
    }

    private void validateSimulateRequest(SimulateRequest request) {
        if (request.getBlockStateCalls().size() > 1 && !evmProperties.isSimulateMultipleBlocks()) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_IMPLEMENTED, "Multiple block_state_calls entries are not supported.");
        }
        for (final var blockCall : request.getBlockStateCalls()) {
            validateBlockOverrides(blockCall.getBlockOverride());
            validateStateOverrides(blockCall.getStateOverrides());
            for (final var call : blockCall.getCalls()) {
                validateContractMaxGasLimit(call);
                // HIP-1485 allows them on the entry only.
                if (!call.getBlockOverride().isEmpty()) {
                    throw new InvalidParametersException(
                            "block_override is only supported on the entry, not on a call");
                }
                if (!call.getStateOverrides().isEmpty()) {
                    throw new InvalidParametersException(
                            "state_overrides are only supported on the entry, not on a call");
                }
            }
        }
    }

    private void validateStateOverrides(final List<StateOverride> stateOverrides) {
        if (!stateOverrides.isEmpty() && !web3Properties.isEnableStateOverrides()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "State overrides are not supported.");
        }
    }
}
