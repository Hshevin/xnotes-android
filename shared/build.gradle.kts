plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
}

val emojiSource = layout.projectDirectory.file("src/commonMain/data/emoji.tsv")
val emojiKotlin = layout.buildDirectory.dir("generated/emoji/kotlin")
// Use the exact HTML5 name table shipped with our Android parser as build input only.
val entitySource = configurations.create("markdownEntitySource") { isTransitive = false }
dependencies { add(entitySource.name, libs.commonmark.core) }
val entityKotlin = layout.buildDirectory.dir("generated/markdown-entities/kotlin")
val generateMarkdownEntities by tasks.registering {
    inputs.files(entitySource)
    outputs.dir(entityKotlin)
    doLast {
        val target = entityKotlin.get().file("com/xnotes/core/text/MarkdownEntities.kt").asFile
        target.parentFile.mkdirs()
        val data = zipTree(entitySource.singleFile).matching {
            include("org/commonmark/internal/util/entities.txt")
        }.singleFile.readText()
        target.writeText("package com.xnotes.core.text\n\ninternal const val markdownEntities = \"\"\"" +
            data.replace("$", "${'$'}{'$'}") + "\"\"\"\n")
    }
}
val interopFixtures = layout.projectDirectory.dir("src/commonTest/fixtures/interop")
val fixtureKotlin = layout.buildDirectory.dir("generated/interop-test/kotlin")
val generateInteropFixtures by tasks.registering {
    inputs.dir(interopFixtures)
    outputs.dir(fixtureKotlin)
    doLast {
        val file = fixtureKotlin.get().file("com/xnotes/format/interop/GoldenBytes.kt").asFile
        file.parentFile.mkdirs()
        file.writeText(buildString {
            appendLine("package com.xnotes.format.interop")
            appendLine("internal val goldenHex = mapOf(")
            for (fixture in interopFixtures.asFile.listFiles()!!.filter { it.isFile && !it.isHidden }.sortedBy { it.name }) {
                val hex = fixture.readBytes().joinToString("") { "%02x".format(it) }
                appendLine("    \"${fixture.name}\" to \"$hex\",")
            }
            appendLine(")")
        })
    }
}
val generateEmojiAliases by tasks.registering {
    inputs.file(emojiSource)
    outputs.dir(emojiKotlin)
    doLast {
        val target = emojiKotlin.get().file("com/xnotes/core/text/EmojiAliases.kt").asFile
        target.parentFile.mkdirs()
        val aliases = emojiSource.asFile.readText()
        require('"' !in aliases && '$' !in aliases)
        target.writeText("package com.xnotes.core.text\n\ninternal const val emojiAliases = \"\"\"$aliases\"\"\"\n")
    }
}

kotlin {
    compilerOptions {
        optIn.addAll("kotlin.uuid.ExperimentalUuidApi", "kotlin.time.ExperimentalTime", "kotlin.concurrent.atomics.ExperimentalAtomicApi")
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
    androidTarget {
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
    iosArm64()
    iosSimulatorArm64 {
        // Simulator securityd reads entitlements from the executable's Mach-O section.
        // Give the standalone Kotlin test executable its own private keychain group.
        binaries.getTest("DEBUG").apply {
            val entitlements = project.file("src/iosTest/Keychain.entitlements")
            linkerOpts("-sectcreate", "__TEXT", "__entitlements", entitlements.absolutePath)
            linkTaskProvider.configure { inputs.file(entitlements) }
        }
    }

    sourceSets {
        commonMain { kotlin.srcDir(generateEmojiAliases) }
        iosMain { kotlin.srcDir(generateMarkdownEntities) }
        commonTest { kotlin.srcDir("src/commonTestFixtures/kotlin"); kotlin.srcDir(generateInteropFixtures) }
        commonMain.dependencies { api(libs.okio); api(libs.kotlinx.datetime) }
        iosMain.dependencies {
            implementation(project(":nativelibs"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:${libs.versions.coroutines.get()}")
        }
        commonTest.dependencies { implementation(kotlin("test")) }
        androidMain.dependencies { implementation(libs.bundles.commonmark) }
        androidUnitTest.dependencies { implementation(libs.junit); implementation(libs.json) }
    }
}

// The simulator test executable gets the same resource folder beside it as the iPad application.
val simulatorTestTemplates by tasks.registering(Sync::class) {
    from(rootProject.file("app/src/main/assets/templates"))
    include("**/*.xtemplate", "AI.md")
    into(layout.buildDirectory.dir("bin/iosSimulatorArm64/debugTest/templates"))
}

tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest>().configureEach {
    dependsOn(simulatorTestTemplates)
    inputs.files(simulatorTestTemplates)
    standalone.set(false)
    providers.gradleProperty("iosTestDevice").orNull?.let { device.set(it) }
}

android {
    namespace = "com.xnotes.shared"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig.minSdk = 26
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

