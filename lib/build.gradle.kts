@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RelativePath
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.tasks.Jar
import java.io.File

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKmpLibrary)
    `maven-publish`
}

val compileSdkLevels = libs.versions.compileSdk.get().split('.').map(String::toInt)
val minSdkLevel = libs.versions.minSdk.get().toInt()

val trampolineKotlinc = configurations.create("trampolineKotlinc") { isCanBeConsumed = false }
val trampolineCompileOnly = configurations.create("trampolineCompileOnly") { isCanBeConsumed = false }

kotlin {
    explicitApi()
    jvmToolchain(21)

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    jvm()

    android {
        namespace = "dev.brahmkshatriya.linkopener"
        compileSdk {
            version = release(compileSdkLevels[0]) { minorApiLevel = compileSdkLevels[1] }
        }
        minSdk = minSdkLevel
        androidResources.enable = true
        withHostTest {}
    }

    linuxX64()
    linuxArm64()
    mingwX64()
    macosArm64()
    iosArm64()
    iosSimulatorArm64()
    wasmJs { browser() }

    sourceSets {
        commonMain.dependencies {
            api(libs.kotlinx.coroutines.core)
        }

        androidMain.dependencies {
            api(libs.kotlinx.coroutines.android)
            implementation(libs.androidx.core.ktx)
        }

        val commonTest = commonTest.get().apply {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
            }
        }

        val desktopNativeMain = create("desktopNativeMain") {
            dependsOn(commonMain.get())
        }
        val linuxMain = create("linuxMain") {
            dependsOn(desktopNativeMain)
        }
        linuxX64Main { dependsOn(linuxMain) }
        linuxArm64Main { dependsOn(linuxMain) }

        val macosMain = create("macosMain") {
            dependsOn(desktopNativeMain)
        }
        macosArm64Main { dependsOn(macosMain) }

        mingwX64Main { dependsOn(desktopNativeMain) }

        val iosMain = create("iosMain") {
            dependsOn(commonMain.get())
        }
        iosArm64Main { dependsOn(iosMain) }
        iosSimulatorArm64Main { dependsOn(iosMain) }

        named("androidHostTest") {
            dependsOn(commonTest)
            dependencies {
                implementation(libs.kotlin.test.junit)
                implementation(libs.junit)
            }
        }
        jvmTest { dependsOn(commonTest) }
        linuxX64Test { dependsOn(commonTest) }
        linuxArm64Test { dependsOn(commonTest) }
        mingwX64Test { dependsOn(commonTest) }
        macosArm64Test { dependsOn(commonTest) }
        iosArm64Test { dependsOn(commonTest) }
        iosSimulatorArm64Test { dependsOn(commonTest) }
        wasmJsTest { dependsOn(commonTest) }
    }
}

dependencies {
    trampolineKotlinc(libs.kotlin.compiler.embeddable)
    trampolineCompileOnly(libs.kotlin.stdlib)
}

extensions.configure<KotlinMultiplatformAndroidComponentsExtension>("androidComponents") {
    val trampolineSources = layout.projectDirectory.dir("src/trampoline/kotlin")
    val sdkDir = sdkComponents.sdkDirectory
    val bootClasspath = sdkComponents.bootClasspath

    onVariants { variant ->
        val compileDex = tasks.register<CompileTrampolineDexTask>(
            "compileAndroidTrampolineDex",
        ) {
            description = "Compiles the zero-stdlib Link Opener trampoline DEX bundled into Android AAR assets."
            sourceDir.set(trampolineSources)
            minSdk.set(minSdkLevel)
            sdkDirectory.set(sdkDir)
            androidBootClasspath.from(bootClasspath)
            kotlincClasspath.from(trampolineKotlinc)
            compileOnlyClasspath.from(trampolineCompileOnly)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(
            compileDex,
            CompileTrampolineDexTask::assetsOutDir,
        )

        tasks.withType<Test>().configureEach {
            if (name.contains("AndroidHostTest", ignoreCase = true)) {
                dependsOn(compileDex)
                val dexFile = compileDex.flatMap { it.assetsOutDir.file("link-opener/classes.dex") }
                inputs.file(dexFile)
                doFirst {
                    systemProperty("linkopener.trampoline.dex", dexFile.get().asFile.absolutePath)
                    systemProperty("linkopener.android.sdk", sdkDir.get().asFile.absolutePath)
                }
            }
        }
    }
}

val javadocJar = tasks.register<Jar>("javadocJar") {
    description = "Packages README.md as a javadoc JAR for Maven publishing."
    archiveClassifier.set("javadoc")
    from(rootProject.file("README.md"))
}

tasks.withType<Jar>().configureEach {
    if (name == "sourcesJar" || name.endsWith("SourcesJar")) {
        includeEmptyDirs = false
        eachFile {
            if (name.endsWith(".kt")) {
                val regex = Regex("""^package\s+([A-Za-z_][A-Za-z0-9_.]*)""")
                val pkg = file.useLines { lines ->
                    lines.map(String::trim)
                        .firstNotNullOfOrNull { regex.find(it)?.groupValues?.get(1) }
                }
                if (!pkg.isNullOrBlank()) {
                    val sourceSetPrefix = relativePath.segments.firstOrNull()
                    val pkgSegments = pkg.split('.').toTypedArray()
                    relativePath = if (sourceSetPrefix != null && relativePath.segments.size >= 2) {
                        RelativePath(true, sourceSetPrefix, *pkgSegments, name)
                    } else {
                        RelativePath(true, *pkgSegments, name)
                    }
                }
            }
        }
    }
}

publishing.publications.withType<MavenPublication>().configureEach {
    artifact(javadocJar)
    pom {
        name.set("Link Opener")
        description.set("Cross-platform dynamic URL & custom-scheme link-opener registration library for Android and Desktop")
        url.set("https://github.com/brahmkshatriya/link-opener")
        inceptionYear.set("2026")
        licenses {
            license {
                name.set("The Apache Software License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("brahmkshatriya")
                name.set("Brahm Kshatriya")
                url.set("https://github.com/brahmkshatriya")
            }
        }
        scm {
            url.set("https://github.com/brahmkshatriya/link-opener")
            connection.set("scm:git:https://github.com/brahmkshatriya/link-opener.git")
            developerConnection.set("scm:git:ssh://git@github.com/brahmkshatriya/link-opener.git")
        }
    }
}

abstract class CompileTrampolineDexTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDir: DirectoryProperty

    @get:Input
    abstract val minSdk: Property<Int>

    @get:Internal
    abstract val sdkDirectory: DirectoryProperty

    @get:Classpath
    abstract val androidBootClasspath: ConfigurableFileCollection

    @get:Classpath
    abstract val kotlincClasspath: ConfigurableFileCollection

    @get:Classpath
    abstract val compileOnlyClasspath: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val assetsOutDir: DirectoryProperty

    @TaskAction
    fun compile() {
        val androidJar = resolveAndroidJar()
        val d8Executable = resolveD8Executable()
        val kotlinSources = collectKotlinSources()
        val classesDir = recreateDirectory(temporaryDir.resolve("classes"))
        val dexOutputDir = recreateDirectory(assetsOutDir.get().asFile.resolve("link-opener"))

        compileKotlin(kotlinSources, androidJar, classesDir)
        compileDex(classesDir, androidJar, d8Executable, dexOutputDir)
    }

    private fun resolveAndroidJar(): File =
        androidBootClasspath.files.firstOrNull { it.isFile && it.name == "android.jar" }
            ?: androidBootClasspath.files.firstOrNull(File::isFile)
            ?: error("Android bootClasspath does not contain android.jar")

    private fun resolveD8Executable(): File {
        val d8Name = if (isWindowsHost()) "d8.bat" else "d8"
        val buildToolsRoot = sdkDirectory.get().asFile.resolve("build-tools")
        return buildToolsRoot.listFiles()
            .orEmpty()
            .filter { it.isDirectory && it.resolve(d8Name).isFile }
            .maxWithOrNull(compareBy { it.name.toVersionParts() })
            ?.resolve(d8Name)
            ?: error("No build-tools directory containing $d8Name found in $buildToolsRoot")
    }

    private fun collectKotlinSources(): List<String> =
        sourceDir.asFileTree
            .matching { include("**/*.kt") }
            .files
            .map(File::getAbsolutePath)
            .sorted()
            .also { require(it.isNotEmpty()) { "Missing Kotlin sources in ${sourceDir.get()}" } }

    private fun compileKotlin(sources: List<String>, androidJar: File, classesDir: File) {
        val compileClasspath = buildList {
            add(androidJar.absolutePath)
            compileOnlyClasspath.files.mapTo(this, File::getAbsolutePath)
        }.joinToString(File.pathSeparator)

        runTool(
            label = "kotlinc",
            command = listOf(
                javaExecutable().absolutePath,
                "-cp", kotlincClasspath.asPath,
                "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                "-no-stdlib",
                "-no-reflect",
                "-jvm-target", "11",
                "-Xno-param-assertions",
                "-Xno-call-assertions",
                "-Xno-receiver-assertions",
                "-classpath", compileClasspath,
                "-d", classesDir.absolutePath,
            ) + sources,
        )
    }

    private fun compileDex(
        classesDir: File,
        androidJar: File,
        d8Executable: File,
        dexOutputDir: File,
    ) {
        val classFiles = classesDir.walkTopDown()
            .filter { it.isFile && it.extension == "class" }
            .map(File::getAbsolutePath)
            .sorted()
            .toList()
        require(classFiles.isNotEmpty()) { "kotlinc produced no .class files in $classesDir" }

        runTool(
            label = "d8",
            command = listOf(
                d8Executable.absolutePath,
                "--release",
                "--min-api", minSdk.get().toString(),
                "--lib", androidJar.absolutePath,
                "--output", dexOutputDir.absolutePath,
            ) + classFiles,
        )
    }

    private fun runTool(label: String, command: List<String>) {
        val javaHome = File(System.getProperty("java.home")).absolutePath
        val javaBinDir = File(javaHome, "bin").absolutePath
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .apply {
                environment()["JAVA_HOME"] = javaHome
                val existingPath = environment()["PATH"].orEmpty()
                environment()["PATH"] =
                    if (existingPath.isEmpty()) javaBinDir else "$javaBinDir${File.pathSeparator}$existingPath"
            }
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val exitCode = process.waitFor()
        check(exitCode == 0) { "$label failed (exit=$exitCode):\n$output" }
    }

    private fun isWindowsHost(): Boolean =
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    private fun javaExecutable(): File =
        File(System.getProperty("java.home"), if (isWindowsHost()) "bin/java.exe" else "bin/java")

    private fun recreateDirectory(dir: File): File = dir.apply {
        deleteRecursively()
        mkdirs()
    }

    private fun String.toVersionParts(): ComparableVersion =
        ComparableVersion(split('.', '-').map { it.toIntOrNull() ?: Int.MIN_VALUE })

    private class ComparableVersion(private val parts: List<Int>) : Comparable<ComparableVersion> {
        override fun compareTo(other: ComparableVersion): Int {
            val maxLen = maxOf(parts.size, other.parts.size)
            for (i in 0..<maxLen) {
                val diff = parts.getOrElse(i) { 0 }.compareTo(other.parts.getOrElse(i) { 0 })
                if (diff != 0) return diff
            }
            return 0
        }
    }
}
