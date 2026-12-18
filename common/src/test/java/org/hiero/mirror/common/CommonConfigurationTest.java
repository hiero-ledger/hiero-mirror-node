// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common;

import static org.assertj.core.api.Assertions.assertThat;

import javax.sql.DataSource;
import org.hiero.mirror.common.converter.EntityIdToLongConverter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.data.convert.ReadingConverter;
import org.springframework.data.convert.WritingConverter;

final class CommonConfigurationTest {

    /**
     * Guards the hand-maintained list in userConverters(): Spring Data JDBC applies only the converters registered
     * there, so a new converter class must be added to it. The converters aren't scanned as beans because Spring Boot
     * would also register every converter bean for web request binding.
     */
    @Test
    void registersEveryJdbcConverter() {
        final var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(ReadingConverter.class));
        scanner.addIncludeFilter(new AnnotationTypeFilter(WritingConverter.class));
        final var converters = scanner.findCandidateComponents(EntityIdToLongConverter.class.getPackageName()).stream()
                .map(BeanDefinition::getBeanClassName)
                .toList();

        final var configuration =
                new CommonConfiguration(new StaticListableBeanFactory().getBeanProvider(DataSource.class));
        final var registered = configuration.userConverters().stream()
                .map(converter -> converter.getClass().getName())
                .toList();

        assertThat(converters).isNotEmpty();
        assertThat(registered).containsExactlyInAnyOrderElementsOf(converters);
    }
}
