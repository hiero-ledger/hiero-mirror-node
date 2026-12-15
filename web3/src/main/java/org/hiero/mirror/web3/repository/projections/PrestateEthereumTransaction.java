// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository.projections;

import java.util.List;
import org.hiero.mirror.common.domain.transaction.Authorization;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The Ethereum transaction columns the prestate tracer needs, avoiding the load of the call data, access list and
 * signature.
 */
@NullMarked
public record PrestateEthereumTransaction(
        @Nullable Long nonce,
        byte @Nullable [] chainId,
        @Nullable List<Authorization> authorizationList) {}
