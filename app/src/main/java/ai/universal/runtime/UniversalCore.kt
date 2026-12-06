package ai.universal.runtime

import android.content.Context

/** Composition root for the model-independent Universal AI core. */
class UniversalCore(context: Context) {
    val memory = MemoryStore(context)
    val models = ModelManager(context)
    val seeds = LocalSeedDriver(context)
    val reasoning = ReasoningEngine(memory)
}
