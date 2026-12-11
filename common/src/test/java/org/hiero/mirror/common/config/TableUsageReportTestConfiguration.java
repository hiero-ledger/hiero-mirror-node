// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.config;

import org.hiero.mirror.common.filter.ApiTrackingFilter;
import org.hiero.mirror.common.tableusage.TrackingRepositoryProxyPostProcessor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.data.relational.core.mapping.RelationalMappingContext;
import org.springframework.data.repository.core.support.RepositoryFactoryBeanSupport;

@TestConfiguration(proxyBeanMethods = false)
class TableUsageReportTestConfiguration {

    // Spring Data doesn't apply RepositoryFactoryCustomizer beans on its own, so the customizer is added to each
    // repository factory bean before it initializes and creates the repository. Static so it is registered before the
    // repository factory beans are created. The mapping context is resolved lazily for the same reason.
    @Bean
    static BeanPostProcessor tableUsageRepositoryFactoryPostProcessor(
            final ObjectProvider<RelationalMappingContext> mappingContext) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessBeforeInitialization(final Object bean, final String beanName) {
                if (!(bean instanceof RepositoryFactoryBeanSupport<?, ?, ?> factoryBean)) {
                    return bean;
                }

                factoryBean.addRepositoryFactoryCustomizer(factory -> factory.addRepositoryProxyPostProcessor(
                        new TrackingRepositoryProxyPostProcessor(mappingContext.getObject())));
                return bean;
            }
        };
    }

    @Bean
    ApiTrackingFilter apiTrackingFilter() {
        return new ApiTrackingFilter();
    }
}
