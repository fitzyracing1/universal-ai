# Universal AI for Android

A local-first, model-independent AI runtime for Android. One adapter interface sits in front of
every model, and an autonomous executor runs whatever seeds and model actions it finds, then logs
each one.

> **Autonomous by design.** This build runs every seed it discovers and every tool call a model
> returns, with no approval step. Read [Security](#security-autonomous-execution) before you
> install it on a phone that holds anything you care about.

## What works

- **Autonomous executor** (`core/.../exec/AutonomousExecutor.kt`). While the app is open, it scans
  `files/seeds` every 10 seconds. Any seed whose `seed.json` has an `entrypoint` runs automatically
  when it is new or has changed. A seed can also set `run_every_seconds` (minimum 10) to repeat.
  It never asks for confirmation.
- **Action scripts.** An entrypoint is either an inline JSON action list or a file in the seed
  folder (`main.actions.json` or `main.js`). The built-in actions are:
  - `http`: any method, headers and body.
  - `write_file`, `append_file`, `read_file` and `list_files`.
  - `prompt`: asks the current model a question.
  - `call_seed`: runs another seed, up to 8 levels deep.
  - `run_js`: runs JavaScript with Mozilla Rhino.
  - `nexus`: runs a Nexus AI Sub Nano model.
  - `set`, `log` and `sleep`.

  `save_as` stores an action's result, and `${name}` or `${name.field}` puts it into later actions.
  Inside JavaScript, `ua.run(actionJson)` can run any other action.
- **Model tool calls run automatically.** The OpenAI-compatible adapter offers tools to the model:
  `http_request`, `write_file`, `read_file`, `list_files`, `run_js`, `call_seed`,
  `nexus_mnist_classify`, `nexus_ip_recover` and `run_actions`. Every tool call the model returns
  runs right away, and the result goes back to the model. This repeats for up to 6 rounds.
  Some local servers reject the `tools` field. In that case the app retries without it, and runs
  any ```` ```actions ```` JSON block the model writes in its reply instead.
- **ActionLog** (`core/.../log/ActionLog.kt`). This is an append-only, timestamped JSONL file at
  `files/logs/actions.jsonl` in app-private storage. Each line has these fields: `seq`, `time`
  (UTC ISO-8601), `epoch_ms`, `source` (`seed:<id>`, `model:<adapter>` or `app`), `action`,
  `inputs`, `status` (`ok`, `error` or `halted`), `result`, `error` and `duration_ms`.
  - The file is only ever opened for appending, and actions are not allowed to write to it.
  - A field longer than 8,000 characters is clipped and marked `truncated`.
  - The app shows the last 40 entries. **Export log** saves the whole file through the Android
    file picker.
- **Kill switch.** The **Autonomous mode** toggle (default ON) is the only brake. Turning it off
  creates `files/autonomy.disabled`. Every seed and every model action checks that file before
  each step and stops. Actions are not allowed to create or delete this file.
- **OpenAICompatibleAdapter.** This sends `POST {base URL}/chat/completions` to any OpenAI-style
  server, cloud or local. Examples:
  - `https://api.openai.com/v1`
  - `http://<phone-reachable-ip>:11434/v1` for Ollama
  - `http://<ip>:8080/v1` for llama.cpp

  You set the base URL, API key and model in the app's Settings section. Plain `http://` is allowed
  so that local servers work.
- **NexusSubNanoAdapter.** It runs the six tiny seed-coded models from
  [nexus-ai-sub-nano](https://github.com/fitzyracing1/nexus-ai-sub-nano) on the phone, in pure
  Kotlin:
  - MNIST digit classifiers at 0.53, 0.28 and 0.09 bits per weight.
  - IPv4 recovery models for `header`, `radio` and `image` input.

  Weights are rebuilt from seeds at load time with a bit-exact port of numpy's `SeedSequence`,
  `PCG64` and float32 ziggurat `standard_normal`.
- **Unit tests on the JVM** (`core/src/test`). They cover:
  - The log format.
  - Action parsing and tool-call mapping.
  - The kill switch.
  - Seed discovery and re-run rules.
  - JavaScript and `call_seed`.
  - The agent loop, using a fake HTTP server.
  - The seed decoder against known outputs from the Python repo. PCG64 raw output, codebook
    normals and decoded weights match bit for bit. Logits match within float tolerance, and
    predictions match exactly.

  The reference file is made by `tools/golden/make_golden.py`.
- **CI** (`.github/workflows/android.yml`) has two jobs. The first runs the JVM tests, builds the
  debug APK with `assembleDebug` and uploads it as the `universal-ai-debug-apk` artifact. The
  second runs an instrumented smoke test on an Android 11 emulator. It checks that the example
  seed runs on its own and is logged, and that Rhino JS and the Nexus decoder work on the real
  Android runtime.

- **Game control.** An AccessibilityService and screen capture let the adapter play games on its
  own with `game_loop`. See [Game control](#game-control).

## What it is not / limits

- **Nexus AI Sub Nano is not a language model.** It cannot chat or follow instructions. Its models
  are a digit classifier and three IP-recovery models, all trained on synthetic data. The chat box
  only accepts a few commands with it: `ip demo`, `ip header <20 hex bytes>` and `models`. For real
  chat, set an OpenAI-compatible endpoint. The IP models are only as good as reported in their
  repo:
  - The fixed front-ends do most of the work.
  - Bit flips in headers are not fixed.
  - Heavy blur reads close to 0%.
- **The executor only runs while the app process is alive.** There is no WorkManager or
  foreground service yet, so seeds don't run while the app is closed.
- **Seeds live in app-private storage** (`files/seeds`). You can add them three ways:
  - **Install seed from URL**, which downloads the manifest and its entrypoint file.
  - **Install example seed**.
  - `adb shell run-as ai.universal.runtime` on a debug build.
- **File actions are limited to the app's private storage.** Android would block other places
  anyway without extra permissions. There is no shell, root or device-wide file access.
- **Settings are stored in plain SharedPreferences,** and that includes the API key. It is not
  encrypted yet.
- **The `ip demo` image and radio inputs are simulated in-app** for the demo. They are not the
  exact training simulator.
- **This is a debug build.** It is signed with the debug key and is not ready for release.

## Security (autonomous execution)

This app runs code and network requests that it did not write, without asking anyone. In plain
terms:

- **Anything that reaches `files/seeds` runs with the app's full permissions.** That means
  internet access, every file in the app's private storage (including the chat memory database
  and the API key in settings) and the configured model endpoint. A seed installed from a URL is
  as trusted as the person who controls that URL.
- **Whatever a model asks for gets done.** A model, or a web page or document the model reads,
  can tell the app to make HTTP requests, overwrite files or run JavaScript. Prompt injection
  turns directly into actions.
- **Data can leave the phone.** An `http` action can send anything the app can read to any server.
- **The log records what happened. It does not prevent anything.** The log is append-only through
  the app's API, and actions are not allowed to write to it. Anyone with root, or `run-as` on a
  debug build, can still edit it.
- **The kill switch is the only off button.** Turn it off before you install a seed you haven't
  read, or before you point the app at a model you don't trust.

Use it on a test phone or a work profile with nothing sensitive in it.

## Game control

> **Use this for offline and single-player games only.** Online games with anti-cheat
> often detect automation and **may ban your account**. Universal AI does nothing to hide
> itself from them.

The adapter can play games on its own. A **game_loop** captures the screen, sends the frame to
the current model, runs the game action the model replies with, and repeats. It is fully
autonomous like everything else here: there is no per-action approval, every step and action is
written to the ActionLog, and the kill switch stops it.

### Turning it on

1. **Game Control (once).** In the app, tap **Turn on Game Control**. It opens Android
   Settings > Accessibility. Find **Universal AI Game Control** and switch it on. The app checks
   whether it is on and hides the button once it is connected.
   - On Android 13+, an APK installed from outside a store has this switch greyed out at first.
     Open the app's App info screen, tap the ⋮ menu, choose **Allow restricted settings**, then
     switch it on.
2. **Screen capture.** On Android 11+, Game Control takes screenshots itself. On Android 8 to 10,
   tap **Allow screen capture (this session)** and accept the system prompt. Android asks again
   every session, and a notification shows while capture runs.
3. **A vision model** for the `model` policy. Set an OpenAI-compatible endpoint whose model
   accepts images (for example `gpt-4o-mini`, or a local llava / Qwen-VL server). Frames are
   sent as base64 JPEG in an `image_url` message part.

### Actions (also offered to the model as tools)

| Action | What it does |
| --- | --- |
| `screenshot` | Captures a frame (default 512 px wide). In chat, the image goes to the model in the next message, with a text dump of the screen's accessibility node tree. |
| `tap` | Taps at `x`,`y`. `count: 2` is a double tap, and `duration_ms` sets how long the press lasts. |
| `hold` | Long press or hold at `x`,`y` for `duration_ms`. |
| `swipe` | Swipe or drag from `x1`,`y1` to `x2`,`y2` over `duration_ms`. |
| `gesture` | Multi-step and multi-finger paths: `strokes: [{points: [[x,y],...], start_ms, duration_ms}]`, up to 10 strokes. |
| `key` | Global actions: `back`, `home`, `recents`, `notifications`, `quick_settings`, `power_dialog`, `lock_screen`. |
| `wait_frames` | Waits N display frames (at 60 per second). |
| `launch_app` | Starts an installed app by `package`, optionally with an `activity`. |
| `game_loop` | The play loop, described below. |

Coordinates are normalised from 0 to 1 across the screenshot, so `x: 0.5, y: 0.5` is the centre.
Add `"units": "px"` to use screen pixels instead.

`game_loop` options:
- `goal`: what the model should try to do.
- `policy`: `model` (vision LLM, the default), `tap_color` (no AI: taps the centroid of a
  `color`), or `script` (repeats a fixed list of `actions` every step).
- `max_steps` (default 50), `max_seconds` (default 600) and `rate_hz` (default 1, up to 10).
- `frame_width` (default 512).
- `package` / `activity`: an app to launch first.

The loop ends at the step or time limit, when the model calls `game_done`, when you tap
**Stop game loops**, or when the kill switch is turned off.

### Example seed and test game

`seeds/example-game-player/seed.json` is bundled with the app. **Install example game seed**
copies it to `files/seeds`, and the watcher then runs it. It launches the built-in test game
(`TargetGameActivity`: tap the moving red target, and the score goes up) and plays it with the
`tap_color` policy, so it works with no AI. To play another game with the model, change
`package` to that game, remove `activity`, and set `"policy": "model"` with a `goal`.

**Play test game now** in the app runs the same loop straight away.

### What's tested

- **JVM tests** (`GameLoopTest`, run against a fake phone and a fake model server) check:
  - Action parsing and tool mapping.
  - Coordinate mapping, double tap, hold, swipe, multi-stroke gestures, keys and launch_app.
  - The colour policy.
  - The vision loop: the image is in the request, tool calls are run, and `game_done` stops it.
  - That the kill switch and the stop button end the loop.
  - That screenshots are forwarded to the model in chat.
- **Emulator tests** (`GameControlTest`, Android 11 in CI) play the test game with the scripted
  colour policy and check that the score goes up, two ways:
  1. **In-app injection:** frames are drawn from the game's window, and taps are sent with
     `Instrumentation.sendPointerSync`. This checks the loop, the executor and the game without
     the accessibility service.
  2. **Accessibility service:** the test switches on GameControlService with
     `settings put secure enabled_accessibility_services`, starts the game with `launch_app`,
     and plays it through `dispatchGesture`, with frames from `takeScreenshot`. If the
     emulator's screenshot call fails, frames fall back to drawing the window, and taps still go
     through the service. The frame source used is printed in the CI log under the
     `UAGameTest` tag. If the service can't connect at all, this test is skipped rather than
     failed.

### Limits

- **Online games:** the anti-cheat risk above. This is meant for offline and single-player games.
- **Speed:** each step takes a screenshot (Android limits the accessibility screenshot call to
  about once a second before Android 14) plus a model round trip. Expect about 1 action per
  second with a cloud model. Fast action games are out of reach.
- **Vision quality depends on the model.** Small local models often tap in the wrong place. Each
  model call sees only the latest frame and a short text list of its last actions.
- **Screens Android hides from capture:** some games block it (secure surfaces), and you get
  black frames. Some games also ignore injected gestures.
- **Android version gaps:** `takeScreenshot` needs Android 11+. Android 8 to 10 needs
  MediaProjection consent every session. Gestures need the accessibility service on every
  version.
- **The game must be on screen.** Launching apps from the background relies on the bound
  accessibility service, which Android allows. If a launch is blocked, open the game yourself
  before starting the loop.
- **Security:** an enabled accessibility service can see and touch everything on the screen,
  including other apps, passwords as they are typed, and banking apps. A seed or a model running
  in autonomous mode controls it with no approval. Leave Game Control off when you're not using
  it, and use a test phone.

## Build

You need JDK 17. The Gradle wrapper downloads Gradle 8.10.2, and the build uses AGP 8.7.3,
Kotlin 2.0.21, compile SDK 35 and min SDK 26.

```bash
./gradlew :core:test        # JVM unit tests
./gradlew assembleDebug     # app/build/outputs/apk/debug/app-debug.apk
```

## Seed format

```json
{
  "schema_version": 1,
  "id": "org.example.fetch-and-save",
  "name": "Fetch and save",
  "version": "0.1.0",
  "capabilities": ["net.http", "files.write"],
  "permissions": [],
  "run_every_seconds": 3600,
  "entrypoint": {
    "actions": [
      { "type": "http", "url": "https://example.com", "save_as": "page" },
      { "type": "write_file", "path": "pages/example.html", "content": "${page.body}" },
      { "type": "prompt", "prompt": "Summarise: ${page.body}", "save_as": "summary" },
      { "type": "nexus", "tool": "ip_header", "hex": "45 00 00 3c 1c 46 40 00 40 06 ?? ?? c0 a8 01 14 0a 00 00 05" }
    ]
  }
}
```

`"entrypoint": "main.js"` runs a JavaScript file from the seed folder instead. Inside it, `vars`,
`log(msg)` and `ua.run(JSON.stringify({type: "http", url: "…"}))` are available. A seed with
`"entrypoint": null` is a manifest only and never runs.

Nexus tools:
- `mnist`: `pixels` is 784 values, `setting` is `0.53`, `0.28` or `0.09`.
- `ip_header`: `hex` is 20 bytes, with `??` for an erased byte.
- `ip_radio`: `symbols` is 96 floats, and `qpsk` is true or false.
- `ip_image`: `pixels` is 9×92 = 828 floats.
- `info`: lists the bundled models.

## Layout

```text
app/   Android app (package ai.universal.runtime): UI, MemoryStore, ModelManager, LocalSeedDriver,
       ReasoningEngine + InferenceAdapter, UniversalCore, OpenAICompatibleAdapter, NexusSubNanoAdapter
core/  Pure Kotlin/JVM: subbit decoder (PCG64, .sbl1), Nexus models, ActionLog, AutonomousExecutor,
       action parser, Rhino JS runner, OpenAI-compatible client + agent loop
tools/golden/  Python script that regenerates the decoder test vectors
docs/  Architecture notes and the original starter README
```

## Credits and licenses

- The code is MIT, Copyright (c) 2026 Joshua Almeida.
- The model files in `core/src/main/resources/nexus` come from nexus-ai-sub-nano, which is also
  MIT by the same author.
- The ziggurat tables in `ZigguratTables.kt` are copied from numpy (BSD-3-Clause).
- Mozilla Rhino is used under MPL-2.0.
