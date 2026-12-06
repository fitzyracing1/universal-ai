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
