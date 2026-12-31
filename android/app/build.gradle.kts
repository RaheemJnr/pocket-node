import java.util.zip.CRC32

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt.android)
    alias(libs.plugins.ksp)
}

// Test sharding for CI: -PtestShardIndex=i -PtestShardCount=n runs only the test classes whose
// stable hash falls in shard i. Absent = no sharding. Inner classes (Foo$Bar) hash with Foo.
// The salt was picked so the 4 CI shards carry similar load (a few classes with real-cost Argon2
// tests dominate); change it only to rebalance, any value still covers every class exactly once.
val TEST_SHARD_SALT = 142
fun testShardOf(classFilePath: String, shardCount: Int): Int {
    val topLevel = classFilePath.removeSuffix(".class").substringBefore('$')
    val crc = CRC32().apply { update("$TEST_SHARD_SALT:$topLevel".toByteArray(Charsets.UTF_8)) }
    return (crc.value % shardCount).toInt()
}
val testShardCount = (project.findProperty("testShardCount") as String?)?.toInt()
val testShardIndex = (project.findProperty("testShardIndex") as String?)?.toInt()
require((testShardCount == null) == (testShardIndex == null)) {
    "Set both testShardIndex and testShardCount, or neither"
}
if (testShardCount != null && testShardIndex != null) {
    require(testShardCount >= 1 && testShardIndex in 0 until testShardCount) {
        "testShardIndex must be in 0 until testShardCount"
    }
}

android {
    namespace = "com.rjnr.pocketnode"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.rjnr.pocketnode"
        minSdk = 26
        targetSdk = 36
        versionCode = 37
        versionName = "1.8.14"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // GitHub Releases API URL for auto-update. Sourced from BuildConfig so
        // the canonical repo identity is reviewed alongside versionCode/
        // versionName at release time, not buried in a Kotlin constant. v1.5.0
        // + v1.5.1 shipped with a stale fork URL, this guard makes that class
        // of regression visible in build.gradle.kts diffs and pairs with a
        // unit test that asserts the URL shape (#142B).
        buildConfigField(
            "String",
            "RELEASES_API_URL",
            "\"https://api.github.com/repos/RaheemJnr/pocket-node/releases/latest\""
        )

        // Short git SHA injected at build time so debug APKs can be traced
        // back to the exact commit they were built from. Surfaced in the
        // Settings → Version row as part of the [DEBUG • abc1234] pill.
        // Falls back to "unknown" on shallow clones or when git is absent.
        val gitSha = runCatching {
            providers.exec {
                commandLine("git", "rev-parse", "--short", "HEAD")
            }.standardOutput.asText.get().trim()
        }.getOrDefault("unknown")
        buildConfigField("String", "GIT_SHA", "\"$gitSha\"")

        // SHA-256 of the release signing certificate, sourced from the
        // RELEASE_CERT_SHA256 env var. UpdateDownloader compares this
        // against the downloaded APK's signing cert before launching
        // PackageInstaller (#293). Empty string disables the check , 
        // acceptable for debug builds; release builds with an empty
        // value will surface the missing cert at install time but the
        // gate is enforced strictly only when the constant is non-empty.
        val releaseCertSha256 = System.getenv("RELEASE_CERT_SHA256") ?: ""
        buildConfigField("String", "RELEASE_CERT_SHA256", "\"$releaseCertSha256\"")

        // Gates the in-app updater (GitHub Releases -> download -> PackageInstaller).
        // Default true for GitHub-distributed debug/release builds. The `playRelease`
        // build type overrides this to false: Google Play forbids apps self-installing
        // APKs, so the Play AAB compiles out the updater UI and strips
        // REQUEST_INSTALL_PACKAGES (src/playRelease/AndroidManifest.xml).
        buildConfigField("boolean", "UPDATER_ENABLED", "true")

        // Gates the background-sync foreground service (dataSync FGS). Default
        // true for GitHub-distributed debug/release builds. The `playRelease`
        // build type overrides this to false: Google Play's foreground-service
        // policy rejected the dataSync justification, so the Play AAB never
        // starts the FGS (sync stays foreground-first; a WorkManager catch-up
        // worker is tracked in #337) and strips the FOREGROUND_SERVICE
        // permissions (src/playRelease/AndroidManifest.xml).
        buildConfigField("boolean", "BG_FGS_ENABLED", "true")

        // Only include ARM ABIs, x86_64 is emulator-only and adds ~29 MB.
        // CI's upgrade-smoke harness opts in via BUILD_X86_64=1 (matched in
        // external/ckb-light-client/build-android-jni.sh).
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            if (System.getenv("BUILD_X86_64") == "1") {
                abiFilters += "x86_64"
            }
        }

    }

    // Pure upgrade-route polling is exercised by host tests and the device harness.
    sourceSets.getByName("test").java.srcDir("src/upgradeTestShared/java")
    sourceSets.getByName("androidTest").java.srcDir("src/upgradeTestShared/java")

    testOptions {
        // Robolectric needs the merged app resources so code under test can resolve R.string.
        unitTests.isIncludeAndroidResources = true
        unitTests.all { test ->
            // Recycle Robolectric workers before accumulated sandbox state exhausts the
            // default heap during real-cost Argon2 tests. Each worker keeps its own default
            // heap, so run a few workers side by side (half the cores) instead of one.
            test.forkEvery = 25L
            if (testShardCount != null && testShardIndex != null) {
                // The exclude closure is not a task input, so record the shard for up-to-date checks.
                test.inputs.property("testShard", "$testShardIndex/$testShardCount")
                test.exclude { element ->
                    !element.isDirectory && testShardOf(element.path, testShardCount) != testShardIndex
                }
            }
            // Merged app resources raise each Robolectric sandbox's footprint; the default
            // test heap ran out in a full run (WalletImportOperationsTest).
            test.maxHeapSize = "2g"
            // Locally capped at 2: each fork carries the 2g heap above, and a full local run also has the
            // shared test pool, the Gradle daemon and the Kotlin daemon on the same machine. CI runs on a
            // dedicated 4 vCPU / 16 GB runner, where 4 forks x 2g heap fit, so it uses up to 4.
            test.maxParallelForks = if (System.getenv("CI") == "true") {
                Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            } else {
                (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 2)
            }
            // The JIT compiler (C2) has crashed a test worker now and then
            // (SIGSEGV in Node::uncast). The JVM writes its crash report and
            // compiler replay file to the working directory by default, which
            // is lost when a throwaway checkout is deleted. Keep them in the
            // Gradle user home so the method being compiled can be found. CI
            // uploads this folder when a run fails.
            val jvmCrashDir = gradle.gradleUserHomeDir.resolve("pocket-node-jvm-crashes")
            // MockK uses ByteBuddy. On JDK 21+ self-attach is restricted (JEP 451)
            // and once one MockK test runs in a fork the second one fails with
            // "Could not initialize class io.mockk.impl.JvmMockKGateway".
            // The robust fix is to preload byte-buddy-agent as a -javaagent
            // instead of relying on dynamic attach.
            test.doFirst {
                // The JVM does not create missing folders for these files.
                jvmCrashDir.mkdirs()
                // A process id can repeat across runs and the JVM overwrites a
                // report with the same name, so prefix each run's files with its
                // start time. Added here, not at configuration, so the changing
                // name is not a task input and test results still cache.
                val run = System.currentTimeMillis()
                test.jvmArgs(
                    "-XX:ErrorFile=$jvmCrashDir/hs_err_${run}_pid%p.log",
                    "-XX:ReplayDataFile=$jvmCrashDir/replay_${run}_pid%p.log",
                )
                val agentJar = configurations["byteBuddyAgent"]
                    .resolvedConfiguration.resolvedArtifacts
                    .map { it.file }
                    .firstOrNull { it.name.startsWith("byte-buddy-agent") }
                if (agentJar != null) {
                    test.jvmArgs("-javaagent:${agentJar.absolutePath}")
                }
            }
        }
    }

    // -PunsignedRelease=true builds an UNSIGNED release APK. Used by the split
    // release workflow (F4 follow-up): the native + APK build runs in a
    // no-secrets job, and a separate minimal job signs the artifact with
    // apksigner. Keeps the untrusted Cargo/Gradle build out of the process that
    // holds the keystore. Default false preserves the fail-closed behavior for
    // every normal `assembleRelease`.
    val unsignedRelease = (project.findProperty("unsignedRelease") as String?)?.toBoolean() ?: false

    signingConfigs {
        // Override AGP's auto-generated debug keystore with a checked-in one.
        // The upgrade-smoke harness builds the prev APK on one runner and the
        // PR APK on another; without a stable shared key, the androidTest APK
        // and the target app APK have different signatures, so instrumentation
        // is denied. This keystore is public on purpose (it's a debug key , 
        // no security implication; matches Android docs).
        getByName("debug") {
            val sharedDebug = rootProject.file("ci/debug.keystore")
            if (sharedDebug.exists()) {
                storeFile = sharedDebug
                storePassword = "android"
                keyAlias = "smokedebug"
                keyPassword = "android"
            }
            // else: fall through to AGP's default ~/.android/debug.keystore
            // for fresh checkouts that haven't pulled the keystore yet.
        }

        create("release") {
            val keystorePath = System.getenv("KEYSTORE_PATH")
            val keystorePassword = System.getenv("KEYSTORE_PASSWORD")
            val keyAliasEnv = System.getenv("KEY_ALIAS")
            val keyPasswordEnv = System.getenv("KEY_PASSWORD")
            if (keystorePath != null && keystorePassword != null && keyAliasEnv != null && keyPasswordEnv != null) {
                storeFile = file(keystorePath)
                storePassword = keystorePassword
                keyAlias = keyAliasEnv
                keyPassword = keyPasswordEnv
            }
            // else: leave release signingConfig unconfigured. The previous
            // fallback to the checked-in public debug keystore was a real
            // signing-key exposure for any locally-built release APK. Missing
            // env validation is deferred to task-graph time below so debug,
            // test, and IDE sync flows still work without release secrets.
        }
    }

    gradle.taskGraph.whenReady {
        // Identify tasks that actually produce a signed release artifact.
        // AGP synthesizes a lot of release-named tasks under plain
        // `./gradlew test` and `./gradlew compileDebug*` invocations
        // (`packageReleaseResources`, `bundleReleaseClassesToCompileJar`,
        // `assembleReleaseUnitTest`, etc.). Those tasks stage resources
        // or classes and never touch the signing config, but broad
        // name-match heuristics caught them and tripped this gate on
        // every PR CI run that didn't carry the release-signing secrets.
        // Enumerate the exact APK / AAB-producing task names instead so
        // the gate fires only when a real release artifact would be
        // signed and shipped.
        val signingTaskNames = setOf(
            "assembleRelease",
            "bundleRelease",
            "packageRelease",
            "packageReleaseBundle",
            "packageReleaseUniversalApk",
            // playRelease build type (Play Store AAB) signs with the same key.
            "assemblePlayRelease",
            "bundlePlayRelease",
            "packagePlayRelease",
            "packagePlayReleaseBundle",
            "packagePlayReleaseUniversalApk",
        )
        val needsReleaseSigning = allTasks.any { task -> task.name in signingTaskNames }
        if (needsReleaseSigning && !unsignedRelease) {
            val missingVars = listOf("KEYSTORE_PATH", "KEYSTORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD")
                .filter { System.getenv(it) == null }
            if (missingVars.isNotEmpty()) {
                throw GradleException(
                    "Release signing requires env vars: ${missingVars.joinToString(", ")}"
                )
            }
        }
    }

    // The Settings language option (#704) can pick a language the phone does not
    // list. Google Play installs only the phone's languages from a bundle with
    // language splits, so every language ships in the base install.
    bundle {
        language {
            enableSplit = false
        }
    }

    buildTypes {
        // Pseudo-locales (en-XA accented, ar-XB mirrored) let a debug build show
        // untranslated strings and truncating layouts before real locales exist.
        debug {
            isPseudoLocalesEnabled = true
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Unsigned when -PunsignedRelease=true (split release workflow signs
            // the artifact in a separate minimal job); signed otherwise.
            signingConfig = if (unsignedRelease) null else signingConfigs.getByName("release")
        }

        // Google Play build. Identical to `release` (minify, shrink, proguard,
        // signing) but strips the in-app updater: UPDATER_ENABLED=false compiles
        // out the self-update UI and src/playRelease/AndroidManifest.xml removes
        // REQUEST_INSTALL_PACKAGES. Play distributes and updates the app, and its
        // policy forbids an app self-installing APKs, so the Play AAB must not
        // ship the updater. Build with `./gradlew bundlePlayRelease`; GitHub
        // distribution keeps `assembleRelease` (updater intact).
        create("playRelease") {
            initWith(getByName("release"))
            // Resolve dependency variants that only publish `release`.
            matchingFallbacks += "release"
            buildConfigField("boolean", "UPDATER_ENABLED", "false")
            buildConfigField("boolean", "BG_FGS_ENABLED", "false")
            signingConfig = if (unsignedRelease) null else signingConfigs.getByName("release")
        }
    }

    // Per-app language (Android 13+ system settings) lists exactly the locales
    // the app translates: generateLocaleConfig reads res/values-* plus
    // res/resources.properties (unqualifiedResLocale=en-US), and localeFilters
    // drops library translations into other languages, which would otherwise
    // show a partly translated app.
    androidResources {
        generateLocaleConfig = true
        localeFilters += listOf("en", "es", "ru", "b+zh+Hans")
    }

    // Localisation lint. HardcodedText and SetTextI18n catch literals that
    // bypass resources (Compose literals are covered by NoHardcodedUiStringsTest);
    // StringFormatCount and MissingQuantity catch a translation with the wrong
    // arguments or plural forms. MissingTranslation is listed but does not fire
    // in this setup (a deleted Russian string passes lint), so the guard against
    // a locale with gaps is TranslatedResourcesTest, not lint.
    lint {
        error += setOf("HardcodedText", "SetTextI18n", "MissingTranslation", "StringFormatCount", "MissingQuantity")
        // Pre-existing errors live in the baseline; anything new fails the build.
        // Regenerate with: ./gradlew :app:lintDebug -PlintIgnoreWarnings -x cargoBuild (errors only).
        baseline = file("lint-baseline.xml")
        if (providers.gradleProperty("lintIgnoreWarnings").isPresent) ignoreWarnings = true
    }

    // Name release APKs like "PocketNode-v1.5.0.apk" so the file a user downloads
    // from a GitHub Release matches the asset URL, and so the built artifact in
    // app/release/ reflects the version without a manual rename step.
    applicationVariants.all {
        val bt = buildType.name
        if (bt == "release" || bt == "playRelease") {
            outputs.all {
                val impl = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
                // Play ships the AAB; only suffix the (rarely built) playRelease APK
                // so it never collides with the GitHub-distributed release APK name.
                val suffix = if (bt == "playRelease") "-play" else ""
                impl.outputFileName = "PocketNode-v${defaultConfig.versionName}$suffix.apk"
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    configurations.all {
        resolutionStrategy {
            // Force use of the listenablefuture capability from guava
            capabilitiesResolution {
                withCapability("com.google.guava:listenablefuture") {
                    select("com.google.guava:guava:0")
                }
            }
        }
    }

}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// Room schema export. Previously disabled (#149) because turning it on
// crashed KSP with an AbstractMethodError between Room 2.8.4's bundled
// kotlinx-serialization-core and the project's kotlinx-serialization-json.
// Re-verified clean on Kotlin 2.3.10 / KSP 2.3.10 / Room 2.8.4.
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// Pinned to the version mockk transitively brings in. Preloaded as a -javaagent
// for unit tests so MockK works on JDK 21+ without self-attach.
val byteBuddyAgent: Configuration by configurations.creating

dependencies {
    byteBuddyAgent("net.bytebuddy:byte-buddy-agent:1.14.17")

    implementation(project(":shared"))

    // Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.activity.compose)

    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material3.windowsizeclass)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.compose.icons.lucide)
    // Chrome Custom Tabs, keeps explorer-link round-trip inside the app's
    // task so the OEM auth gate doesn't re-engage on return (#138).
    implementation(libs.androidx.browser)
    debugImplementation(libs.androidx.ui.tooling)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)

    // WorkManager + Hilt integration (background sync catch-up on the Play build, #337)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)

    // Serialization
    implementation(libs.kotlinx.serialization.json)

    // Security & Crypto
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.security.crypto)
    implementation(libs.secp256k1.kmp.jni.android)

    // Room (for caching)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.room.paging)

    // Paging 3
    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)

    // CameraX for camera preview (ZXing decodes frames, no ML Kit native libs)
    implementation(libs.camerax.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.view)
    implementation(libs.accompanist.permissions)

    // QR Code generation (Receive screen)
    implementation(libs.zxing.core)

    // Ktor HTTP client (CoinGecko price fetch)
    implementation(libs.ktor.client.android)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    // Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.mock)
    // Host-side unit tests call libsecp256k1 through :shared; the Android JNI
    // artifact only carries Android .so files, so the JVM payload is needed here.
    testImplementation(libs.secp256k1.kmp.jni.jvm)
    // Compose UI tests under Robolectric (#524 re-auth overlay tests).
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.ui.test.junit4)

    // Instrumented tests
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}

// Libraries that :shared replaced with multiplatform code and that now exist
// ONLY as differential-test dependencies of :shared's androidHostTest source
// set, where each is the reference its replacement is proved against:
//
//   org.nervos.ckb      the CKB Java SDK, oracle for signing and addresses (#454)
//   cash.z.ecc.android  kotlin-bip39, oracle for mnemonics and seeds (#507)
//   org.bouncycastle    Argon2BytesGenerator, oracle for the shared Argon2id KDF (#523)
//
// If one leaks back onto a shipping classpath, a transitive pull, a
// copy-pasted dependency line, the app would silently ship two
// implementations of the same primitives, and the "it is gone" claim in the
// commit history would quietly stop being true.
//
// The task name predates the second and third entries; it is left alone so the
// CI jobs and docs that invoke it by name keep working.
val testOnlyForbiddenGroups = listOf("org.nervos.ckb", "cash.z.ecc.android", "org.bouncycastle")
val checkNoCkbSdkOnRuntimeClasspath = tasks.register("checkNoCkbSdkOnRuntimeClasspath") {
    group = "verification"
    description =
        "Fails if a test-only reference library (" +
            testOnlyForbiddenGroups.joinToString(", ") +
            ") is on the release runtime classpath."
    doLast {
        val offenders = configurations.getByName("releaseRuntimeClasspath")
            .incoming.resolutionResult.allComponents
            .mapNotNull { it.moduleVersion }
            .filter { it.group in testOnlyForbiddenGroups }
            .map { "${it.group}:${it.name}:${it.version}" }
            .sorted()
        if (offenders.isNotEmpty()) {
            throw GradleException(
                "A test-only reference library is back on releaseRuntimeClasspath: " +
                    offenders.joinToString(", ") +
                    ". These are differential-test dependencies of :shared " +
                    "androidHostTest only (#454, #507, #523)."
            )
        }
    }
}

tasks.named("check") {
    dependsOn(checkNoCkbSdkOnRuntimeClasspath)
}

tasks.register<Exec>("cargoBuild") {
    workingDir = file("${project.rootDir}/../external/ckb-light-client")
    commandLine("./build-android-jni.sh")
    // 1. Try Android Gradle Plugin's detected NDK
    var ndkDir = try { android.ndkDirectory } catch (e: Exception) { null }

    // 2. Fallback: Check standard macOS NDK location
    if (ndkDir == null || !ndkDir.exists()) {
        val defaultNdkRoot = file("/Users/raheemjnr/Library/Android/sdk/ndk")
        if (defaultNdkRoot.exists()) {
            // Pick the latest valid version (must have toolchains)
            ndkDir = defaultNdkRoot.listFiles()
                ?.filter { it.isDirectory && File(it, "toolchains").exists() }
                ?.sortedByDescending { it.name }
                ?.firstOrNull()
        }
    }

    if (ndkDir != null && ndkDir.exists()) {
        println("Using NDK at: $ndkDir")
        environment("ANDROID_NDK_HOME", ndkDir)
    } else {
        println("WARNING: Could not find Android NDK. Build may fail.")
    }
}

tasks.named("preBuild") {
    dependsOn("cargoBuild")
}

// Lists the test classes each shard selects, to prove the split covers every class exactly once:
//   ./gradlew :app:listTestShards -PshardsToList=3   (needs the debug unit test classes compiled)
tasks.register("listTestShards") {
    val shards = (project.findProperty("shardsToList") as String?)?.toInt() ?: 3
    val compileTests = tasks.named("compileDebugUnitTestKotlin")
    dependsOn(compileTests)
    doLast {
        val classes = compileTests.get().outputs.files.flatMap { dir ->
            dir.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
                .map { it.relativeTo(dir).invariantSeparatorsPath }.toList()
        }
        val byShard = classes.groupBy { testShardOf(it, shards) }
        for (i in 0 until shards) {
            val list = byShard[i].orEmpty()
            println("SHARD $i: ${list.size} class files, ${list.map { it.substringBefore('$').removeSuffix(".class") }.toSortedSet().size} top-level")
            list.sorted().forEach { println("SHARD_CLASS $i $it") }
        }
        println("TOTAL class files: ${classes.size}")
    }
}
