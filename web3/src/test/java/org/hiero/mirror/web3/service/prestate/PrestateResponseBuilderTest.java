// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.service.prestate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.hiero.mirror.common.domain.entity.EntityType.ACCOUNT;
import static org.hiero.mirror.common.domain.entity.EntityType.CONTRACT;
import static org.hiero.mirror.web3.utils.ByteUtils.ZERO_WORD;

import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.hiero.mirror.common.domain.entity.EntityType;
import org.hiero.mirror.rest.model.PrestateAccountTrace;
import org.hiero.mirror.web3.repository.projections.PrestateEntity;
import org.hiero.mirror.web3.service.prestate.PrestateSnapshot.Balance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

final class PrestateResponseBuilderTest {

    private static final long ACCOUNT_ID = 1001L;
    private static final String ACCOUNT_LONG_ZERO_ADDRESS = "0x00000000000000000000000000000000000003e9";
    private static final long CONTRACT_ID = 4001L;
    private static final String CONTRACT_LONG_ZERO_ADDRESS = "0x0000000000000000000000000000000000000fa1";
    private static final String SLOT_1 = "0x01";
    private static final String SLOT_2 = "0x02";
    private static final String SLOT_3 = "0x03";
    private static final String SLOT_4 = "0x04";
    private static final String VALUE_1 = "0x0a";
    private static final String VALUE_2 = "0x0b";
    private static final String VALUE_3 = "0x0c";
    private static final String VALUE_4 = "0x0d";
    private static final String VALUE_5 = "0x0e";

    @Test
    void addCreatedAddsFullPostTrace() {
        final var builder = new PrestateResponseBuilder(true, true, 1);

        builder.addCreated(contract(CONTRACT_ID), 50L, 1L, Map.of(SLOT_1, VALUE_1));
        final var response = builder.build();

        assertThat(response.getPre()).isEmpty();
        assertThat(response.getPost())
                .containsExactly(contractTrace(CONTRACT_LONG_ZERO_ADDRESS, 50L, 1L, Map.of(SLOT_1, VALUE_1)));
        assertThat(builder.contractIds()).containsExactly(CONTRACT_ID);
    }

    @Test
    void addModifiedIgnoresPostStorageOfAccounts() {
        final var builder = new PrestateResponseBuilder(false, true, 1);

        builder.addModified(account(ACCOUNT_ID), new Balance(100L, 100L), 1L, 1L, null, Map.of(SLOT_1, VALUE_1));
        final var response = builder.build();

        assertThat(response.getPre()).isEmpty();
        assertThat(response.getPost()).isEmpty();
    }

    @Test
    void addModifiedLeavesOutUnchangedContract() {
        final var builder = new PrestateResponseBuilder(true, true, 1);
        final var storage = Map.of(SLOT_1, VALUE_1);

        builder.addModified(contract(CONTRACT_ID), new Balance(100L, 100L), 1L, 1L, storage, storage);
        final var response = builder.build();

        assertThat(response.getPre()).isEmpty();
        assertThat(response.getPost()).isEmpty();
        assertThat(builder.contractIds()).isEmpty();
    }

    @Test
    void addModifiedOfAccountThatWasEmptyOnlyReportsPost() {
        final var builder = new PrestateResponseBuilder(false, true, 1);

        builder.addModified(account(ACCOUNT_ID), new Balance(0L, 30L), 0L, 0L, null, null);
        final var response = builder.build();

        assertThat(response.getPre()).isEmpty();
        assertThat(response.getPost()).containsExactly(trace(ACCOUNT_LONG_ZERO_ADDRESS, 30L, null, Map.of()));
    }

    @Test
    void addModifiedReportsOnlyChangedBalance() {
        final var builder = new PrestateResponseBuilder(true, true, 1);

        builder.addModified(account(ACCOUNT_ID), new Balance(100L, 90L), 1L, 1L, null, null);
        final var response = builder.build();

        assertThat(response.getPre()).containsExactly(trace(ACCOUNT_LONG_ZERO_ADDRESS, 100L, 1L, Map.of()));
        assertThat(response.getPost()).containsExactly(trace(ACCOUNT_LONG_ZERO_ADDRESS, 90L, null, Map.of()));
        assertThat(builder.contractIds()).isEmpty();
    }

    @Test
    void addModifiedReportsOnlyChangedNonce() {
        final var builder = new PrestateResponseBuilder(true, true, 1);

        builder.addModified(contract(CONTRACT_ID), new Balance(100L, 100L), 1L, 2L, null, null);
        final var response = builder.build();

        assertThat(response.getPre()).containsExactly(contractTrace(CONTRACT_LONG_ZERO_ADDRESS, 100L, 1L, Map.of()));
        assertThat(response.getPost()).containsExactly(trace(CONTRACT_LONG_ZERO_ADDRESS, null, 2L, Map.of()));
        assertThat(builder.contractIds()).containsExactly(CONTRACT_ID);
    }

    @Test
    void addModifiedReportsStorageDiffOfContracts() {
        final var builder = new PrestateResponseBuilder(false, true, 1);
        final var preStorage = Map.of(SLOT_1, VALUE_1, SLOT_2, VALUE_2, SLOT_3, VALUE_3);
        final var postStorage = Map.of(SLOT_1, VALUE_1, SLOT_2, VALUE_4, SLOT_4, VALUE_5);

        builder.addModified(contract(CONTRACT_ID), new Balance(100L, 100L), 1L, 1L, preStorage, postStorage);
        final var response = builder.build();

        assertThat(response.getPre()).containsExactly(trace(CONTRACT_LONG_ZERO_ADDRESS, 100L, 1L, preStorage));
        assertThat(response.getPost()).hasSize(1);
        final var post = response.getPost().getFirst();
        assertThat(post).isEqualTo(trace(CONTRACT_LONG_ZERO_ADDRESS, null, null, post.getStorage()));
        // A slot that is no longer written is reported as cleared, and the slots are ordered
        assertThat(post.getStorage())
                .containsExactly(Map.entry(SLOT_2, VALUE_4), Map.entry(SLOT_3, ZERO_WORD), Map.entry(SLOT_4, VALUE_5));
    }

    @Test
    void addModifiedReportsWrittenSlotsWithoutPreStorage() {
        final var builder = new PrestateResponseBuilder(false, true, 1);

        builder.addModified(contract(CONTRACT_ID), new Balance(100L, 100L), 1L, 1L, null, Map.of(SLOT_1, VALUE_1));
        final var response = builder.build();

        assertThat(response.getPre()).containsExactly(trace(CONTRACT_LONG_ZERO_ADDRESS, 100L, 1L, Map.of()));
        assertThat(response.getPost())
                .containsExactly(trace(CONTRACT_LONG_ZERO_ADDRESS, null, null, Map.of(SLOT_1, VALUE_1)));
    }

    @Test
    void addModifiedUsesPostStorageAsDiffWhenEverySlotChanged() {
        final var builder = new PrestateResponseBuilder(false, true, 1);
        final var preStorage = new TreeMap<>(Map.of(SLOT_1, VALUE_1, SLOT_2, VALUE_2));
        final var postStorage = new TreeMap<>(Map.of(SLOT_1, VALUE_3, SLOT_2, VALUE_4));

        builder.addModified(contract(CONTRACT_ID), new Balance(100L, 100L), 1L, 1L, preStorage, postStorage);
        final var response = builder.build();

        assertThat(response.getPre()).containsExactly(trace(CONTRACT_LONG_ZERO_ADDRESS, 100L, 1L, preStorage));
        assertThat(response.getPost()).containsExactly(trace(CONTRACT_LONG_ZERO_ADDRESS, null, null, postStorage));
        assertThat(response.getPost().getFirst().getStorage()).isSameAs(postStorage);
    }

    @Test
    void addPrestateDoesNotTrackContractsWithoutCode() {
        final var builder = new PrestateResponseBuilder(false, false, 1);

        builder.addPrestate(contract(CONTRACT_ID), 20L, 1L, null);
        builder.setCode(Map.of(CONTRACT_ID, new byte[] {0x60, (byte) 0x80}));
        final var response = builder.build();

        assertThat(response.getPre()).containsExactly(trace(CONTRACT_LONG_ZERO_ADDRESS, 20L, 1L, Map.of()));
        assertThat(builder.contractIds()).isEmpty();
    }

    @Test
    void addPrestateLeavesOutAccountThatWasEmpty() {
        final var builder = new PrestateResponseBuilder(false, false, 3);

        builder.addPrestate(account(ACCOUNT_ID), 0L, 0L, null);
        builder.addPrestate(account(ACCOUNT_ID + 1), 0L, 1L, null);
        // A contract has code, so it is never empty
        builder.addPrestate(contract(CONTRACT_ID), 0L, 0L, null);

        assertThat(builder.build().getPre())
                .extracting(PrestateAccountTrace::getAddress)
                .containsExactly("0x00000000000000000000000000000000000003ea", CONTRACT_LONG_ZERO_ADDRESS);
    }

    @Test
    void addPrestateReportsStorageOnlyForContracts() {
        final var builder = new PrestateResponseBuilder(true, false, 3);

        builder.addPrestate(account(ACCOUNT_ID), 10L, 0L, Map.of(SLOT_1, VALUE_1));
        builder.addPrestate(contract(CONTRACT_ID), 20L, 1L, null);
        final var response = builder.build();

        assertThat(response.getPre())
                .containsExactly(
                        trace(ACCOUNT_LONG_ZERO_ADDRESS, 10L, 0L, Map.of()),
                        contractTrace(CONTRACT_LONG_ZERO_ADDRESS, 20L, 1L, Map.of()));
        assertThat(builder.contractIds()).containsExactly(CONTRACT_ID);
    }

    @ParameterizedTest
    @MethodSource("addresses")
    void addPrestateResolvesAddress(final byte[] evmAddress, final byte[] alias, final String expectedAddress) {
        final var builder = new PrestateResponseBuilder(false, false, 1);
        final var entity = new PrestateEntity(ACCOUNT_ID, ACCOUNT, false, evmAddress, alias, 0L, 0L, 0L);

        builder.addPrestate(entity, 10L, 0L, null);

        assertThat(builder.build().getPre())
                .singleElement()
                .extracting(PrestateAccountTrace::getAddress)
                .isEqualTo(expectedAddress);
    }

    @Test
    void buildSortsTracesByAddress() {
        final var builder = new PrestateResponseBuilder(false, true, 3);
        final var first = evmAddressAccount(1001L, (byte) 0x01);
        final var second = evmAddressAccount(1002L, (byte) 0x02);
        final var third = evmAddressAccount(1003L, (byte) 0x03);

        builder.addModified(third, new Balance(1L, 2L), 0L, 0L, null, null);
        builder.addModified(first, new Balance(1L, 2L), 0L, 0L, null, null);
        builder.addCreated(second, 1L, 0L, null);
        final var response = builder.build();

        assertThat(response.getPre())
                .extracting(PrestateAccountTrace::getAddress)
                .containsExactly(address((byte) 0x01), address((byte) 0x03));
        assertThat(response.getPost())
                .extracting(PrestateAccountTrace::getAddress)
                .containsExactly(address((byte) 0x01), address((byte) 0x02), address((byte) 0x03));
    }

    @Test
    void buildWithoutDiffModeReturnsEmptyPost() {
        final var builder = new PrestateResponseBuilder(false, false, 2);

        builder.addPrestate(evmAddressAccount(1002L, (byte) 0x02), 1L, 0L, null);
        builder.addPrestate(evmAddressAccount(1001L, (byte) 0x01), 1L, 0L, null);
        final var response = builder.build();

        assertThat(response.getPre())
                .extracting(PrestateAccountTrace::getAddress)
                .containsExactly(address((byte) 0x01), address((byte) 0x02));
        assertThat(response.getPost()).isEmpty();
    }

    @Test
    void setCodeSetsBytecodeOfContractsOnly() {
        final var builder = new PrestateResponseBuilder(true, false, 4);
        final long contractWithEmptyBytecode = 4002L;
        final long contractNotLoaded = 4003L;
        builder.addPrestate(account(ACCOUNT_ID), 1L, 0L, null);
        builder.addPrestate(contract(CONTRACT_ID), 1L, 1L, null);
        builder.addPrestate(contract(contractWithEmptyBytecode), 1L, 1L, null);
        builder.addPrestate(contract(contractNotLoaded), 1L, 1L, null);

        builder.setCode(Map.of(
                ACCOUNT_ID, new byte[] {0x01},
                CONTRACT_ID, new byte[] {0x60, (byte) 0x80},
                contractWithEmptyBytecode, new byte[0]));
        final var response = builder.build();

        assertThat(builder.contractIds())
                .containsExactlyInAnyOrder(CONTRACT_ID, contractWithEmptyBytecode, contractNotLoaded);
        assertThat(response.getPre())
                .extracting(PrestateAccountTrace::getAddress, PrestateAccountTrace::getCode)
                .containsExactly(
                        tuple(ACCOUNT_LONG_ZERO_ADDRESS, null),
                        tuple(CONTRACT_LONG_ZERO_ADDRESS, "0x6080"),
                        tuple("0x0000000000000000000000000000000000000fa2", null),
                        tuple("0x0000000000000000000000000000000000000fa3", null));
    }

    private static PrestateEntity account(final long id) {
        return entity(id, ACCOUNT, null);
    }

    private static String address(final byte value) {
        return "0x" + String.format("%02x", value).repeat(20);
    }

    private static Stream<Arguments> addresses() {
        final var evmAddress = filled(20, (byte) 0x11);
        final var alias = filled(20, (byte) 0x22);
        final var publicKeyAlias = filled(33, (byte) 0x33);
        return Stream.of(
                Arguments.of(evmAddress, alias, address((byte) 0x11)),
                Arguments.of(null, alias, address((byte) 0x22)),
                Arguments.of(publicKeyAlias, publicKeyAlias, ACCOUNT_LONG_ZERO_ADDRESS),
                Arguments.of(null, null, ACCOUNT_LONG_ZERO_ADDRESS));
    }

    private static PrestateEntity contract(final long id) {
        return entity(id, CONTRACT, null);
    }

    private static PrestateAccountTrace contractTrace(
            final String address, final Long balance, final Long nonce, final Map<String, String> storage) {
        return fill(new ContractAccountTrace(), address, balance, nonce, storage);
    }

    private static PrestateEntity entity(final long id, final EntityType type, final byte[] evmAddress) {
        return new PrestateEntity(id, type, false, evmAddress, null, 0L, 0L, 0L);
    }

    private static PrestateEntity evmAddressAccount(final long id, final byte addressByte) {
        return entity(id, ACCOUNT, filled(20, addressByte));
    }

    private static PrestateAccountTrace fill(
            final PrestateAccountTrace trace,
            final String address,
            final Long balance,
            final Long nonce,
            final Map<String, String> storage) {
        trace.setAddress(address);
        trace.setBalance(balance);
        trace.setNonce(nonce);
        trace.setStorage(storage);
        return trace;
    }

    private static byte[] filled(final int length, final byte value) {
        final var bytes = new byte[length];
        Arrays.fill(bytes, value);
        return bytes;
    }

    private static PrestateAccountTrace trace(
            final String address, final Long balance, final Long nonce, final Map<String, String> storage) {
        return fill(new PrestateAccountTrace(), address, balance, nonce, storage);
    }
}
