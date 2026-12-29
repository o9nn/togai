# CLAUDE.md - Togai (9mly) Project Guide

## Project Overview

**Togai (9mly)** is an Android AI assistant (Compose UI in `:app`) built around a reusable cognitive engine (`:cognitive`, package `org.ninecog.cognitive`). Replies come from a language model: an on-device GGUF model run with llama.cpp, or a configured OpenAI-compatible endpoint. See the README's feature list for what each feature does and what it needs.

## Quick Start Commands

```bash
# Run Python tests/demos
python python/examples/demo_toga.py

# Check Python syntax
python3 -m py_compile python/helpers/toga_personality.py

# Build Kotlin code (requires network access to Maven/Gradle repositories)
gradle compileKotlin

# Run tests
gradle test

# Run shell demos
./toga_demo.sh
./layla_phase1_demo.sh
```

## Build Requirements

- **JDK 11+** (JDK 21 recommended)
- **Gradle 8.x** (8.14+ for Kotlin 2.x support)
- **Kotlin 1.9.25** (configured in build.gradle.kts)
- **Network access** to Gradle Plugin Portal and Maven Central for dependency resolution

**Note**: If Gradle cannot resolve dependencies, verify:
1. Network connectivity to `plugins.gradle.org` and `repo.maven.apache.org`
2. No corporate proxy/firewall blocking Maven repositories
3. Valid TLS/SSL certificates are installed

## Project Structure

```
togai/
├── cognitive/                      # Cognitive engine: Gradle module :cognitive (plain Kotlin/JVM library)
│   ├── src/main/kotlin/org/ninecog/cognitive/
│   │   ├── ecan/                   # ECAN attention system
│   │   ├── hypergraph/             # Hypergraph data structures
│   │   ├── metacognition/          # Meta-cognitive systems
│   │   ├── planetary/              # Planetary neural network
│   │   ├── timecrystal/            # Time crystal neuron (multi-scale oscillators pacing attention)
│   │   └── unification/            # Cognitive unification
│   └── src/test/kotlin/org/ninecog/cognitive/   # Engine tests (./gradlew :cognitive:test)
├── app/                            # Android app: Gradle module :app, depends on :cognitive
│   └── src/
│       ├── main/kotlin/org/ninelym/
│       │   ├── ai/                 # AI system (characters, inference, privacy); CognitiveAIIntegration
│       │   │   └── wonderful/      # Advanced AI features (Toga, emotions, memory)
│       │   └── layla/              # Layla assistant services
│       │       ├── auth/           # Authentication
│       │       ├── calendar/       # Calendar integration
│       │       ├── chat/           # Chat service
│       │       ├── character/      # Character system
│       │       ├── document/       # Document processing
│       │       ├── inference/      # AI inference
│       │       ├── privacy/        # Privacy features
│       │       ├── sd/             # Stable Diffusion
│       │       ├── tasker/         # Tasker integration
│       │       └── voice/          # Voice I/O
│       ├── main/cpp/               # Native code (JNI bridge, incl. the cognitive GGML kernel)
│       └── test/kotlin/            # App tests
├── src/                            # Mirror of app/src (not built), plus src/smali decompiled bytecode
├── python/
│   ├── helpers/
│   │   └── toga_personality.py     # Himiko Toga personality system
│   └── examples/
│       └── demo_toga.py            # Toga demo script
├── docs/                           # Documentation
├── ref/                            # Reference materials
├── build.gradle.kts                # Gradle build configuration
└── settings.gradle.kts             # Gradle settings (includes :app and :cognitive)
```

## Key Technologies

- **Language**: Kotlin (JVM 11)
- **Build System**: Gradle with Kotlin DSL
- **AI/ML**: LLaMA.cpp, ONNX Runtime, Stable Diffusion
- **Architecture**: Clean Architecture with MVVM pattern
- **Coroutines**: kotlinx-coroutines-core 1.8.0
- **Serialization**: kotlinx-serialization-json 1.6.2
- **Testing**: JUnit 4/5, kotlinx-coroutines-test

## Character System

The project includes multiple AI character personalities:

| Character | Personality | Traits |
|-----------|-------------|--------|
| Layla | Helpful assistant | Knowledgeable, friendly, empathetic |
| Aria | Creative companion | Imaginative, artistic, playful |
| Marcus | Analyst advisor | Logical, analytical, problem-solving |
| Ruby | Character in the chat picker | Traits stored by its personality engine |
| Max | Character in the chat picker | Traits stored by its personality engine |
| Himiko Toga | Chaotic persona | Cheerful, obsessive, unpredictable; replies checked against her ethical constraints |

### Toga Personality System (Python)

```python
from python.helpers.toga_personality import initialize_toga_personality

toga = initialize_toga_personality()
response = toga.frame_input("This is so cute!")
# Returns Toga's reaction, written by the configured model (TOGAI_LLM_BASE_URL / TOGAI_LLM_MODEL);
# with no model configured it raises instead of answering.
```

**Ethical Constraints (Immutable)**:
- `no_actual_harm`: Always 1.0
- `respect_boundaries`: Always >= 0.95
- `constructive_expression`: Always >= 0.90

## Code Style & Conventions

### Kotlin
- Use `kotlinOptions.jvmTarget = "11"`
- Use `@OptIn` for experimental APIs
- Follow Kotlin coding conventions
- Use data classes for DTOs
- Prefer sealed classes for result types

### Python
- Use type hints (PEP 484)
- Use dataclasses for data structures
- Follow PEP 8 style guide
- Use descriptive variable names

## Testing

### Run All Tests
```bash
gradle test
```

### Run Specific Test Class
```bash
gradle :cognitive:test --tests "org.ninecog.cognitive.CognitivePrimitivesTest"
```

### Python Tests
```bash
python python/examples/demo_toga.py
```

## Common Tasks

### Adding a New Character
1. Create character definition in `CharacterSystem.kt`
2. Define personality traits and constraints
3. Add speech patterns and emotional states
4. Write tests in `src/test/kotlin/`

### Adding Cognitive Features
1. Implement in `cognitive/src/main/kotlin/org/ninecog/cognitive/`
2. Create appropriate data types and interfaces
3. Integrate with existing cognitive engine
4. Add tests in corresponding test directory

## Debugging

### Enable Verbose Logging
```kotlin
// In CognitiveEngine.kt
private val DEBUG = true
```

### Check Compilation Errors
```bash
gradle compileKotlin --info
```

### Validate Python Syntax
```bash
python3 -m py_compile <file.py>
```

## API Patterns

### AI Response Pattern
```kotlin
sealed class AIResponse {
    data class Success(
        val text: String,
        val confidenceScore: Float,
        val processingTime: Long
    ) : AIResponse()

    data class Error(val message: String) : AIResponse()
}
```

### Cognitive Processing Pattern
```kotlin
sealed class ProcessingResult {
    data class Success(val message: String, val atoms: Any?) : ProcessingResult()
    data class Failure(val error: String) : ProcessingResult()
}
```

## Dependencies

Key dependencies (from build.gradle.kts):
- `org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.0`
- `org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.2`
- `junit:junit:4.13.2`

## Important Notes

1. **Privacy First**: All AI processing happens locally on-device
2. **No Internet Required**: Core AI features work offline
3. **Ethical AI**: Character personas have immutable ethical constraints
4. **Modular Design**: Features are isolated in separate services

## Phase Implementation Status

- Phase 1: Foundation (Complete) - 6 services, 21 tests
- Phase 2: Enhancement (Complete) - 6 services, 62 tests
- Phase 3: Integration (Complete) - 5 services, 35 tests
- Phase 4: Polish & Scale (Complete) - 4 services
- Phase 5: Meta-Cognition (Complete) - 3 services, 2,265 lines
- Phase 6: Testing & Unification - unified state monitor, consistency verifier, measured Phase 6
  tensor, property-based invariant tests, unit-test coverage reports and documentation checked
  against the code (see [PHASE6_RIGOROUS_TESTING_DOCUMENTATION.md](./PHASE6_RIGOROUS_TESTING_DOCUMENTATION.md))

Current test counts and coverage come from running `./gradlew :cognitive:test` (the cognitive
engine) and `./gradlew :app:createDebugUnitTestCoverageReport` (the app),
not from this file.

## Related Documentation

- [Technical Architecture](./TECHNICAL_ARCHITECTURE.md)
- [System Components](./SYSTEM_COMPONENTS.md)
- [API Integration](./API_INTEGRATION.md)
- [Toga Character Agent](../.github/agents/toga.md)
- [Cognitive Computing](./COGNITIVE_COMPUTING.md)
