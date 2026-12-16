// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.repository;

import static org.assertj.core.api.Assertions.assertThat;

import lombok.RequiredArgsConstructor;
import org.hiero.mirror.importer.ImporterIntegrationTest;
import org.junit.jupiter.api.Test;

@RequiredArgsConstructor
final class ClprMessageLookupRepositoryTest extends ImporterIntegrationTest {

    private final ClprMessageLookupRepository repository;

    @Test
    void prune() {
        domainBuilder.clprMessageLookup().persist();
        final var lookup2 = domainBuilder.clprMessageLookup().persist();
        final var lookup3 = domainBuilder.clprMessageLookup().persist();
        repository.prune(lookup2.getTimestampRange().upperEndpoint());
        assertThat(repository.findAll()).containsOnly(lookup3);
    }

    @Test
    void save() {
        final var lookup = domainBuilder.clprMessageLookup().get();
        repository.save(lookup);
        assertThat(repository.findById(lookup.getId())).get().isEqualTo(lookup);
    }
}
