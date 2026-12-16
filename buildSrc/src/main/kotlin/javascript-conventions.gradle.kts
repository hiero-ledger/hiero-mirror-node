// SPDX-License-Identifier: Apache-2.0

import com.github.gradle.node.npm.task.NpmTask
import org.gradle.internal.io.NullOutputStream

plugins {
    id("com.github.node-gradle.node")
    id("common-conventions")
    id("jacoco")
}

node {
    download = true
    npmVersion = rootProject.extra["npmVersion"] as String
    version = rootProject.extra["nodeJsVersion"] as String
}

tasks.register("clean") { layout.buildDirectory.asFile.get().deleteRecursively() }

tasks.register<NpmTask>("run") {
    dependsOn(tasks.npmInstall)
    args = listOf("start")
    group = "application"
}

val test =
    tasks.register<NpmTask>("test") {
        dependsOn(tasks.npmInstall)
        args = listOf("test")
        val disableLogs = gradle.startParameter.logLevel >= LogLevel.LIFECYCLE
        execOverrides {
            if (disableLogs) {
                standardOutput = NullOutputStream.INSTANCE
            }
        }
    }

tasks.register<NpmTask>("build") {
    dependsOn(tasks.npmInstall, test)
    args = listOf("run", "build")
}

tasks.dependencyCheckAggregate { dependsOn(tasks.npmInstall) }

tasks.dependencyCheckAnalyze { dependsOn(tasks.npmInstall) }
