/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

plugins {
    alias(libs.plugins.jetbrains.kotlin.jvm)
    application
}

kotlin {
    jvmToolchain(21)
}

application {
    applicationName = "newpipe-sync-server"
    mainClass = "net.newpipe.sync.server.MainKt"
}

dependencies {
    implementation(projects.syncCore)
    implementation(libs.xerial.sqlite)
    runtimeOnly(libs.slf4j.nop)

    testImplementation(libs.kotlin.test.core)
    testImplementation(libs.junit)
}
