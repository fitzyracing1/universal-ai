# Universal AI Core Architecture

```text
Android UI (MainActivity)
   |
UniversalCore
   +-- LocalSeedDriver  -> app-private /files/seeds/*/seed.json (listing, install)
   +-- ModelManager     -> app-private /files/models/*/model.json
   +-- MemoryStore      -> SQLite conversation history
   +-- Settings         -> base URL / API key / model (SharedPreferences)
   +-- KillSwitch       -> /files/autonomy.disabled (absent = autonomous)
   +-- ActionLog        -> /files/logs/actions.jsonl (append-only JSONL)
   +-- AutonomousExecutor (core)
   |      +-- seed watcher: runs new/changed seeds every 10 s, no approval
   |      +-- actions: http, files, prompt, call_seed, run_js (Rhino), nexus, set, log, sleep
   |      +-- game actions: screenshot, tap, swipe, hold, gesture, key, wait_frames, launch_app, game_loop
   |             +-- GameController = AndroidGameController
   |                    +-- GameControlService (AccessibilityService: dispatchGesture, global actions,
   |                    |                       node tree, takeScreenshot on API 30+)
   |                    +-- ScreenCaptureService (MediaProjection frames, consent each session)
   +-- ReasoningEngine  -> InferenceAdapter (routes per settings)
                              +-- OpenAICompatibleAdapter -> AgentLoop: tool calls -> executor
                              +-- NexusSubNanoAdapter     -> nexus actions -> executor
```

## Current status

- Memory: implemented with app-private SQLite.
- Model manager: local manifest inventory, plus registration of the bundled Nexus models.
- Inference:
  - Any OpenAI-compatible endpoint, with tool calls run automatically.
  - On-device Nexus AI Sub Nano classifiers. These are not LLMs.
- Seed driver and executor: seeds with an entrypoint run automatically and are logged.
- Background: the executor runs only while the app process is alive.

## Next engineering tasks

1. WorkManager or a foreground service, so seeds run while the app is closed.
2. Encrypted settings and memory, and an encrypted or signed log.
3. Streaming responses and cancellation.
4. Optional per-seed allow-lists for anyone who wants guard rails. This build ships without them,
   on purpose.
