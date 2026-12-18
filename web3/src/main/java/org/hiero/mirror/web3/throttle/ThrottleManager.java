// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.throttle;

import org.hiero.mirror.web3.viewmodel.ActionTraceRequest;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.hiero.mirror.web3.viewmodel.SimulateRequest;

public interface ThrottleManager {

    void restore(long gas);

    /**
     * Applies the request filters to each transaction, then throttles the request once for the gas of all of its
     * transactions.
     *
     * @return the gas of all transactions
     */
    long throttle(ActionTraceRequest request);

    void throttle(ContractCallRequest request);

    /**
     * Applies the request filters to each call, then throttles the request once for the gas of all of its calls.
     *
     * @return the gas of all calls
     */
    long throttle(SimulateRequest request);
}
