/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

// NewPipe Extractor with fixes that are not in the official version yet. This project holds all
// classes of the official version, with those in src/main/java put in their place. The app and
// the Windows app depend on this project in place of libs.newpipe.extractor.
//
// Fixes:
// - YoutubeStreamInfoItemLockupExtractor: playlists with deleted or private videos loaded with
//   "Unable to get metadata.lockupMetadataViewModel.title.content" errors
//   (https://github.com/TeamNewPipe/NewPipe/issues/13679).
//
// The classes and the dependencies below are those of the extractor commit below. When the
// extractor version in libs.versions.toml changes, copy the classes again from that version and
// add the fixes again (or delete them if the new version has its own fix), and take the
// dependencies from its pom.

plugins {
    `java-library`
}

val patchedVersion = "87dea8c68c654025d6eeb8dea80f1c211c2f5d32"
check(libs.versions.teamnewpipe.newpipe.extractor.get() == patchedVersion) {
    "extractorPatch holds classes of NewPipe Extractor $patchedVersion, but the version in " +
        "libs.versions.toml is different. See extractorPatch/build.gradle.kts."
}

val upstreamJar: Configuration by configurations.creating {
    isTransitive = false
    isCanBeConsumed = false
}

dependencies {
    upstreamJar(libs.newpipe.extractor)
    compileOnly(libs.newpipe.extractor)

    // The dependencies of the official extractor
    api("org.jetbrains.kotlin:kotlin-stdlib:2.5.0")
    runtimeOnly(libs.newpipe.nanojson)
    runtimeOnly(libs.jsoup)
    runtimeOnly("com.google.code.findbugs:jsr305:3.0.2")
    runtimeOnly("com.google.protobuf:protobuf-javalite:4.37.0")
    runtimeOnly("org.mozilla:rhino:1.8.1")
    runtimeOnly("org.mozilla:rhino-engine:1.8.1")

    testImplementation(libs.newpipe.nanojson)
    testImplementation(libs.junit)
}

// The extractor declares nanojson and the other libraries its classes use for runtime only.
configurations.compileClasspath {
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
    }
}

tasks.compileJava {
    options.release = 17
}

val replacedClasses = fileTree("src/main/java") { include("**/*.java") }.map { file ->
    file.relativeTo(file("src/main/java")).invariantSeparatorsPath.removeSuffix(".java")
}

interface InjectedArchives {
    @get:Inject val archives: ArchiveOperations
}

// The other classes of the official extractor, added to the compiled classes of this project, so
// that both the jar and the classes that Gradle hands to other projects for compiling have them.
val upstreamClasses = tasks.register<Sync>("upstreamClasses") {
    val archives = objects.newInstance<InjectedArchives>().archives
    from(upstreamJar.elements.map { jars -> jars.map { archives.zipTree(it) } }) {
        exclude("META-INF/MANIFEST.MF")
        replacedClasses.forEach { exclude("$it.class", "$it\$*.class") }
    }
    into(layout.buildDirectory.dir("upstreamClasses"))
}

(sourceSets.main.get().output.classesDirs as ConfigurableFileCollection).from(upstreamClasses)
