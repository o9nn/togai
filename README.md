# 9mly (Togai)

9mly is an Android AI assistant: chat with characters, memories, documents, images, voice,
calendar and task automation, built around a cognitive engine (`:cognitive`, package
`org.ninecog.cognitive`) that is a separate plain Kotlin/JVM library other apps can reuse.

Everything a character says comes from a language model: either a GGUF model running on the
phone with llama.cpp, or any OpenAI-compatible endpoint you configure (Ollama, llama.cpp server,
LM Studio, vLLM, or a remote service). There is no canned or offline-demo text: without a model,
the app shows the model's error.

## Features

Each entry says what the feature does and what it relies on. "Needs your configuration" marks
features that work only after you add your own credentials or services; until then they fail
with a message saying what is missing.

### Assistant
- **Chat** — conversations with a choice of characters, streamed replies, per-conversation
  context, stored with Room. Relevant saved memories, and optionally what is on screen in other
  apps, are added to the model's context.
- **On-device model** — import a `.gguf` file in Settings and chat runs on the phone with
  llama.cpp (pinned release, CPU backend with runtime-selected ARM variants). The HTTP endpoint
  stays available for embeddings, speech and images.
- **Model settings and status** — chat, speech/image and vision endpoints with a live
  connection test; a status screen with measured reachability and the native libraries loaded.
- **Memories** — "Remember this" and "Chat with text" appear in Android's text-selection menu
  and share sheet in any app; memories are stored with the source app, searched by meaning with
  embeddings from your endpoint (keyword ranking only when embeddings are unavailable, and the
  app says so), and editable on the Memories screen.
- **Documents** — open PDF, text, Markdown or Word files; PDF text is extracted with PDFBox,
  and only pages without a text layer go to the vision model. Summaries and Q&A come from the
  model; the library and annotations are stored.
- **Images** — text-to-image through your image endpoint (e.g. stable-diffusion.cpp, LocalAI),
  with negative prompt, steps, guidance and seed, cancellation and stored history.
- **Voice** — speech-to-text with a Whisper-compatible endpoint or the device recogniser,
  text-to-speech with your TTS endpoint or the device engine, per-character voice profiles, and a
  microphone button in chat.
- **Characters** — Layla, Aria, Marcus, Ruby, Max and Himiko Toga, each with a personality
  engine whose traits and mood are stored and updated from the conversation (sentiment read by
  the model). Toga's ethical constraints (no actual harm, respect boundaries ≥ 0.95,
  constructive expression ≥ 0.90) are in her prompt and every reply is checked by the model
  before it is shown. Avatars are drawn in Compose with 7 expressions, blinking and lip sync
  that follows the audio. Characters can instead use a **Live2D model** you import on the Avatar
  screen (a folder or `.zip` with a `.model3.json`, `.moc3`, textures, motions and expressions):
  it is loaded by the bundled Purism Core (an MIT-licensed reimplementation of the Live2D Cubism
  Core, `app/src/main/cpp/third_party/purism-core`) and drawn with OpenGL ES, with idle motions,
  expressions and motions matched to the character's mood, eye blink, lip sync, tap hit areas and
  physics (`.physics3.json`: hair and clothes sway, simulated by Togai's own pendulum-chain code).
  No Live2D Inc. SDK is needed or included. Cubism 5.3 models are drawn with all their color
  blend modes (add, add glow, darken, multiply, color/linear burn, lighten, screen, color dodge,
  overlay, soft/hard/linear light, hue, color) and alpha blend modes (over, atop, out,
  conjoint/disjoint over), composited in Togai's own shaders from the W3C Compositing and
  Blending formulas, and with offscreen groups (rendered to textures and composited with their
  blend mode, opacity, colors and masks).
- **Sharing** — export a conversation as PDF, text, Markdown, HTML, CSV or JSON and share it
  through the share sheet.

### Productivity and automation
- **Calendar** — reads and writes your device calendars (CalendarContract): create events from
  natural language (parsed by the model, confirmed before saving), reminders, and free-slot
  search across your and visible participants' calendars.
- **Tasks** — an in-app priority queue with concurrency limits, plus durable tasks on
  WorkManager that survive restarts.
- **AI workflows** — multi-step workflows with model-made decisions, stored and scheduled
  (`every:`, `daily:`, `once:`) with WorkManager.
- **Tasker plugin** — a Locale/Tasker action plugin and event plugin (edit activities,
  fire/query receivers, `%layla_result` variables).
- **Notifications** — channels, action buttons with real handlers, and scheduled notifications
  on WorkManager. There are no push notifications.
- **Device integrations** — Termux commands with their output and exit code (Termux's
  `allow-external-apps` setting and the RUN_COMMAND permission are required), Total Commander
  hand-off through FileProvider plus in-app copy/zip/sync, Now Playing through a notification
  listener, app predictions from usage statistics, and screen context from an accessibility
  service. Each needs the permission you grant on the Device integrations screen. Model-proposed
  shell commands run only after you confirm them.

### Account and data
- **Accounts** — local accounts (PBKDF2) on the device and a biometric lock backed by an
  Android Keystore key. There is no Google or other external sign-in.
- **Cloud sync** — end-to-end encrypted sync with a key derived from your passphrase, so other
  devices can decrypt, through your own key/value HTTP server (set its URL on the Account
  screen).
- **Privacy** — a dashboard computed from the real configuration (local vs remote endpoints,
  third-party services in use), export and deletion of the data actually stored, an encrypted
  audit log, and differential-privacy noise. Account, sync and audit data are encrypted with
  Keystore keys; the chat and analytics databases are plain SQLite, and the dashboard says so.
- **Analytics** — usage statistics (sessions, events, errors) recorded and kept on the device;
  nothing is sent to an analytics service.

### Cognitive engine (`:cognitive`)
- **Hypergraph and attention** — atoms and links with truth and attention values, ECAN
  attention allocation, caching, and save/restore to JSON. In the app the engine is fed by
  your conversations and memories and has its own screen.
- **Time crystal neuron** — `org.ninecog.cognitive.timecrystal`: the multi-scale "time
  crystal" neuron of Nanobrain Fig 6.14, built for the deep tree echo agent as
  `Neuron [3,4,3,3]` with the selection of the `time-crystal-neuron` skill (3 domains × 4 layers,
  26 oscillators at 9 scales from 8 ms to 1 s, exact cycle 1716 s) and its JSON format. Each
  component (abbreviation *and* scale, so `Fi-lo` at 0.25 s and at 1 s are two oscillators) is a
  phase oscillator; oscillators of a scale are Kuramoto-coupled and each slower scale's phase
  sets the amplitude of the next faster one. The slow (≥ 0.5 s) oscillators give a universal
  rhythm that paces attention: in the app every ECAN cycle spreads attention ×(0.5 + rhythm).
  Its state is on the Engine screen and at `GET /api/v1/timecrystal`.
- **Causal reasoning** — PC-algorithm discovery with partial-correlation (Fisher z) tests and
  Meek orientation rules, linear-Gaussian structural models, interventions and deterministic
  counterfactuals. Assumes linear relations, Gaussian noise, no hidden confounders.
- **Meta-cognition** — introspection, an evolutionary optimizer that applies only measured
  improvements, and recursive verification with real feedback actions.
- **Cognitive mesh** — an HTTP/WebSocket server (Ktor) for agents: registration, sensor data,
  actions, live updates; bindings for Unity (WebSocket protocol), ROS (rosbridge publish and
  subscribe) and web agents (generated JS SDK); CRDT sync between engines over HTTP. It binds
  to 127.0.0.1 by default and has no authentication.
- **Neural-symbolic kernel** — tensor operations (forward, backward, attention, pooling)
  built as ggml compute graphs in native code; CPU backend only.
- **Federated learning** — per-participant local training with pairwise-masked secure
  aggregation (ECDH P-256 masks) and differential-privacy noise; moving updates between devices
  is up to the caller.
- **Planetary network** — a small multi-head attention model over city feature vectors with
  gradient learning from observed outcomes. The five built-in cities are sample data.
- **Also** — Scheme-style expressions that build atoms and links, a self-healing monitor, and
  classical random-search optimizers (named "quantum-inspired" and "swarm"; no quantum
  computation). The app's "quantum" processor is an exact state-vector simulator of up to 12
  qubits.

## Building and testing

```bash
./gradlew :cognitive:test                 # engine tests (plain JVM), JaCoCo report
./gradlew :app:testDebugUnitTest          # app tests (Robolectric); model tests skip without an endpoint
./gradlew :app:buildHostNative :app:testDebugUnitTest --tests 'org.ninelym.nativehost.*'
                                          # llama.cpp and ggml kernel built for the host and tested
./gradlew :app:assembleDebug              # needs the NDK (25.1.8937393) and CMake 3.31.6
PYTHONPATH=python python -m unittest discover -s tests -p "test_*.py"
```

The app uses no Firebase or Google Play services (no google-services.json is needed) and has
no in-app purchases: it's for development and testing, not for sale.

## Language Model

Everything a character says — replies, greetings, commentary, expressions, empathetic
responses, document answers, workflow decisions — is generated by a language model. There is
no offline, demo or canned-response mode: if no model is reachable, calls fail and the error is
shown.

The app and the Python helpers talk to any OpenAI-compatible endpoint, so the model can be served
locally (llama.cpp `llama-server`, Ollama, LM Studio, vLLM, whisper.cpp / Kokoro for speech,
stable-diffusion.cpp / LocalAI for images) or remotely. In the app, chat can instead run on the
phone with an imported GGUF model (Settings → On-device model). Cleartext HTTP is allowed so
local and LAN servers work.

| Setting | Android app | Python / JVM tests |
|---|---|---|
| Base URL (incl. `/v1`) | `ModelSettings` (default `http://127.0.0.1:11434/v1`, Ollama) | `TOGAI_LLM_BASE_URL` |
| Model id | `ModelSettings` (default `llama3.2`) | `TOGAI_LLM_MODEL` |
| API key (optional) | `ModelSettings` | `TOGAI_LLM_API_KEY` |
| Speech/image server (optional) | `ModelSettings` `media_base_url` | `TOGAI_MEDIA_BASE_URL` |
| Vision model (optional) | `ModelSettings` `vision_base_url` / `vision_model` | `TOGAI_VISION_BASE_URL` / `TOGAI_VISION_MODEL` |

For example, to serve a small model locally and run the live tests:

```bash
pip install 'llama-cpp-python[server]'
python -m llama_cpp.server --model qwen2.5-0.5b-instruct-q4_k_m.gguf \
    --model_alias qwen2.5-0.5b-instruct --host 127.0.0.1 --port 8080
export TOGAI_LLM_BASE_URL=http://127.0.0.1:8080/v1 TOGAI_LLM_MODEL=qwen2.5-0.5b-instruct
./gradlew :app:testDebugUnitTest            # model-backed tests run; skipped when unset
python -m unittest discover -s tests -t .
```

Speech, image and vision features use served models too. `scripts/local_media_server.py`
serves Whisper (transcription), Piper (TTS) and Stable Diffusion (images) locally, and
llama.cpp can serve a vision model such as nanoLLaVA:

```bash
python scripts/local_media_server.py ./media-models 8081
python -m llama_cpp.server --model nanollava-text-model-f16.gguf \
    --clip_model_path nanollava-mmproj-f16.gguf --chat_format nanollava --port 8082
export TOGAI_MEDIA_BASE_URL=http://127.0.0.1:8081/v1 TOGAI_VISION_BASE_URL=http://127.0.0.1:8082/v1
```

## Documentation

- [Documentation index](./docs/README.md)
- [Technical architecture](./docs/TECHNICAL_ARCHITECTURE.md) and [system components](./docs/SYSTEM_COMPONENTS.md)
- [Phase 6: testing, documentation and unification](./docs/PHASE6_RIGOROUS_TESTING_DOCUMENTATION.md)
- [Causal reasoning engine](./docs/CAUSAL_REASONING_ENGINE.md), [planetary network](./docs/PLANETARY_NEURAL_NETWORK.md), [distributed cognitive mesh](./docs/PHASE4_DISTRIBUTED_COGNITIVE_MESH.md)
- [Native code (llama.cpp, ggml kernel)](./app/src/main/cpp/README.md)
- [Himiko Toga character](./.github/agents/toga.md)
- Analysis of the original APK this project started from: [smali architecture](./docs/SMALI_ARCHITECTURE_ANALYSIS.md), [APKTool analysis](./docs/APKTOOL_ANALYSIS.md). The numbers in those documents describe that APK, not this code.
- Earlier phase reports are kept in [`archive/`](./archive/) as written; their counts and claims predate the current code.

## License

This project is licensed under the GNU Affero General Public License v3.0 - see the [LICENSE](LICENSE) file for details.
