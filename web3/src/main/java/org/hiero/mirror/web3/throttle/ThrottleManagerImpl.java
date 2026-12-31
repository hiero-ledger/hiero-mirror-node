// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.throttle;

import static org.hiero.mirror.web3.config.ThrottleConfiguration.GAS_LIMIT_BUCKET;
import static org.hiero.mirror.web3.config.ThrottleConfiguration.RATE_LIMIT_BUCKET;

import io.github.bucket4j.Bucket;
import jakarta.inject.Named;
import java.util.List;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.web3.exception.ThrottleException;
import org.hiero.mirror.web3.viewmodel.ActionTraceRequest;
import org.hiero.mirror.web3.viewmodel.CallBundle;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.hiero.mirror.web3.viewmodel.SimulateRequest;
import org.springframework.beans.factory.annotation.Qualifier;

@CustomLog
@Named
@RequiredArgsConstructor
final class ThrottleManagerImpl implements ThrottleManager {

    static final String REQUEST_PER_SECOND_LIMIT_EXCEEDED = "Requests per second rate limit exceeded";
    static final String GAS_PER_SECOND_LIMIT_EXCEEDED = "Gas per second rate limit exceeded.";

    @Qualifier(GAS_LIMIT_BUCKET)
    private final Bucket gasLimitBucket;

    @Qualifier(RATE_LIMIT_BUCKET)
    private final Bucket rateLimitBucket;

    private final ThrottleProperties throttleProperties;

    @Override
    public long throttle(final ActionTraceRequest request) {
        return throttle(request.getBundles());
    }

    @Override
    public void throttle(ContractCallRequest request) {
        // Filters run first, so a rejected request takes no gas from the bucket.
        applyRequestFilters(request);
        throttle(request.getGas());
    }

    @Override
    public long throttle(SimulateRequest request) {
        return throttle(request.getBlockStateCalls());
    }

    @Override
    public void restore(long gas) {
        if (!throttleProperties.isEnabled()) {
            return;
        }
        long tokens = throttleProperties.scaleGas(gas);
        if (tokens > 0) {
            gasLimitBucket.addTokens(tokens);
        }
    }

    private void action(RequestProperties filter, ContractCallRequest request) {
        switch (filter.getAction()) {
            case LOG -> log.info("{}", request);
            case REJECT -> throw new ThrottleException("Invalid request");
            case THROTTLE -> {
                if (!filter.getBucket().tryConsume(1)) {
                    throw new ThrottleException(REQUEST_PER_SECOND_LIMIT_EXCEEDED);
                }
            }
        }
    }

    private void applyRequestFilters(ContractCallRequest request) {
        for (final var requestFilter : throttleProperties.getRequest()) {
            if (requestFilter.test(request)) {
                action(requestFilter, request);
            }
        }
    }

    /** Applies the request filters to each call, then throttles once for the gas of all calls, which it returns. */
    private long throttle(final List<? extends CallBundle> bundles) {
        long gas = 0L;
        for (final var bundle : bundles) {
            for (final var call : bundle.getCalls()) {
                applyRequestFilters(call);
                gas += call.getGas();
            }
        }
        throttle(gas);
        return gas;
    }

    private void throttle(long gas) {
        if (!throttleProperties.isEnabled()) {
            return;
        }
        if (!rateLimitBucket.tryConsume(1)) {
            throw new ThrottleException(REQUEST_PER_SECOND_LIMIT_EXCEEDED);
        } else if (!gasLimitBucket.tryConsume(throttleProperties.scaleGas(gas))) {
            throw new ThrottleException(GAS_PER_SECOND_LIMIT_EXCEEDED);
        }
    }
}
