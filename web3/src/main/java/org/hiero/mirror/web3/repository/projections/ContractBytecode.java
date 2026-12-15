// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository.projections;

/**
 * Projection of a contract's ID and runtime bytecode, avoiding the load of the initcode and other columns.
 */
public record ContractBytecode(long id, byte[] runtimeBytecode) {}
