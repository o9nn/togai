// The cognitive engine (org.ninecog.cognitive): a plain Kotlin/JVM library with no Android
// dependency, so it can be reused by other apps. The Togai app depends on it as project(":cognitive").
plugins {
    `java-library`
    kotlin("jvm")
    // @Serializable wire/snapshot classes (mesh API, sync, hypergraph persistence); version from the root build
    kotlin("plugin.serialization")
    jacoco
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    kotlinOptions {
        jvmTarget = "11"
        freeCompilerArgs += listOf(
            "-Xjsr305=strict",
            "-opt-in=kotlin.RequiresOptIn",
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=kotlinx.coroutines.FlowPreview"
        )
    }
}

sourceSets {
    main {
        kotlin.srcDir("build/generated/source/docmetrics/main")
    }
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.25")

    // Part of the public API: Flow/StateFlow results and OkHttpClient parameters
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.0")
    api("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")

    // Embedded HTTP/WebSocket server of the cognitive mesh (CognitiveMeshServer). The CIO engine is
    // pure Kotlin/java.nio, so the same server runs on the JVM and on Android.
    implementation("io.ktor:ktor-server-core-jvm:2.3.12")
    implementation("io.ktor:ktor-server-cio-jvm:2.3.12")
    implementation("io.ktor:ktor-server-websockets-jvm:2.3.12")
    implementation("io.ktor:ktor-server-cors-jvm:2.3.12")

    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine:5.10.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.0")
    testImplementation("io.mockk:mockk:1.13.9")
    // Stands in for a rosbridge_server in the ROS subscription tests
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

// JUnit 5 platform runs both the JUnit 5 and (via vintage) JUnit 4 tests
tasks.test {
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = false
    }
    finalizedBy(tasks.jacocoTestReport)
}

// Line/branch coverage of the engine's unit tests: build/reports/jacoco/test/html/index.html
tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
}

// Documentation coverage of the cognitive engine, measured from its own source at build time and
// compiled in as org.ninecog.cognitive.DocumentationMetrics, so the running system can report it
// (the "docs" component of the Phase 6 tensor). A public type, function or property counts as
// documented when a KDoc comment ends on the line above it or above its annotations.
val generateDocumentationMetrics by tasks.registering {
    val sources = fileTree("src/main/kotlin/org/ninecog/cognitive") { include("**/*.kt") }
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
        val dir = outDir.get().asFile.resolve("org/ninecog/cognitive")
        dir.mkdirs()
        dir.resolve("DocumentationMetrics.kt").writeText(
            """
            |// Generated by :cognitive:generateDocumentationMetrics. Do not edit.
            |package org.ninecog.cognitive
            |
            |/** KDoc coverage of org.ninecog.cognitive's public declarations, measured when this build ran. */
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
tasks.named("compileKotlin") { dependsOn(generateDocumentationMetrics) }
