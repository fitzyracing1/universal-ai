# Universal AI for Android

A native Android starter project for a local-first, model-independent AI runtime.

## Current implementation

- Android app shell and dashboard
- App-private local seed directory (`files/seeds`)
- JSON seed manifest discovery and validation
- Example seed installation
- Capability declarations are displayed in the local registry
- No automatic execution of seed code

## Build

Open this folder in Android Studio (Hedgehog or newer), allow Gradle sync, then run the `app` configuration on an Android device or emulator.

Requirements:
- Android Studio
- JDK 17
- Android SDK Platform 35
- Android Gradle Plugin 8.7.3

To create an APK in Android Studio: **Build → Build Bundle(s) / APK(s) → Build APK(s)**.

## Seed manifest format

Each seed is a folder under the app's private `files/seeds` directory containing `seed.json`:

```json
{
  "schema_version": 1,
  "id": "org.example.my-capability",
  "name": "My Capability",
  "version": "0.1.0",
  "capabilities": ["local.notes.read"],
  "permissions": [],
  "entrypoint": null
}
```

A manifest is descriptive metadata, not executable code. The current driver intentionally does not run seed code. A later runtime must add signature verification, dependency isolation, explicit permission grants, and a constrained execution interface before enabling executable extensions.

## Roadmap

1. Local Seed Driver: discovery, validation, registry, permission model.
2. Local memory: encrypted storage and user-controlled export/import.
3. Model Manager: local model inventory and runtime adapters.
4. Universal AI orchestration: model selection, tool routing, agent lifecycle.
5. Seed package format: signatures, compatibility declarations, dependency graph.
6. Optional network discovery/registry with explicit install approval.
7. APK release signing and distribution.

## Project status

This is source code for the initial Android foundation, not a compiled or signed APK. No model weights are bundled.


## Universal AI Core (added)

- `MemoryStore`: app-private SQLite conversation history.
- `ModelManager`: discovers local model manifest entries.
- `ReasoningEngine`: model-independent orchestration interface.
- `InferenceAdapter`: extension point for an actual on-device inference backend.
- `UniversalCore`: composition root connecting the components.

Important: this milestone does not bundle model weights or an inference backend.
The example model entry is a placeholder, not a functioning language model.
See `docs/ARCHITECTURE.md`.
