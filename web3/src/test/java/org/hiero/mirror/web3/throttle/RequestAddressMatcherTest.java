// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.throttle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.Optional;
import org.hiero.mirror.common.CommonProperties;
import org.hiero.mirror.common.domain.entity.Entity;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.web3.state.CommonEntityAccessor;
import org.hiero.mirror.web3.throttle.RequestFilter.FilterField;
import org.hiero.mirror.web3.throttle.RequestFilter.FilterType;
import org.hiero.mirror.web3.viewmodel.ContractCallRequest;
import org.hyperledger.besu.datatypes.Address;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
final class RequestAddressMatcherTest {

    private static final String ALIAS = "0x67d8d32e9bf1a9968a5ff53b87d777aa8ebbee69";
    private static final byte[] ALIAS_BYTES =
            Address.fromHexString(ALIAS).getBytes().toArrayUnsafe();
    private static final EntityId ENTITY_ID = EntityId.of(
            CommonProperties.getInstance().getShard(),
            CommonProperties.getInstance().getRealm(),
            1252L);
    private static final String LONG_ZERO = "0x00000000000000000000000000000000000004e4";
    private static final String OTHER_ALIAS = "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @Mock
    private CommonEntityAccessor commonEntityAccessor;

    @Mock
    private Entity entity;

    private RequestAddressMatcher matcher;

    @BeforeEach
    void setup() {
        matcher = new RequestAddressMatcher(commonEntityAccessor);
    }

    @ParameterizedTest
    @EnumSource(
            value = FilterField.class,
            names = {"FROM", "TO"})
    void containsFullAddressMatchesTheOtherForm(FilterField field) {
        stubSameEntity();
        final var request = request(field, ALIAS);

        assertThat(matcher.matches(filter(field, FilterType.CONTAINS, LONG_ZERO), request))
                .isTrue();
        stubAliasLookup();
        assertThat(matcher.matches(filter(field, FilterType.CONTAINS, ALIAS), request(field, LONG_ZERO)))
                .isTrue();
    }

    @ParameterizedTest
    @EnumSource(
            value = FilterField.class,
            names = {"FROM", "TO"})
    void equalsMatchesTheOtherForm(FilterField field) {
        stubSameEntity();

        assertThat(matcher.matches(filter(field, FilterType.EQUALS, LONG_ZERO), request(field, ALIAS)))
                .isTrue();
        stubAliasLookup();
        assertThat(matcher.matches(filter(field, FilterType.EQUALS, ALIAS), request(field, LONG_ZERO)))
                .isTrue();
    }

    @Test
    void partialContainsDoesNotExpandAliases() {
        final var request = request(FilterField.TO, ALIAS);

        assertThat(matcher.matches(filter(FilterField.TO, FilterType.CONTAINS, "04e4"), request))
                .isFalse();
    }

    @Test
    void unrelatedEntitiesDoNotMatch() {
        stubSameEntity();

        assertThat(matcher.matches(
                        filter(FilterField.TO, FilterType.EQUALS, LONG_ZERO), request(FilterField.TO, OTHER_ALIAS)))
                .isFalse();
    }

    @Test
    void unresolvedAddressesDoNotMatch() {
        when(commonEntityAccessor.get(ENTITY_ID, Optional.empty())).thenReturn(Optional.empty());

        assertThat(matcher.matches(
                        filter(FilterField.FROM, FilterType.EQUALS, LONG_ZERO), request(FilterField.FROM, ALIAS)))
                .isFalse();
    }

    private RequestFilter filter(FilterField field, FilterType type, String expression) {
        final var filter = new RequestFilter();
        filter.setExpression(expression);
        filter.setField(field);
        filter.setType(type);
        return filter;
    }

    private ContractCallRequest request(FilterField field, String address) {
        final var request = new ContractCallRequest();
        if (field == FilterField.TO) {
            request.setTo(address);
        } else {
            request.setFrom(address);
        }
        return request;
    }

    private void stubSameEntity() {
        when(entity.getId()).thenReturn(ENTITY_ID.getId());
        when(entity.getEvmAddress()).thenReturn(ALIAS_BYTES);
        when(commonEntityAccessor.get(ENTITY_ID, Optional.empty())).thenReturn(Optional.of(entity));
    }

    private void stubAliasLookup() {
        when(commonEntityAccessor.get(Bytes.wrap(ALIAS_BYTES), Optional.empty()))
                .thenReturn(Optional.of(entity));
    }
}
