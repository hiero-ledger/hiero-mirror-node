// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.throttle;

import static org.hiero.mirror.common.util.DomainUtils.EVM_ADDRESS_LENGTH;
import static org.hiero.mirror.web3.evm.utils.EvmTokenUtils.entityIdFromEvmAddress;
import static org.hiero.mirror.web3.evm.utils.EvmTokenUtils.toAddress;

import com.hedera.pbj.runtime.io.buffer.Bytes;
import jakarta.inject.Named;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.web3.state.CommonEntityAccessor;
import org.hiero.mirror.web3.throttle.RequestFilter.FilterField;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.hyperledger.besu.datatypes.Address;
import org.jspecify.annotations.Nullable;

@Named
@RequiredArgsConstructor
final class RequestAddressMatcher {

    private final CommonEntityAccessor commonEntityAccessor;

    boolean matches(RequestFilter filter, ContractCallRequest request) {
        if (filter.test(request)) {
            return true;
        }

        final var field = filter.getField();
        if (field != FilterField.FROM && field != FilterField.TO) {
            return false;
        }

        final var expressionAddress = parseFullAddress(filter.getExpression());
        if (expressionAddress == null) {
            return false;
        }

        final var requestAddress = parseFullAddress(requestValue(field, request));
        if (requestAddress == null) {
            return false;
        }

        final var entity = resolve(expressionAddress);
        return entity != null && matchesEntity(entity, requestAddress);
    }

    private boolean matchesAddress(byte @Nullable [] candidate, Address address) {
        return candidate != null && candidate.length == EVM_ADDRESS_LENGTH && address.equals(toAddress(candidate));
    }

    private boolean matchesEntity(Entity entity, Address address) {
        return address.equals(toAddress(entity.getId()))
                || matchesAddress(entity.getEvmAddress(), address)
                || matchesAddress(entity.getAlias(), address);
    }

    private @Nullable Address parseFullAddress(@Nullable String value) {
        if (value == null) {
            return null;
        }

        try {
            return Address.fromHexStringStrict(StringUtils.strip(value));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private @Nullable String requestValue(FilterField field, ContractCallRequest request) {
        return field == FilterField.TO ? request.getTo() : request.getFrom();
    }

    private @Nullable Entity resolve(Address address) {
        final var entityId = entityIdFromEvmAddress(address);
        final var entity = entityId != null
                ? commonEntityAccessor.get(entityId, Optional.empty())
                : commonEntityAccessor.get(Bytes.wrap(address.getBytes().toArrayUnsafe()), Optional.empty());
        return entity.orElse(null);
    }
}
