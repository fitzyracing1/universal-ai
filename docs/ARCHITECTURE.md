# Universal AI Core Architecture

```text
Android UI
   |
UniversalCore
   +-- LocalSeedDriver  -> app-private /files/seeds/*/seed.json
   +-- ModelManager     -> app-private /files/models/*/model.json
   +-- MemoryStore      -> SQLite conversation history
   +-- ReasoningEngine  -> InferenceAdapter interface
                              +-- future local model backends
```

## Current status

- Memory: implemented with app-private SQLite.
- Model manager: implemented as a local manifest inventory.
- Reasoning engine: orchestration interface implemented.
- Inference: **not yet implemented**. The app deliberately reports when no
  model backend is connected instead of pretending to run a model.
- Seed driver: discovers and validates manifests; does not execute seed code.

## Next engineering tasks

1. Select a supported on-device inference backend and Android-compatible model format.
2. Implement an `InferenceAdapter` with cancellation, token streaming, and memory limits.
3. Add model download/import with checksum verification and user approval.
4. Encrypt sensitive memory and add export/delete controls.
5. Add signed seed packages, permission review, and isolated execution.
