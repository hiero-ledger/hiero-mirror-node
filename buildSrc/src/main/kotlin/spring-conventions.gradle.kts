// SPDX-License-Identifier: Apache-2.0

import org.springframework.boot.gradle.tasks.aot.ProcessAot
import org.springframework.boot.gradle.tasks.run.BootRun

plugins {
    id("com.gorylenko.gradle-git-properties")
    id("docker-conventions")
    id("java-conventions")
    id("org.cyclonedx.bom")
    id("org.springframework.boot")
}

if (project.name != "graphql") {
    apply(plugin = "org.graalvm.buildtools.native")
    // This slows down tests too much to keep enabled
    tasks.named("processTestAot") { enabled = false }
}

// Spring Data AOT walks persistent types with ReflectionUtils; JDK internals (Throwable.backtrace,
// FilterInputStream.in, Reference.referent, etc.) require explicit opens on Java 16+ when
// third-party types subclass JDK classes (protobuf).
tasks.withType<ProcessAot>().configureEach {
    jvmArgs(
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.base/java.lang.ref=ALL-UNNAMED",
        "--add-opens=java.base/java.io=ALL-UNNAMED",
    )

    // Disable the bytecode property accessors Spring Data 4 generates (Entity__Accessor classes),
    // so it gets and sets fields through reflection. With them, importer native image ingestion
    // had higher and spikier batch latency than before the move from JPA. They also hit a GraalVM
    // bug (oracle/graal#12596 / GR-71699) that's fixed in the pinned svm version, but the flag
    // stays for ingestion performance. Measure ingestion with and without it before removing it.
    jvmArgs("-Dspring.aot.data.accessors.enabled=false")
}

gitProperties { dotGitDirectory = rootDir.resolve(".git") }

springBoot {
    // Creates META-INF/build-info.properties for Spring Boot Actuator
    buildInfo { excludes = listOf("time") }
}

tasks.named("dockerBuild") { dependsOn(tasks.bootJar) }

tasks.register("run") {
    dependsOn(tasks.bootRun)
    group = "application"
}

val imagePlatform = project.property("imagePlatform") as String
val platform = imagePlatform.ifBlank { null }

tasks.bootBuildImage {
    // Use digests for deterministic builds.
    val builderImageDigest =
        "sha256:95d7796cc9358e6bd57cea9e837ea5d0e710bdfd7fb83b8ef3eae639395e7971" // 0.1.78
    val nativeImageDigest =
        "sha256:78ad53d260de9704480768a43d82b37203ed48b833aab584396369bd0974bf15" // 14.16.1
    val runImageDigest =
        "sha256:5283c2e1a03c1b133b056c91cae6d36bf7a0030867836ebb279d4daa97615dae" // 0.0.60
    val syftDigest =
        "sha256:409719ab1b40d1bebba334ab40a7aabf2be4ad10c93d3ac20b16fce79193f9ed" // 2.44.4

    val env = System.getenv()
    val repo = env.getOrDefault("GITHUB_REPOSITORY", "hiero-ledger/hiero-mirror-node")
    val image = "ghcr.io/${repo}/${project.name}"

    builder = "paketobuildpacks/ubuntu-resolute-builder@${builderImageDigest}"
    // Listed first so detection keeps 2.43.2 and skips the broken copy inside the composite.
    buildpacks =
        listOf(
            "paketobuildpacks/syft@${syftDigest}",
            "paketobuildpacks/java-native-image@${nativeImageDigest}",
        )
    runImage = "paketobuildpacks/ubuntu-resolute-run-tiny@${runImageDigest}"

    docker {
        imageName = image
        imagePlatform = platform
        publishRegistry {
            password = env.getOrDefault("GITHUB_TOKEN", "")
            username = env.getOrDefault("GITHUB_ACTOR", "")
        }
        tags = listOf("${image}:${project.version}")
    }

    val extraBuildArgs =
        listOf(
            "--enable-compression",
            "-H:NativeLinkerOption=-s",
            "-H:+SharedArenaSupport", // For Netty used via AWS SDK
            "-H:+StripDebugInfo",
            "-H:+UnlockExperimentalVMOptions",
            "-O3",
            "-J-Xmx10g", // Try to prevent CI runner's OOM crashes.
        )
    val nativeImageBuildArgs = extraBuildArgs.filter { it.isNotBlank() }.joinToString(" ")

    environment =
        mapOf(
            "BP_JVM_JLINK_ENABLED" to "true",
            "BP_NATIVE_IMAGE_BUILD_ARGUMENTS" to nativeImageBuildArgs,
            "BP_OCI_AUTHORS" to "mirrornode@hedera.com",
            "BP_OCI_DESCRIPTION" to (project.description ?: ""),
            "BP_OCI_LICENSES" to "Apache-2.0",
            "BP_OCI_REF_NAME" to env.getOrDefault("GITHUB_REF_NAME", "main"),
            "BP_OCI_REVISION" to env.getOrDefault("GITHUB_SHA", ""),
            "BP_OCI_SOURCE" to "https://github.com/${repo}",
            "BP_OCI_VENDOR" to "Hiero",
        )
}

// Task must be run with GraalVM
tasks.register<BootRun>("bootRunWithNativeAgent") {
    val bootRun = tasks.named<BootRun>("bootRun").get()

    args = bootRun.args
    classpath = bootRun.classpath
    description = "Run the Spring Boot app with the GraalVM Native Image tracing agent"
    environment.putAll(bootRun.environment)
    group = "application"
    jvmArgs =
        bootRun.jvmArgs +
            listOf(
                "-agentlib:native-image-agent=config-output-dir=${project.projectDir}/src/main/resources/META-INF/native-image/org.hiero.mirror/${project.name}",
            )
    mainClass.set(bootRun.mainClass)
    systemProperties.putAll(bootRun.systemProperties)
    workingDir = bootRun.workingDir
}
