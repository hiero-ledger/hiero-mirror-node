// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.throttle;

import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.hiero.mirror.web3.viewmodel.SimulateRequest;

public interface ThrottleManager {

    void throttle(ContractCallRequest request);

    /**
     * Throttles the request once for the gas of all of its calls, and applies the request filters to each call.
     */
    void throttle(SimulateRequest request);

    void restore(long gas);
}
