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
        }
        
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-frtti", "-fexceptions")
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_PLATFORM=android-26"
                )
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
            java.srcDirs("src/main/kotlin", "build/generated/source/docmetrics/main")
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    // Configure CMake for native library builds
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.5"
        }
    }
}

dependencies {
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
    
    // React Native Integration
    implementation("com.facebook.react:react-android:0.73.4")
    implementation("com.facebook.react:hermes-android:0.73.4")
    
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
    
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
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

// Documentation coverage of the cognitive engine, measured from its own source at build time and
// compiled in as org.ninelym.cognitive.DocumentationMetrics, so the running system can report it
// (the "docs" component of the Phase 6 tensor). A public type, function or property counts as
// documented when a KDoc comment ends on the line above it or above its annotations.
val generateDocumentationMetrics by tasks.registering {
    val sources = fileTree("src/main/kotlin/org/ninelym/cognitive") { include("**/*.kt") }
    val outDir = layout.buildDirectory.dir("generated/source/docmetrics/main")
    inputs.files(sources)
    outputs.dir(outDir)
    doLast {
        val declaration = Regex(
            "^( {0,4})(?:@\\S+\\s+)*((?:public|open|abstract|sealed|data|enum|annotation|inline|value|suspend|operator|infix|tailrec|const|lateinit|companion)\\s+)*" +
                "(class|interface|object|fun|val|var)\\s"
        )
        val hidden = Regex("^\\s*(?:@\\S+\\s+)*(?:\\w+\\s+)*(private|internal|protected|override)\\s")
        var total = 0
        var documented = 0
        val undocumented = mutableListOf<String>()
        sources.files.sortedBy { it.path }.forEach { file ->
            val lines = file.readLines()
            // One entry per open brace: true when it opened a class, object or interface body.
            // A declaration counts only when every enclosing block is such a body, so locals inside
            // function bodies are not counted, at any depth.
            val blocks = ArrayDeque<Boolean>()
            val typeBody = Regex("\\b(class|interface|object)\\b")
            var parens = 0
            // A type header whose body brace comes on a later line, e.g. after a multi-line constructor
            var pendingTypeBody = false
            lines.forEachIndexed { i, line ->
                // Only top-level declarations and direct members of top-level types (at most one
                // level of nesting), and not constructor parameters (documented with their class)
                val match = declaration.find(line)
                val inTypeBodies = blocks.size <= 1 && blocks.all { it }
                if (match != null && inTypeBodies && parens == 0 && !hidden.containsMatchIn(line)) {
                    total++
                    var j = i - 1
                    while (j >= 0 && (lines[j].isBlank() || lines[j].trim().startsWith("@"))) j--
                    if (j >= 0 && lines[j].trim().endsWith("*/")) documented++
                    else undocumented += "${file.relativeTo(projectDir)}:${i + 1}"
                }
                // Only the first brace a line opens can be a type body; later ones are lambdas etc.
                val declaresType = typeBody.containsMatchIn(line.substringBefore("{"))
                var opensTypeBody = declaresType || pendingTypeBody
                line.forEach { c ->
                    when (c) {
                        '{' -> { blocks.addLast(opensTypeBody); opensTypeBody = false }
                        '}' -> blocks.removeLastOrNull()
                    }
                }
                parens += line.count { it == '(' } - line.count { it == ')' }
                if (parens < 0) parens = 0
                // Still waiting for the type's brace while its constructor parameters are open
                pendingTypeBody = (declaresType || pendingTypeBody) && '{' !in line && parens > 0
            }
        }
        val dir = outDir.get().asFile.resolve("org/ninelym/cognitive")
        dir.mkdirs()
        dir.resolve("DocumentationMetrics.kt").writeText(
            """
            |// Generated by :app:generateDocumentationMetrics. Do not edit.
            |package org.ninelym.cognitive
            |
            |/** KDoc coverage of org.ninelym.cognitive's public declarations, measured when this build ran. */
            |object DocumentationMetrics {
            |    /** Public types, functions and properties found. */
            |    const val DECLARATIONS: Int = $total
            |
            |    /** Of those, the ones with a KDoc comment. */
            |    const val DOCUMENTED: Int = $documented
            |
            |    /** DOCUMENTED / DECLARATIONS, or 0 when there are no declarations. */
            |    const val COVERAGE: Float = ${if (total == 0) 0f else documented.toFloat() / total}f
            |}
            |""".trimMargin()
        )
        logger.lifecycle("Cognitive KDoc coverage: $documented / $total public declarations")
        layout.buildDirectory.file("reports/docmetrics/undocumented.txt").get().asFile.apply {
            parentFile.mkdirs()
            writeText(undocumented.joinToString("\n"))
        }
    }
}
tasks.named("preBuild") { dependsOn(generateDocumentationMetrics) }

// Apply Google Services plugin
apply(plugin = "com.google.gms.google-services")
