// Copyright (c) 2026 Joshua Almeida
package ai.universal.core.exec

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.mozilla.javascript.Context
import org.mozilla.javascript.ScriptableObject

/**
 * JavaScript via Mozilla Rhino in interpreted mode (works on Android, no JIT/dex needed).
 * Scripts see `vars` (a JSON copy of the script variables, as a JS object), `log(msg)`
 * and `ua.run(actionJson)` which runs any built-in action through the executor (logged).
 * The value of the last expression is returned as text.
 */
object JsRunner {
    class Bridge(private val runAction: (String) -> String, private val logs: MutableList<String>) {
        fun run(actionJson: String): String = runAction(actionJson)
        fun log(msg: Any?) { logs += msg.toString() }
    }

    fun run(code: String, vars: Map<String, JsonElement>, runAction: (String) -> String): JsonElement {
        val cx = Context.enter()
        try {
            @Suppress("DEPRECATION")
            cx.optimizationLevel = -1
            cx.languageVersion = Context.VERSION_ES6
            val scope = cx.initStandardObjects()
            val logs = mutableListOf<String>()
            val bridge = Bridge(runAction, logs)
            ScriptableObject.putProperty(scope, "ua", Context.javaToJS(bridge, scope))
            val varsJson = Json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(),
                kotlinx.serialization.json.JsonObject(vars))
            cx.evaluateString(scope, "var vars = JSON.parse(${JsonPrimitive(varsJson)});" +
                "function log(m){ ua.log(String(m)); }", "prelude", 1, null)
            val result = cx.evaluateString(scope, code, "seed.js", 1, null)
            val text = if (result == null || result is org.mozilla.javascript.Undefined) "" else Context.toString(result)
            return kotlinx.serialization.json.buildJsonObject {
                put("result", JsonPrimitive(text))
                put("logs", kotlinx.serialization.json.JsonArray(logs.map { JsonPrimitive(it) }))
            }
        } finally {
            Context.exit()
        }
    }
}
