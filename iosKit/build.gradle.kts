plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    id("org.jetbrains.compose") version "1.9.3"
}

kotlin {
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.compilerOptions.freeCompilerArgs.add("-Xoverride-konan-properties=osVersionMin.${target.konanTarget.name}=18.0")
        target.binaries.framework {
            baseName = "XNotesKit"
            isStatic = true
            binaryOption("bundleId", "com.xnotes.ipad.kit")
        }
    }
    sourceSets.iosMain.dependencies {
        implementation(project(":shared"))
        implementation(project(":nativelibs"))
        implementation(compose.foundation)
        implementation(libs.latex.base)
        implementation(libs.latex.parser)
        implementation(libs.latex.renderer)
    }
    sourceSets.commonTest.dependencies { implementation(kotlin("test")) }
}

val simulatorImportFiles by tasks.registering(Sync::class) {
    from(rootProject.file("app/src/androidTest/assets/mixed.docx"))
    from(rootProject.file("app/src/main/assets/fonts/ibm-plex-mono")) { include("regular.ttf", "bold.ttf") }
    from(rootProject.file("app/src/main/cpp/docx/fonts/LiberationSerif-Regular.ttf"))
    from(rootProject.file("app/src/test/resources/ipad-settings.json"))
    into(layout.buildDirectory.dir("bin/iosSimulatorArm64/debugTest/imports"))
}

val simulatorQueries by tasks.registering(Sync::class) {
    from(rootProject.file("app/src/main/assets/scm"))
    into(layout.buildDirectory.dir("bin/iosSimulatorArm64/debugTest/scm"))
}

tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest>().configureEach {
    dependsOn(simulatorImportFiles, simulatorQueries)
    inputs.files(simulatorImportFiles, simulatorQueries)
    standalone.set(false)
    providers.gradleProperty("iosTestDevice").orNull?.let { device.set(it) }
}
