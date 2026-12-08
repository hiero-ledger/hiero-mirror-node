// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.viewmodel;

import java.util.List;
import org.jspecify.annotations.NullMarked;

/** The calls of a request that run one after another under the same block and state overrides. */
@NullMarked
public interface CallBundle {

    BlockOverride getBlockOverride();

    List<ContractCallRequest> getCalls();

    List<StateOverride> getStateOverrides();
}
