// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Settings for the separate connection pool to the primary database host. Every other pool setting is inherited from
 * the main pool.
 */
@ConfigurationProperties(prefix = "hiero.mirror.web3.db.primary")
@Data
@Validated
final class PrimaryDataSourceProperties {

    /**
     * IP or hostname of the primary instance. When empty, no separate pool is created and the reads share the main pool.
     */
    @NotNull
    private String host = "";

    /**
     * Maximum number of connections in the primary pool.
     */
    @Min(1)
    private int maximumPoolSize = 5;

    /**
     * Minimum number of idle connections the primary pool keeps open.
     */
    @Min(0)
    private int minimumIdle = 1;
}
