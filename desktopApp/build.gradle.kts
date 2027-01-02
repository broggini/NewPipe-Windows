/*
 * SPDX-FileCopyrightText: 2025 NewPipe e.V. <https://newpipe-ev.de>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask

plugins {
    alias(libs.plugins.jetbrains.kotlin.jvm)
    alias(libs.plugins.jetbrains.kotlin.compose)
    alias(libs.plugins.jetbrains.compose.multiplatform)
    alias(libs.plugins.jetbrains.kotlinx.serialization)
    alias(libs.plugins.about.libraries)
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        optIn.addAll(
            "androidx.compose.material3.ExperimentalMaterial3Api",
            "androidx.compose.foundation.ExperimentalFoundationApi",
            "androidx.compose.foundation.layout.ExperimentalLayoutApi",
            "androidx.compose.ui.ExperimentalComposeUiApi"
        )
    }
}

dependencies {
    implementation(projects.shared)
    implementation(projects.syncCore)

    implementation(compose.desktop.currentOs)
    implementation(libs.jetbrains.compose.foundation)
    implementation(libs.jetbrains.compose.material3)
    implementation(libs.jetbrains.compose.resources)
    implementation(libs.jetbrains.compose.preview)
    implementation(libs.jetbrains.coroutines.swing)
    implementation(libs.koin.compose.viewmodel)
    implementation(libs.russhwolf.settings.core)
    implementation(libs.kotlinx.serialization.json)

    implementation(projects.extractorPatch) // NewPipe Extractor with fixes
    implementation(libs.squareup.okhttp)
    implementation(libs.squareup.okhttp.brotli)
    implementation(libs.jsoup)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.vlcj)
    implementation(libs.xerial.sqlite)
    runtimeOnly(libs.slf4j.nop)

    testImplementation(libs.kotlin.test.core)
    testImplementation(libs.junit)
    testImplementation(libs.jetbrains.compose.test.ui)
    testImplementation(libs.jetbrains.coroutines.test)
}

// The Windows app creates its database from the schema that Room exports for the Android app.
val databaseSchema = tasks.register<Copy>("databaseSchema") {
    from("../app/schemas/org.schabi.newpipe.database.AppDatabase/9.json")
    rename { "newpipe-database.json" }
    into(layout.buildDirectory.dir("generated/database"))
}
sourceSets.main {
    resources.srcDir(databaseSchema)
}

compose.desktop {
    application {
        mainClass = "net.newpipe.desktop.MainKt"
        jvmArgs += listOf("-Xmx1g", "-Dfile.encoding=UTF-8")

        buildTypes.release.proguard {
            isEnabled = false
        }

        // ./gradlew :desktopApp:createDistributable makes a folder with NewPipe.exe that needs no
        // installation. Installers would need the WiX toolkit, see gradle.properties.
        nativeDistributions {
            packageName = "NewPipe"
            packageVersion = NEWPIPE_VERSION_NAME
            description = "NewPipe for Windows"
            modules(
                "java.naming",
                "java.prefs",
                "java.sql",
                "jdk.crypto.ec",
                "jdk.httpserver",
                "jdk.unsupported"
            )
            windows {
                iconFile = file("src/main/resources/newpipe.ico")
            }
        }
    }
}

// SyncTest starts the sync server (Node.js) from syncServer
tasks.withType<Test>().configureEach {
    systemProperty("syncServer.main", rootProject.file("syncServer/src/main.mjs").absolutePath)
}

// The plugin wants to know where the WiX toolkit is even if it is not going to use it
tasks.withType<AbstractJPackageTask>().configureEach {
    wixToolsetDir = layout.projectDirectory.dir("src/main/resources")
}

aboutLibraries {
    export {
        outputFile = file("../shared/src/jvmMain/resources/aboutlibraries.json")
        prettyPrint = true
        excludeFields.addAll("organization", "scm", "funding")
    }
}

// ./gradlew :desktopApp:checkPlayback --args="URL[,HEIGHT[,START_SECONDS]] ..."
tasks.register<JavaExec>("checkPlayback") {
    group = "verification"
    description = "Plays a few seconds of the given videos to check extractor, proxy and VLC"
    mainClass = "net.newpipe.desktop.manual.PlaybackCheckKt"
    classpath = sourceSets.test.get().runtimeClasspath
}

// ./gradlew :desktopApp:checkFallback --args="URL ..."
tasks.register<JavaExec>("checkFallback") {
    group = "verification"
    description = "Plays the given videos with yt-dlp and downloads their sound without it"
    mainClass = "net.newpipe.desktop.manual.FallbackCheckKt"
    classpath = sourceSets.test.get().runtimeClasspath
}

// ./gradlew :desktopApp:checkInterface --args="FOLDER [WIDTHxHEIGHT [STEP ...]]"
tasks.register<JavaExec>("checkInterface") {
    group = "verification"
    description = "Walks through the app without a window and saves screenshots in the given folder"
    mainClass = "net.newpipe.desktop.manual.InterfaceCheckKt"
    classpath = sourceSets.test.get().runtimeClasspath
}
