# Architecture review and mobile boundary

## Inspected upstream

Repository: open-jarvis/OpenJarvis, main at
`5d8352a340a6bf65e0fb3b423d86351ce258a9f3`. The fetched tree contains 959 files
under `src/openjarvis` and 758 under tests. This was a structural/dependency and
critical-path inspection, not an exhaustive correctness audit of every file.

- `pyproject.toml`: Python >=3.11,<3.14, Hatch/VCS packaging; scripts
  `jarvis = openjarvis.cli:main` and `openjarvis-eval = openjarvis.evals.cli:main`.
- `cli/serve.py`: assembles configuration, credentials, engine/model discovery,
  event bus, tools and server lifecycle. `cli/chat_cmd.py` is terminal interaction;
  `cli/gui_cmd.py` manages the source GUI. None is an Android process entry point.
- `server/app.py`: FastAPI app factory with analytics, agent/session, connectors,
  uploads, research and dashboard routers. The upstream server is much more than
  a chat endpoint; bundling it would transitively initialize desktop services.
- `frontend/package.json`: React/TypeScript/Vite UI with Tauri APIs/plugins,
  Tailwind, markdown rendering, dashboard/chart dependencies and analytics.
  `desktop`/`frontend/src-tauri` assume desktop shell/process capabilities.
- `engine/cloud.py`: HTTPX-backed cloud implementations including OpenAI,
  Anthropic and Google, with provider-specific request and stream formats.
  `engine/multi.py` maps discovered model IDs to engines, refreshes discovery,
  routes known cloud prefixes to cloud, and rejects unknown non-cloud models
  rather than leaking requests through a silent cloud fallback.
- `learning/routing/router.py`: query complexity context and heuristic model
  selection using registry metadata (parameter size, cloud capability and tags).
  `learned_router.py` and learning/training modules extend this beyond inference.
- `core/types.py`, `core/registry.py`: dependency-free canonical messages,
  conversations, specs, routing contexts and component registries.
- `memory/store.py`: lock-protected, atomic JSON fact persistence; normally
  imported alongside a memory extraction/service lifecycle in `memory/__init__`.
- Other subsystems present: agents, tools, channels, MCP/A2A, scheduler, sandbox,
  security, workflow, traces, telemetry, mining, evaluations and Rust/PyO3 crates.

## Dependency disposition

| Upstream dependency family | Android disposition |
|---|---|
| CUDA/vLLM, NVML, AMD metrics, torch/training | Excluded; no Android-compatible runtime contract |
| MLX, Apple Foundation Models/Swift | Excluded; macOS-only |
| FAISS, ColBERT, sentence-transformers, datasets/pandas | Excluded; no mobile vector/research pipeline |
| sounddevice, soundfile, faster-whisper, PyAV, desktop ONNX | Excluded; no speech/audio feature |
| Docker, Playwright, shell/Node bridges, mining binaries | Excluded; Android sandbox cannot host desktop execution model |
| FastAPI, uvicorn, pydantic native dependencies | Replaced by in-process Java/Python bridge; no listening HTTP server |
| HTTPX, OpenAI/Anthropic/Google SDKs, aiohttp | Replaced with Python stdlib HTTPS/SSE protocol adapters |
| Click, Rich, Textual, psutil, desktop GUI/Tauri | Replaced by Android widgets and service lifecycle |
| Memory store, canonical types/registry/paths/utils | Vendored Python subset; only store/types/registry paths exercised |
| TOML/config/env injection, telemetry/channels/search | Mobile encrypted JSON config; no telemetry or environment key injection |

The full upstream package is **not** installed with `pip --no-deps` (that would
hide missing imports, not solve compatibility). The APK only ships the selected
subset and mobile adapter. No third-party pip requirements or first-run downloads
are needed for this profile. Chaquopy supplies CPython and ARM64 native bridge.

## Runtime

`MainActivity` binds to `AgentService`. A single executor initializes Python and
serializes backend work. Java calls `mobile_backend.Backend.chat` and receives
incremental token callbacks through `TokenSink`; UI updates are posted to the
main looper. On rotation the service retains runtime/request state and the new
activity attaches a listener. While a request runs, a started foreground service
keeps ownership if the activity leaves; it stops foreground mode when finished.

No UI-rendered HTML or exposed network bridge means prompts cannot invoke native
methods. Settings use the Android Keystore AES-GCM key with random IV per save;
only ciphertext is stored in private preferences. Draft text is included in this encrypted envelope. Chat SQLite and fact JSON are
private but **not application-level encrypted**; device file-based encryption
and sandboxing protect them. Backup is disabled. Configuration is read into
memory for each request; never logged or exported into process environment.
HTTPS is required, TLS verification is enabled and redirects are rejected to
prevent key forwarding. Cloud requests necessarily reveal sent prompts, up to 40 recent chat messages within a 24,000-character budget, and user memory to the selected provider/custom endpoint.

The user explicitly selects provider/model. Upstream discovery, automatic
heuristic/learned routing and tool execution are not enabled. This avoids
unintended cloud fallback and makes endpoint/privacy decisions visible. Each
provider adapter translates canonical message dictionaries and parses SSE; the
upstream `Message` type validates roles before persistent writes. Long-term
memory uses upstream `LocalFactStore`. Facts are manually entered in Settings;
automatic model-driven extraction/trust promotion is not enabled.

Private storage layout:

- `files/chat.sqlite3`: ordered user/assistant messages, multiple conversations, active-chat state, and automatic titles. Legacy message tables migrate to the first conversation.
- `files/memory.json` and `.lock` companion: upstream persistent facts.
- `shared_prefs/vault.xml`: AES-GCM-encrypted configuration envelope.
- Android Keystore: non-exported settings key.

On failure, submitted user messages can remain without an answer. Partial output
is saved on stream failure/cancel. UI errors are deliberately redacted so provider
response bodies and keys cannot leak into logs/toasts. Network read timeout is
60 seconds; Stop is cooperative between SSE events, not an instant socket abort.
No tool calls, attachments, token-count budgeting or unlimited-context guarantee.

## Android lifecycle limits

Permissions: INTERNET, ACCESS_NETWORK_STATE, FOREGROUND_SERVICE, FOREGROUND_SERVICE_DATA_SYNC and
POST_NOTIFICATIONS. Service is private/non-exported, starts from visible user
interaction, uses the dataSync type during finite cloud requests, and returns
START_NOT_STICKY. Android 15 timeouts stop foreground mode. No boot receiver,
unbounded daemon restart, battery exemption prompt or wake lock is used.

A foreground service **reduces** process eviction risk, but cannot prevent force
stop, OEM battery policy, network suspension or OS resource kills. Tasks are not
resumed after process death; committed chat/facts/settings persist. This port
supports background completion of chat requests, not general scheduled agents.

## Local inference / future full backend work

JNI/NDK llama.cpp integration is optional in the request and not included here.
Doing it safely requires a pinned llama.cpp build for arm64-v8a, model import via
Storage Access Framework, file/memory/mmap limits, context allocation policy,
cancellation and thermal tests. Never package desktop llama binaries or download
unverified executables. An HTTPS OpenAI-compatible llama.cpp endpoint works with
custom mode, but it is not embedded/offline inference.

A complete upstream agent port additionally needs audited Android-compatible tool
allowlists, explicit mobile permissions, a scheduler strategy such as WorkManager,
retrieval/storage replacements, and tests for each selected upstream component.
This project does not claim those features are available.


## 0.2.0 experience changes

History remains isolated by conversation ID. Memory is shared across conversations
and user-authored, not model extracted. Active conversation state survives process
restart; unsent draft is workspace-wide and saved on pause, not every keystroke.
Export is explicitly user-triggered and uses Android Storage Access Framework;
exported text is unencrypted and contains no settings/API-key envelope (but any
secrets the user typed into chat remain part of that chat).

Settings preflight and connectivity detection reject unsendable requests without
clearing the composer. Remote HTTP errors are mapped to app-authored redacted
messages; partial assistant text persists on timeout. No automatic retry is used
because it can cause duplicate billing. UI streaming frames are coalesced with one
pending callback; auto-scroll is suppressed when the user is away from the bottom.
Screenshots/recents previews are blocked with FLAG_SECURE. Night resource variants
follow system appearance. A character budget bounds context, not exact tokenizer
counts; provider-specific context limits may still require a new chat.

Preview debug signing keys are now cached by Actions. The original 0.1.0 signing
key was ephemeral and is not recoverable from the APK, so an uninstall/reinstall
may be required for that version. A stable release signing secret and protected
key backup are still necessary before production distribution. Cache is best-effort.
