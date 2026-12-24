package sols.sync.agent

import android.content.Context

/** Who carries out what the user asks SockAI for. */
enum class AssistantChoice {
    /** Gemini Nano, on the phone. */
    NANO,

    /** The Antigravity CLI, on the computer. */
    ANTIGRAVITY;

    companion object {
        private const val KEY = "assistant"
        private fun prefs(context: Context) = context.getSharedPreferences("voice_prefs", Context.MODE_PRIVATE)

        fun get(context: Context): AssistantChoice =
            prefs(context).getString(KEY, null).let { saved -> entries.firstOrNull { it.name == saved } } ?: NANO

        fun set(context: Context, choice: AssistantChoice) = prefs(context).edit().putString(KEY, choice.name).apply()
    }
}
