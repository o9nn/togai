# Phase 6: Rigorous Testing, Documentation, and Cognitive Unification

Phase 6 makes the cognitive engine's claims checkable. Each of its three parts produces a number or
a pass/fail result that comes from running something, not from this document:

| Part | What exists | How to see the result |
|------|-------------|-----------------------|
| 6.1 Deep testing | Unit and integration suites, seeded property-based invariant tests, JaCoCo coverage | `./gradlew :cognitive:test` (writes the coverage report too) |
| 6.2 Recursive documentation | Documentation checked against the code; KDoc coverage measured from source at build time | `python -m unittest tests.test_docs_consistency` and `./gradlew :cognitive:generateDocumentationMetrics` |
| 6.3 Cognitive unification | Unified state monitor, consistency verifier and the measured Phase 6 tensor | `CognitiveEngine.performPhase6ValidationCycle()` or the `Phase6Demo` |

This document does not quote coverage percentages or test counts: they change with every commit,
and the commands above report the current values.

## 6.1 Deep Testing Protocols

### Suites

The suites for the cognitive engine are under `cognitive/src/test/kotlin/org/ninecog/cognitive/`:

| Suite | Covers |
|-------|--------|
| `MetaCognitivePathwaySystemTest.kt` | Introspection, rule extraction, self-observation patterns |
| `EvolutionaryOptimizerTest.kt` | Fitness, population diversity, generations, applied optimizations |
| `RecursiveVerificationSystemTest.kt` | Verification layers, recursion depth, feedback actions |
| `Phase5IntegrationTest.kt` | The Phase 5 cycle end to end |
| `TensorValidationFrameworkTest.kt` | Tensor validity rules |
| `CognitiveUnificationTest.kt` | Unified state, consistency verification, health reporting |
| `CognitiveInvariantsTest.kt` | Property-based invariants (below) |

The engine is its own Gradle module (`:cognitive`, a plain Kotlin/JVM library), so its suites run
without the Android toolchain:

```bash
./gradlew :cognitive:test
```

### Property-based invariants

`CognitiveInvariantsTest.kt` generates systems from 40 fixed seeds. The generated values include
negative and very large truth and attention values, and empty graphs. A failure names its seed, so
it can be reproduced exactly. It checks that:

- an atom's cognitive tensor is valid for any truth and attention values;
- the hypergraph's atom count always equals additions minus removals;
- a link is accepted only when all of its targets exist;
- the unified state's health, unification index, consistency score and every phase tensor stay in range;
- every score in a consistency report stays in [0, 1];
- the Phase 6 tensor is measured: running the core functions raises `functions`, `synthesis`
  equals the latest unification index, and `docs` equals the build's measured KDoc coverage.

### Coverage

Running the engine's tests also writes a JaCoCo line and branch report for the module:

```bash
./gradlew :cognitive:test
# HTML and XML in cognitive/build/reports/jacoco/test/
```

The app's own unit tests have a separate report: `./gradlew :app:createDebugUnitTestCoverageReport`
(in `app/build/reports/coverage/test/debug/`).

CI uploads that report with the test results of the model-backed test workflow.

## 6.2 Recursive Documentation

### Documentation checked against the code

`tests/test_docs_consistency.py` runs with the Python test suite in CI and fails when the
documentation drifts from the repository:

- every relative link in a project document resolves to a tracked file or directory;
- every file a document names in backticks exists, unless it is listed as a deliberate historical
  mention, with the reason, in `HISTORICAL_MENTIONS`;
- every row of the tensor-signature table below matches a tensor signature declared in the Kotlin source.

`.github/agents/` (prompts describing other repositories) and `archive/` (superseded reports kept
as written) are out of scope.

### Documentation coverage, measured by the build

`:cognitive:generateDocumentationMetrics` runs before every build of the app. It scans
`org.ninecog.cognitive` for public types, functions and properties, and counts as documented those
with a KDoc comment directly above them or above their annotations. It counts top-level
declarations and the direct members of top-level classes, objects and interfaces. Private, internal,
protected and override declarations, locals inside function bodies, members of nested types and
constructor parameters are not counted. The result is
compiled in as `org.ninecog.cognitive.DocumentationMetrics`, so the running system can report it.
The task also lists every undocumented declaration in
`cognitive/build/reports/docmetrics/undocumented.txt`.

### Tensor signatures declared in the code

| Phase | Tensor Signature | Declared in | Purpose |
|-------|------------------|-------------|---------|
| Phase 1 | [modality, depth, context, salience, autonomy_index] | `cognitive/package-info.kt` | Cognitive primitives |
| Phase 2 | [tasks, attention, priority, resources] | `cognitive/ecan/ECANKernel.kt` | ECAN attention allocation |
| Phase 4 | [agents, sensors, effectors, state] | `cognitive/api/CognitiveMeshAPI.kt` | Distributed cognitive mesh |
| Phase 5 | [rules, mutability, fitness, introspect] | `cognitive/CognitiveEngine.kt` | Recursive meta-cognition |
| Phase 6 | [functions, tests, docs, synthesis] | `cognitive/CognitiveEngine.kt` | Testing, documentation and unification |

## 6.3 Cognitive Unification

### Unified state

`UnifiedCognitiveStateMonitor.captureUnifiedState()` reads the live system and returns a
`UnifiedCognitiveState`. It holds the primitives, attention, mesh, meta-cognition and validation
states, plus an overall health, a unification index, a consistency score and one tensor per phase.
A cognitive mesh that has not been connected is reported as not connected and is left out of the
overall health.

### The Phase 6 tensor

`CognitiveEngine.getPhase6TensorSignature()` returns
`UnifiedCognitiveStateMonitor.measurePhase6Signature()` as a tensor. Every component is measured
when it is called:

| Component | Measurement |
|-----------|-------------|
| functions | Share of the six core functions that have run in this system: introspection, evolution, verification, attention, tensor processing, hypergraph management |
| tests | Share of the active cognitive tensors that pass validation |
| docs | `DocumentationMetrics.COVERAGE`, the KDoc coverage measured by the build |
| synthesis | Unification index of the latest captured unified state; 0 before the first capture |

### Consistency verification

`CognitiveConsistencyVerifier.verifySystemConsistency()` scores tensor-signature consistency,
inter-phase consistency, data integrity and behavioral consistency, each in [0, 1]. It lists the
inconsistencies it found, with recommendations.

### Validation cycle

`CognitiveEngine.performPhase6ValidationCycle()` captures the unified state, verifies consistency,
generates a health report and measures the Phase 6 tensor in one call. `Phase6Demo` prints each
step.
