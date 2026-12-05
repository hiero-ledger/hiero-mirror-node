// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.restjava.config;

import org.hiero.mirror.restjava.dto.NetworkNodeDto;
import org.hiero.mirror.restjava.repository.NetworkNodeRowMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jdbc.repository.config.DefaultQueryMappingConfiguration;

@Configuration
class RestJavaQueryMappingConfiguration {

    // Spring Data JDBC repositories use this bean's row mappers for query methods returning these types
    @Bean
    DefaultQueryMappingConfiguration restJavaQueryMappings() {
        return new DefaultQueryMappingConfiguration()
                .registerRowMapper(NetworkNodeDto.class, new NetworkNodeRowMapper());
    }
}
