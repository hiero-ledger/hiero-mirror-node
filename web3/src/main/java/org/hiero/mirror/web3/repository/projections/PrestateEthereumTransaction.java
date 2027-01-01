// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository.projections;

import org.hiero.mirror.common.domain.transaction.AuthorizationListHolder;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The Ethereum transaction columns the prestate tracer needs, avoiding the load of the call data, access list and
 * signature. The authorization list is read through its {@link AuthorizationListHolder}, since Spring Data JDBC maps
 * a bare list as a separate table.
 */
@NullMarked
public record PrestateEthereumTransaction(
        @Nullable Long nonce,
        byte @Nullable [] chainId,
        @Nullable AuthorizationListHolder authorizationList) {}
