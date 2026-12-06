package ai.universal.runtime

import android.content.Context
import ai.universal.core.llm.ChatSettings

/** App settings for the OpenAI-compatible adapter (stored in app-private SharedPreferences). */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("universal_ai_settings", Context.MODE_PRIVATE)

    var baseUrl: String
        get() = prefs.getString("base_url", "") ?: ""
        set(v) = prefs.edit().putString("base_url", v.trim()).apply()

    var apiKey: String
        get() = prefs.getString("api_key", "") ?: ""
        set(v) = prefs.edit().putString("api_key", v.trim()).apply()

    var model: String
        get() = prefs.getString("model", "gpt-4o-mini") ?: "gpt-4o-mini"
        set(v) = prefs.edit().putString("model", v.trim()).apply()

    val chat: ChatSettings get() = ChatSettings(baseUrl, apiKey, model)
    val hasRemoteModel: Boolean get() = baseUrl.isNotBlank()
}
