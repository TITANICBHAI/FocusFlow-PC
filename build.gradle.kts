import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm") version "2.2.21"
    // Kotlin 2.x ships the Compose compiler as this plugin (replaces the old
    // org.jetbrains.compose.compiler that Compose 1.6.1 bundled). Keep it on the SAME
    // version as the Kotlin plugin above.
    kotlin("plugin.compose") version "2.2.21"
    id("org.jetbrains.compose") version "1.9.3"
}

group = "com.focusflow"
version = providers.gradleProperty("appVersion").get()

repositories {
    google()
    mavenCentral()
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)

    implementation("org.xerial:sqlite-jdbc:3.47.1.0")
    implementation("net.java.dev.jna:jna:5.14.0")
    implementation("net.java.dev.jna:jna-platform:5.14.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")

    testImplementation(kotlin("test-junit5"))
    @OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)
    testImplementation(compose.uiTest)
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.10.2")
}

tasks.test {
    useJUnitPlatform()
    systemProperty("focusflow.app.version", project.version.toString())
    systemProperty("focusflow.test.expected-app-version", project.version.toString())
    systemProperty("focusflow.telemetry", "off")
    // Show the full exception (message, cause, suppressed) in the console and CI log. Without this a
    // failed cleanup prints only "FileSystemException at Foo.kt:43" and the locked file is invisible.
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showCauses = true
        showStackTraces = false
    }
}

compose.desktop {
    application {
        mainClass = "com.focusflow.MainKt"

        jvmArgs += listOf(
            "-Xms128m",
            "-Xmx1g",
            "-XX:+UseG1GC",
            "-XX:MaxGCPauseMillis=50",
            "-XX:SoftRefLRUPolicyMSPerMB=50",
            "-Dfile.encoding=UTF-8",
            "-Dfocusflow.app.version=${project.version}",
            "-Djava.awt.headless=false",
            "-Dskiko.renderApi=SOFTWARE"
            // 2.0.7: removed -Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.PollSelectorProvider.
            // That class does not exist in Windows JDKs (checked in the Windows JDK 19 and JDK 25
            // images: only WindowsSelectorProvider exists), so with the flag set any NIO
            // Selector / java.net.http.HttpClient use throws ServiceConfigurationError. The
            // app only uses HttpURLConnection and blocking sockets, so it never hit this.
            // The MSIX is a runFullTrust package, not an AppContainer, and Windows has no epoll.
        )

        nativeDistributions {
            targetFormats(TargetFormat.Exe, TargetFormat.Msi)

            packageName        = "FocusFlow"
            packageVersion     = project.version.toString()
            description        = "Focus & productivity app with real app blocking"
            vendor             = "TBTechs"
            copyright          = "© 2025 TBTechs"

            modules(
                "java.base",
                "java.desktop",
                "java.logging",
                "java.management",
                "java.naming",
                "java.net.http",
                "java.sql",
                // Elliptic-curve TLS (ECDHE/ECDSA). A separate module up to JDK 21 and not pulled in
                // by jlink on its own; modern HTTPS servers (e.g. the Discord webhook) need it.
                "jdk.crypto.ec",
                "jdk.unsupported"
            )

            windows {
                iconFile.set(project.file("src/main/resources/focusflow.ico"))
                menuGroup     = "FocusFlow"
                shortcut      = true
                dirChooser    = true
                perUserInstall = true
                upgradeUuid   = "B4C3F3A2-8E41-4D9A-B7C6-D1E0F2A34B56"
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Installer-level uninstall check (EXE and MSI)
//
// Windows Installer asks FocusFlow ("FocusFlow.exe --uninstall-check") before it
// removes the product, so every route to an uninstall is covered, including when
// FocusFlow is not running. The question is added by packaging/windows/main.wxs,
// which jpackage only uses when it is found in its --resource-dir. Compose Desktop
// (checked on 1.6.1) clears that directory on every run and offers no way to add to it, so these
// tasks run jpackage themselves on the app image Compose already built, with the
// same arguments Compose uses plus the resource dir, and replace Compose's installer
// files in build/compose/binaries/main/{exe,msi}.
//
// Off by default; CI turns it on with -Pfocusflow.guardedInstaller=true.
// If it is on and anything goes wrong the build fails: an installer silently built
// without the check would look protected and not be.
// ─────────────────────────────────────────────────────────────────────────────
val guardedInstaller = providers.gradleProperty("focusflow.guardedInstaller")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(false)

for ((installerFormat, taskSuffix) in listOf("msi" to "Msi", "exe" to "Exe")) {
    val guardedTask = tasks.register("packageGuarded$taskSuffix") {
        group = "distribution"
        description = "Rebuilds the $installerFormat installer with FocusFlow's pre-removal uninstall check " +
            "(requires -Pfocusflow.guardedInstaller=true)."
        onlyIf { guardedInstaller.get() }
        dependsOn("createDistributable")

        val appImage = layout.buildDirectory.dir("compose/binaries/main/app/FocusFlow")
        val workDir = layout.buildDirectory.dir("compose/guarded/$installerFormat")
        val publishDir = layout.buildDirectory.dir("compose/binaries/main/$installerFormat")
        val resourceDir = layout.projectDirectory.dir("packaging/windows")
        val iconFile = layout.projectDirectory.file("src/main/resources/focusflow.ico")
        val appVersion = project.version.toString()

        doLast {
            check(System.getProperty("os.name").startsWith("Windows")) {
                "The guarded installer can only be built on Windows."
            }
            // packaging/windows/main.wxs is a copy of the JDK 21 template. Another JDK may
            // expect a different template, so stop instead of building something subtly wrong.
            check(JavaVersion.current().majorVersion == "21") {
                "packaging/windows/main.wxs is a copy of the JDK 21 jpackage template, but Gradle is running " +
                    "on JDK ${JavaVersion.current().majorVersion}. Copy that JDK's main.wxs into " +
                    "packaging/windows/ (keeping the FocusFlow addition) and update this check."
            }
            val appImageDir = appImage.get().asFile
            check(appImageDir.isDirectory) { "App image not found at $appImageDir (run createDistributable)." }

            val outDir = workDir.get().asFile
            outDir.deleteRecursively()
            outDir.mkdirs()

            val jpackage = File(System.getProperty("java.home"), "bin/jpackage.exe")
            check(jpackage.isFile) { "jpackage.exe not found at $jpackage" }

            // Same options Compose Desktop passes for this project, plus the resource dir.
            val command = listOf(
                jpackage.absolutePath,
                "--type", installerFormat,
                "--app-image", appImageDir.absolutePath,
                "--dest", outDir.absolutePath,
                "--name", "FocusFlow",
                "--description", "Focus & productivity app with real app blocking",
                "--copyright", "© 2025 TBTechs",
                "--app-version", appVersion,
                "--vendor", "TBTechs",
                "--icon", iconFile.asFile.absolutePath,
                "--win-dir-chooser",
                "--win-per-user-install",
                "--win-shortcut",
                "--win-menu",
                "--win-menu-group", "FocusFlow",
                "--win-upgrade-uuid", "B4C3F3A2-8E41-4D9A-B7C6-D1E0F2A34B56",
                "--resource-dir", resourceDir.asFile.absolutePath
            )
            logger.lifecycle("Running: ${command.joinToString(" ")}")
            val exitCode = ProcessBuilder(command).inheritIO().start().waitFor()
            check(exitCode == 0) { "jpackage failed with exit code $exitCode" }

            val built = outDir.listFiles { file -> file.extension.equals(installerFormat, ignoreCase = true) }
                .orEmpty()
            check(built.size == 1) { "Expected exactly one .$installerFormat in $outDir but found ${built.toList()}" }

            val publish = publishDir.get().asFile
            publish.mkdirs()
            val target = File(publish, built.single().name)
            built.single().copyTo(target, overwrite = true)
            logger.lifecycle("Guarded installer written to $target")
        }
    }
    tasks.matching { it.name == "package$taskSuffix" }.configureEach { finalizedBy(guardedTask) }
}

kotlin {
    jvmToolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}
