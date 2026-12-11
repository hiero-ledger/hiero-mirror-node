// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.grpc.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashSet;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.addressbook.AddressBookEntry;
import org.hiero.mirror.common.domain.addressbook.AddressBookServiceEndpoint;
import org.hiero.mirror.grpc.GrpcIntegrationTest;
import org.hiero.mirror.grpc.repository.AddressBookEntryRepository.NetworkNodeView;
import org.hiero.mirror.grpc.service.NetworkServiceImpl.ServiceEndpointRow;
import org.junit.jupiter.api.Test;

@RequiredArgsConstructor
class AddressBookEntryRepositoryTest extends GrpcIntegrationTest {

    private static final TypeReference<List<ServiceEndpointRow>> SERVICE_ENDPOINT_ROWS = new TypeReference<>() {};

    private final AddressBookEntryRepository addressBookEntryRepository;
    private final ObjectMapper objectMapper;

    @Test
    void findByConsensusTimestampAndNodeId() {
        long consensusTimestamp = 1L;
        int limit = 2;
        AddressBookEntry addressBookEntry1 = addressBookEntry(consensusTimestamp, 0L);
        AddressBookEntry addressBookEntry2 = addressBookEntry(consensusTimestamp, 1L);
        AddressBookEntry addressBookEntry3 = addressBookEntry(consensusTimestamp, 2L);
        addressBookEntry(consensusTimestamp + 1, 0L);

        assertThat(addressBookEntryRepository.findByConsensusTimestampAndNodeId(consensusTimestamp, 0L, limit))
                .as("First page has a length equal to limit")
                .usingRecursiveFieldByFieldElementComparator()
                .containsExactly(view(addressBookEntry1), view(addressBookEntry2));

        assertThat(addressBookEntryRepository.findByConsensusTimestampAndNodeId(consensusTimestamp, limit, limit))
                .as("Second page has less than limit")
                .usingRecursiveFieldByFieldElementComparator()
                .containsExactly(view(addressBookEntry3));
    }

    @Test
    void findByConsensusTimestampAndNodeIdOverridesNodeAccountId() {
        final long consensusTimestamp = 1L;
        final var withNode = addressBookEntry(consensusTimestamp, 0L);
        final var withoutNode = addressBookEntry(consensusTimestamp, 1L);
        final var accountId = domainBuilder.entityId();
        domainBuilder
                .node()
                .customize(n -> n.nodeId(withNode.getNodeId()).accountId(accountId))
                .persist();

        assertThat(addressBookEntryRepository.findByConsensusTimestampAndNodeId(consensusTimestamp, 0L, 10))
                .extracting(NetworkNodeView::nodeAccountId)
                .containsExactly(
                        accountId.getId(), withoutNode.getNodeAccountId().getId());
    }

    @Test
    void findByConsensusTimestampAndNodeIdServiceEndpoints() throws Exception {
        final long consensusTimestamp = 1L;
        domainBuilder
                .addressBookEntry()
                .customize(e -> e.consensusTimestamp(consensusTimestamp)
                        .nodeId(0L)
                        .serviceEndpoints(new HashSet<>(List.of(
                                endpoint("20.0.0.1", 50212, ""),
                                endpoint("20.0.0.1", 50211, ""),
                                endpoint("", 443, "node0.example.com"),
                                endpoint("10.0.0.1", 50211, "")))))
                .persist();
        // The endpoints of another node and of another address book are not included
        domainBuilder
                .addressBookEntry(1)
                .customize(e -> e.consensusTimestamp(consensusTimestamp).nodeId(1L))
                .persist();
        domainBuilder
                .addressBookEntry(1)
                .customize(e -> e.consensusTimestamp(consensusTimestamp + 1).nodeId(0L))
                .persist();

        final var views = addressBookEntryRepository.findByConsensusTimestampAndNodeId(consensusTimestamp, 0L, 1);

        assertThat(views).singleElement().returns(0L, NetworkNodeView::nodeId);
        assertThat(objectMapper.readValue(views.getFirst().serviceEndpointsJson(), SERVICE_ENDPOINT_ROWS))
                .containsExactlyInAnyOrder(
                        new ServiceEndpointRow("node0.example.com", "", 443),
                        new ServiceEndpointRow("", "10.0.0.1", 50211),
                        new ServiceEndpointRow("", "20.0.0.1", 50211),
                        new ServiceEndpointRow("", "20.0.0.1", 50212));
    }

    private AddressBookEntry addressBookEntry(long consensusTimestamp, long nodeId) {
        return domainBuilder
                .addressBookEntry()
                .customize(e -> e.consensusTimestamp(consensusTimestamp).nodeId(nodeId))
                .persist();
    }

    private AddressBookServiceEndpoint endpoint(String ipAddressV4, int port, String domainName) {
        return AddressBookServiceEndpoint.builder()
                .domainName(domainName)
                .ipAddressV4(ipAddressV4)
                .port(port)
                .build();
    }

    private NetworkNodeView view(AddressBookEntry entry) {
        return new NetworkNodeView(
                entry.getConsensusTimestamp(),
                entry.getDescription(),
                entry.getMemo(),
                entry.getNodeId(),
                entry.getNodeCertHash(),
                entry.getPublicKey(),
                entry.getStake(),
                entry.getNodeAccountId().getId(),
                "[]");
    }
}
