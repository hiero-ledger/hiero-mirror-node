// SPDX-License-Identifier: Apache-2.0

description = "Hedera Mirror Node Common"

plugins { id("java-conventions") }

configurations.all {
    exclude(group = "io.vertx") // Unused and frequently has vulnerabilities
}

dependencies {
    val testClasses = configurations.register("testClasses")
    annotationProcessor("jakarta.persistence:jakarta.persistence-api")
    api("com.fasterxml.jackson.core:jackson-databind")
    api("com.fasterxml.jackson.dataformat:jackson-dataformat-csv")
    api("com.github.ben-manes.caffeine:caffeine")
    api("com.google.guava:guava")
    api("com.google.protobuf:protobuf-java")
    api("com.hedera.hashgraph:hedera-protobuf-java-api") { isTransitive = false }
    api("commons-codec:commons-codec")
    api("io.hypersistence:hypersistence-utils-hibernate-71")
    api("jakarta.servlet:jakarta.servlet-api")
    api("org.apache.commons:commons-lang3")
    api("org.apache.tuweni:tuweni-bytes")
    api("org.apache.tuweni:tuweni-units")
    api("org.bouncycastle:bcprov-jdk18on")
    api("org.slf4j:jcl-over-slf4j")
    api("org.springframework.boot:spring-boot-jackson2")
    api("org.springframework.boot:spring-boot-starter-data-jpa")
    api("org.springframework.boot:spring-boot-starter-micrometer-metrics")
    api("org.springframework.boot:spring-boot-starter-validation")
    compileOnly("com.hedera.hashgraph:app")
    testImplementation("jakarta.inject:jakarta.inject-api")
    testImplementation("io.micrometer:micrometer-core")
    testImplementation("org.junit.platform:junit-platform-launcher")
    testImplementation("org.springframework:spring-web")
    testImplementation("org.springframework.boot:spring-boot-starter-data-redis-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.web3j:utils")

    testClasses(sourceSets["test"].output)
}

java.sourceSets["main"].java { srcDir("build/generated/sources/annotationProcessor/java/main") }

// hapi embeds com.hederahashgraph.api.proto.java.* from the consensus-node version and
// lands ahead of hedera-protobuf-java-api. Keep the pinned API first so it is not shadowed.
tasks.withType<JavaCompile>().configureEach {
    val ordered = classpath.filter { it.name.startsWith("hedera-protobuf-java-api") }
    val rest = classpath.filter { !it.name.startsWith("hedera-protobuf-java-api") }
    classpath = ordered.plus(rest)
}
