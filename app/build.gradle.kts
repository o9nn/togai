import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.serialization") version "1.9.25"
    kotlin("kapt")
}

android {
    namespace = "org.ninelym.togai"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.ninelym.togai"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        
        ndk {
            abiFilters += listOf("arm64-v8a")
            // Extra ABIs for testing on an emulator, e.g. -Ptogai.extraAbis=x86_64 (not shipped)
            (project.findProperty("togai.extraAbis") as String?)?.split(',')?.map { it.trim() }
                ?.filter { it.isNotEmpty() }?.let { abiFilters += it }
        }
        
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-frtti", "-fexceptions")
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_PLATFORM=android-26"
                )
                // Optional: build llama.cpp from a local checkout (at the pinned commit) instead of
                // fetching it: -Ptogai.llamaCppSourceDir=/path/to/llama.cpp
                (project.findProperty("togai.llamaCppSourceDir") as String?)?.let {
                    arguments += "-DFETCHCONTENT_SOURCE_DIR_LLAMA_CPP=$it"
                }
                // Optional: cap parallel native compile jobs, e.g. -Ptogai.nativeJobs=2
                (project.findProperty("togai.nativeJobs") as String?)?.let { arguments += "-DTOGAI_MAX_JOBS=$it" }
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
            isDebuggable = true
            // JaCoCo line/branch coverage for unit tests: ./gradlew :app:createDebugUnitTestCoverageReport
            // (report in app/build/reports/coverage/test/debug/)
            enableUnitTestCoverage = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
        freeCompilerArgs += listOf(
            "-Xjsr305=strict",
            "-opt-in=kotlin.RequiresOptIn",
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=kotlinx.coroutines.FlowPreview"
        )
    }

    buildFeatures {
        viewBinding = true
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.15"
    }

    packagingOptions {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += listOf(
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/*.kotlin_module"
            )
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDirs("src/main/jniLibs")
            java.srcDirs("src/main/kotlin")
        }
        // The CC0 Live2D test model (PurismCore testdata) for Live2DDeviceTest, as Java resources
        getByName("androidTest") {
            resources.srcDirs("src/test/resources/live2d")
        }
    }

    testOptions {
        unitTests {
            // Robolectric reads the merged manifest and resources
            isIncludeAndroidResources = true
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    // Native libraries: llama.cpp (fetched at the pinned release), its ggml, the llama.cpp JNI
    // bridge and the ggml neural-symbolic kernel. Needs CMake 3.31.6 (sdkmanager "cmake;3.31.6", or
    // cmake.dir=<CMake 3.31.6 install with ninja in bin/> in local.properties), the NDK, and git
    // with access to github.com for the llama.cpp fetch.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }
}

dependencies {
    // Cognitive engine (org.ninecog.cognitive), a plain Kotlin library in :cognitive
    implementation(project(":cognitive"))

    // Kotlin Standard Library
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.25")
    
    // Kotlin Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0")
    
    // Kotlin Serialization
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    
    // AndroidX Core
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.fragment:fragment-ktx:1.6.2")
    
    // AndroidX Lifecycle
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    
    // Jetpack Compose
    implementation(platform("androidx.compose:compose-bom:2024.02.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.runtime:runtime-livedata")
    implementation("androidx.activity:activity-compose:1.8.2")
    
    // Material Design
    implementation("com.google.android.material:material:1.11.0")
    
    // Constraint Layout
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    
    // Firebase
    implementation(platform("com.google.firebase:firebase-bom:32.7.2"))
    implementation("com.google.firebase:firebase-analytics-ktx")
    implementation("com.google.firebase:firebase-auth-ktx")
    implementation("com.google.firebase:firebase-firestore-ktx")
    implementation("com.google.firebase:firebase-storage-ktx")
    implementation("com.google.firebase:firebase-messaging-ktx")
    
    // Google Play Services
    implementation("com.google.android.gms:play-services-auth:21.0.0")
    implementation("com.google.android.gms:play-services-location:21.1.0")
    implementation("com.google.android.gms:play-services-maps:18.2.0")
    
    // Google Play Billing
    implementation("com.android.billingclient:billing-ktx:6.1.0")
    
    // Room Database
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    kapt("androidx.room:room-compiler:2.6.1")
    
    // DataStore
    implementation("androidx.datastore:datastore-preferences:1.0.0")
    
    // WorkManager
    implementation("androidx.work:work-runtime-ktx:2.9.0")
    
    // Biometric
    implementation("androidx.biometric:biometric:1.1.0")
    
    // CameraX
    implementation("androidx.camera:camera-core:1.3.1")
    implementation("androidx.camera:camera-camera2:1.3.1")
    implementation("androidx.camera:camera-lifecycle:1.3.1")
    implementation("androidx.camera:camera-view:1.3.1")
    
    // ExoPlayer
    implementation("androidx.media3:media3-exoplayer:1.2.1")
    implementation("androidx.media3:media3-ui:1.2.1")
    
    // Networking
    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.retrofit2:converter-gson:2.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.12.0")
    
    // Image Loading
    implementation("io.coil-kt:coil:2.5.0")
    implementation("io.coil-kt:coil-compose:2.5.0")
    
    // JSON
    implementation("com.google.code.gson:gson:2.10.1")
    
    // PDF Processing
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    
    // Apache Commons
    implementation("commons-codec:commons-codec:1.16.0")
    implementation("commons-io:commons-io:2.15.1")
    
    // Dependency Injection
    implementation("io.insert-koin:koin-android:3.5.3")
    implementation("io.insert-koin:koin-androidx-compose:3.5.3")
    
    // Logging
    implementation("com.jakewharton.timber:timber:5.0.1")
    
    // Storage Access Framework trees chosen by the user (Total Commander integration)
    implementation("androidx.documentfile:documentfile:1.0.1")

    // MMKV Storage
    implementation("com.tencent:mmkv:1.3.3")
    
    // Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine:5.10.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.0")
    testImplementation("androidx.arch.core:core-testing:2.2.0")
    testImplementation("io.mockk:mockk:1.13.9")
    // Android framework in JVM unit tests (Context, ContentResolver, notifications, Room, WorkManager)
    testImplementation("org.robolectric:robolectric:4.11.1")
    testImplementation("androidx.test:core-ktx:1.5.0")
    testImplementation("androidx.test.ext:junit-ktx:1.1.5")
    testImplementation("androidx.work:work-testing:2.9.0")
    testImplementation("androidx.room:room-testing:2.6.1")
    
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.02.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// JUnit 5 platform runs both the JUnit 5 and (via vintage) JUnit 4 tests
tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Print full assertion messages (e.g. what a served model actually said) in the build log
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = false
    }
}

// Host (linux-x86_64) build of the JNI libraries for the JVM tests in org.ninelym.nativehost:
//   gradle :app:buildHostNative :app:testDebugUnitTest --tests 'org.ninelym.nativehost.*'
// Output: app/build/host-native/bin. Uses cmake.dir from local.properties when set, else cmake on PATH.
val buildHostNative by tasks.registering(Exec::class) {
    group = "build"
    description = "Builds libllama-jni, libggml-neural-symbolic and libcubism-jni for the host JVM (tests load them with System.load)"
    val script = file("src/main/cpp/build-host.sh")
    inputs.dir("src/main/cpp")
    outputs.dir(layout.buildDirectory.dir("host-native/bin"))
    commandLine("bash", script.absolutePath)
    val localProps = rootProject.file("local.properties")
    if (localProps.isFile) {
        val props = Properties().apply { localProps.inputStream().use { load(it) } }
        props.getProperty("cmake.dir")?.let { environment("CMAKE", "$it/bin/cmake") }
    }
    (project.findProperty("togai.llamaCppSourceDir") as String?)?.let { environment("LLAMA_CPP_SOURCE_DIR", it) }
}
tasks.withType<Test>().configureEach { mustRunAfter(buildHostNative) }

// Apply Google Services plugin
apply(plugin = "com.google.gms.google-services")
