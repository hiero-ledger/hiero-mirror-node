// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.common.config;

import static org.hiero.mirror.common.util.RuntimeHintsHelper.CONSTRUCTORS_AND_FIELDS;
import static org.hiero.mirror.common.util.RuntimeHintsHelper.CONSTRUCTORS_ONLY;
import static org.hiero.mirror.common.util.RuntimeHintsHelper.METHODS_ONLY;
import static org.hiero.mirror.common.util.RuntimeHintsHelper.UNSAFE_ALLOCATED;
import static org.hiero.mirror.common.util.RuntimeHintsHelper.registerPackage;
import static org.hiero.mirror.common.util.RuntimeHintsHelper.registerReflectionType;
import static org.hiero.mirror.common.util.RuntimeHintsHelper.registerReflectionTypes;

import com.github.benmanes.caffeine.cache.AsyncCacheLoader;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import org.hibernate.validator.internal.util.logging.Log_$logger;
import org.hibernate.validator.internal.util.logging.Messages_$bundle;
import org.hiero.mirror.common.util.SpelHelper;
import org.springframework.aot.hint.ExecutableMode;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;
import org.springframework.util.ClassUtils;

public class CommonRuntimeHints implements RuntimeHintsRegistrar {
    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        // Caffeine loads generated cache implementations via reflection
        if (ClassUtils.isPresent("com.github.benmanes.caffeine.cache.Caffeine", classLoader)) {
            registerCache(hints, "SIA");
            registerCache(hints, "SSMS");
            registerCache(hints, "SSMSA");
            registerCache(hints, "SSMW");
            registerCache(hints, "SSMWW");
            registerCache(hints, "SSR");
            registerCache(hints, "SSSMA");
            registerCache(hints, "SSSMSA");
            registerCache(hints, "SSSW");
            registerNode(hints, "PDA");
            registerNode(hints, "PSAMS");
            registerNode(hints, "PSMS");
            registerNode(hints, "PSMW");
            registerNode(hints, "PSR");
            registerNode(hints, "PSWMW");
        }

        // Hibernate Validator
        registerReflectionTypes(hints, CONSTRUCTORS_ONLY, Log_$logger.class);
        registerReflectionTypes(hints, CONSTRUCTORS_AND_FIELDS, Messages_$bundle.class);
        registerPackage(hints, classLoader, "org.hibernate.validator.internal.constraintvalidators", CONSTRUCTORS_ONLY);

        // For ReconciliationJob.timestampStart use as an ID in Hibernate
        registerReflectionType(hints, Instant[].class, UNSAFE_ALLOCATED);
        registerReflectionType(hints, SpelHelper.class.getName(), METHODS_ONLY);

        // StatementInterceptingDataSource wraps connections and plain statements in JDK dynamic proxies
        hints.proxies().registerJdkProxy(Connection.class);
        hints.proxies().registerJdkProxy(Statement.class);
    }

    private void registerCache(RuntimeHints hints, String className) {
        final var types = List.of(
                TypeReference.of(Caffeine.class),
                TypeReference.of(AsyncCacheLoader.class),
                TypeReference.of("boolean"));

        hints.reflection()
                .registerType(
                        TypeReference.of("com.github.benmanes.caffeine.cache." + className),
                        b -> b.withConstructor(types, ExecutableMode.INVOKE).withField("FACTORY"));
    }

    private void registerNode(RuntimeHints hints, String className) {
        hints.reflection()
                .registerType(
                        TypeReference.of("com.github.benmanes.caffeine.cache." + className),
                        b -> b.withConstructor(List.of(), ExecutableMode.INVOKE));
    }
}
