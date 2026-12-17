/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

// Plain JVM library on purpose: the Android app, the Windows app and the sync server all use it.
plugins {
    alias(libs.plugins.jetbrains.kotlin.jvm)
    alias(libs.plugins.jetbrains.kotlinx.serialization)
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    api(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test.core)
    testImplementation(libs.junit)
    testImplementation(libs.jetbrains.coroutines.test)
}
