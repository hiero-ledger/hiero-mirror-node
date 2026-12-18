// SPDX-License-Identifier: Apache-2.0

import net.ltgt.gradle.errorprone.errorprone
import org.springframework.boot.gradle.plugin.SpringBootPlugin

plugins {
    id("common-conventions")
    id("io.freefair.lombok")
    id("io.spring.dependency-management")
    id("jacoco")
    id("java-library")
    id("net.ltgt.errorprone")
    id("org.gradle.test-retry")
}

configurations.all {
    exclude(group = "com.github.jnr") // Unused and has licensing issues
    exclude(group = "com.hedera.hashgraph", module = "swirlds-cli")
    exclude(group = "com.nimbusds") // Unused and has a vulnerability
    exclude(group = "commons-logging", "commons-logging")
    exclude(group = "io.swagger.parser.v3", module = "swagger-parser-v2-converter")
    exclude(group = "org.apache.logging.log4j", module = "log4j-core")
    exclude(group = "org.apache.logging.log4j", module = "log4j-slf4j-impl")
    exclude(group = "org.apache.logging.log4j", module = "log4j-slf4j2-impl")
    exclude(group = "org.jetbrains", module = "annotations")
    exclude(group = "org.slf4j", module = "slf4j-nop")
    resolutionStrategy.eachDependency {
        if (requested.group == "com.google.guava" && requested.name == "guava") {
            useVersion("33.7.2-jre")
            because("SNYK-JAVA-COMGOOGLEGUAVA-20825054. Temporary until errorprone updated")
        }
    }
}

repositories { maven { url = uri("https://hyperledger.jfrog.io/artifactory/besu-maven/") } }

dependencyManagement { imports { mavenBom(SpringBootPlugin.BOM_COORDINATES) } }

val mockitoAgent = configurations.register("mockitoAgent")

dependencies {
    annotationProcessor(platform(project(":")))
    // Versions for errorprone don't seem to work when only specified in root build.gradle.kts
    errorprone("com.google.errorprone:error_prone_core:2.53.0")
    errorprone("com.uber.nullaway:nullaway:0.14.4")
    implementation(platform(project(":")))
    mockitoAgent("org.mockito:mockito-core") { isTransitive = false }
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

tasks.withType<JavaCompile>().configureEach {
    // Disable deprecation due to OpenAPI using deprecated Jackson2 in generated code
    // Disable serial and this-escape warnings due to errors in generated code
    // Disable rawtypes and unchecked due to Spring AOT generated configuration
    options.compilerArgs.addAll(
        listOf(
            "-parameters",
            "-Werror",
            "-Xlint:all",
            "-Xlint:-deprecation,-preview,-rawtypes,-this-escape,-unchecked",
        ),
    )
    options.encoding = "UTF-8"
    options.errorprone {
        disableAllChecks = true
        check("NullAway", net.ltgt.gradle.errorprone.CheckSeverity.ERROR)
        option("NullAway:OnlyNullMarked", "true")
        option("NullAway:CustomContractAnnotations", "org.springframework.lang.Contract")
        excludedPaths = ".*/build/generated/.*"
    }
    sourceCompatibility = "25"
    targetCompatibility = java.sourceCompatibility.toString()
}

tasks.compileJava { options.compilerArgs.add("-Xlint:-serial") }

tasks
    .withType<JavaCompile>()
    .matching { it.name == "compileAotJava" || it.name == "compileAotTestJava" }
    .configureEach {
        options.compilerArgs.remove("-Werror")
        options.compilerArgs.replaceAll { arg ->
            if (arg == "-Xlint:all") "-Xlint:all,-cast" else arg
        }
    }

tasks.javadoc { options.encoding = "UTF-8" }

tasks.withType<Test>().configureEach {
    finalizedBy(tasks.jacocoTestReport)
    jvmArgs =
        listOf(
            "-javaagent:${mockitoAgent.get().asPath}", // JDK 21+ restricts libs attaching agents
            "-XX:+EnableDynamicAgentLoading", // Allow byte buddy for Mockito
            "--enable-native-access=ALL-UNNAMED", // hedera-app 0.78+ libsecp256k1 FFM
        )
    maxHeapSize = "4096m"
    minHeapSize = "1024m"
    systemProperty("user.timezone", "UTC")
    systemProperty("spring.test.constructor.autowire.mode", "ALL")
    systemProperty("spring.main.cloud-platform", "NONE")
    useJUnitPlatform {}
    if (System.getenv().containsKey("CI")) {
        retry { maxRetries = 3 }
    }
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        html.required = true
        xml.required = true
    }
}
