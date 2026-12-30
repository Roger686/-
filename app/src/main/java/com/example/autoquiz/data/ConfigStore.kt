package com.example.autoquiz.data

import android.content.Context
import com.example.autoquiz.model.DEFAULT_SHORT_ANSWER_PREFIX
import com.example.autoquiz.model.ModelConfig

class ConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("auto_quiz_config", Context.MODE_PRIVATE)

    fun load(): ModelConfig = ModelConfig(
        baseUrl = prefs.getString("base_url", "https://api.deepseek.com/v1") ?: "https://api.deepseek.com/v1",
        apiKey = prefs.getString("api_key", "") ?: "",
        modelId = prefs.getString("model_id", "deepseek-chat") ?: "deepseek-chat",
        enableVision = prefs.getBoolean("enable_vision", false),
        skipAnswered = prefs.getBoolean("skip_answered", true),
        auditAfterFinish = prefs.getBoolean("audit_after_finish", true),
        conciseShortAnswer = prefs.getBoolean("concise_short_answer", true),
        shortAnswerPrefix = prefs.getString("short_answer_prefix", DEFAULT_SHORT_ANSWER_PREFIX)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_SHORT_ANSWER_PREFIX
    )

    fun save(config: ModelConfig) {
        val cleanPrefix = config.shortAnswerPrefix.trim().ifBlank { DEFAULT_SHORT_ANSWER_PREFIX }
        prefs.edit()
            .putString("base_url", config.baseUrl.trim().trimEnd('/'))
            .putString("api_key", config.apiKey.trim())
            .putString("model_id", config.modelId.trim())
            .putBoolean("enable_vision", config.enableVision)
            .putBoolean("skip_answered", config.skipAnswered)
            .putBoolean("audit_after_finish", config.auditAfterFinish)
            .putBoolean("concise_short_answer", config.conciseShortAnswer)
            .putString("short_answer_prefix", cleanPrefix)
            .apply()
    }
}
