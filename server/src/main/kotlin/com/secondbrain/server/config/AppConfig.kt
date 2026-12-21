package com.secondbrain.server.config

data class AppConfig(
    val deepSeekApiKey: String,
    val deepSeekBaseUrl: String,
    val deepSeekModel: String,
    val corsAllowedHosts: List<String>,
    val databasePath: String = "data/secondbrain.db",
    val embeddingApiKey: String = "",
    val embeddingBaseUrl: String = "https://api.openai.com/v1",
    val embeddingModel: String = "text-embedding-3-small",
    val toolFailureInjection: Set<String> = emptySet(),
    val pendingTtlMinutes: Long = 10,
    val maxAgentSteps: Int = 14,
    val maxPendingActions: Int = 12,
    val inputCostPer1M: Double = 0.27,
    val outputCostPer1M: Double = 1.10,
    val maxLlmRetries: Int = 1,
    val llmRetryDelayMs: Long = 250,
    val internalApiToken: String = "",
    val observerUrl: String = "",
    // День 34: стоимость, лимиты и надёжность.
    val cheapModel: String = "deepseek-chat",
    val cheapInputCostPer1M: Double = 0.14,
    val cheapOutputCostPer1M: Double = 0.28,
    val llmTimeoutMs: Long = 30_000,
    val maxConcurrentLlmCalls: Int = 4,
    val llmQueueTimeoutMs: Long = 15_000,
    val cacheEnabled: Boolean = true,
    val cacheTtlMinutes: Long = 30,
    val ragTopK: Int = 3,
    val historyLimit: Int = 12,
    val maxMessageChars: Int = 4_000,
    val userRateLimitPerMinute: Int = 20,
    val userDailyLimitUsd: Double = 0.50,
    val dailyBudgetUsd: Double = 1.00,
    // День 35: демо-заметки для «Карты мозга» при старте (идемпотентно по заголовкам).
    val seedDemoNotes: Boolean = false,
) {
    val aiMode: String get() = if (deepSeekApiKey.isBlank()) "mock" else "live"
    val ragMode: String get() = if (embeddingApiKey.isBlank()) "lexical" else "embeddings+lexical"

    companion object {
        fun fromEnv(): AppConfig = AppConfig(
            deepSeekApiKey = System.getenv("DEEPSEEK_API_KEY").orEmpty().trim(),
            deepSeekBaseUrl = System.getenv("DEEPSEEK_BASE_URL")
                ?.takeIf { it.isNotBlank() }
                ?: "https://api.deepseek.com",
            deepSeekModel = System.getenv("DEEPSEEK_MODEL")
                ?.takeIf { it.isNotBlank() }
                ?: "deepseek-flash",
            corsAllowedHosts = System.getenv("CORS_ALLOWED_HOSTS")
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: DEFAULT_CORS_HOSTS,
            databasePath = System.getenv("DATABASE_PATH")
                ?.takeIf { it.isNotBlank() }
                ?: "data/secondbrain.db",
            embeddingApiKey = System.getenv("EMBEDDING_API_KEY").orEmpty().trim(),
            embeddingBaseUrl = System.getenv("EMBEDDING_BASE_URL")
                ?.takeIf { it.isNotBlank() }
                ?: "https://api.openai.com/v1",
            embeddingModel = System.getenv("EMBEDDING_MODEL")
                ?.takeIf { it.isNotBlank() }
                ?: "text-embedding-3-small",
            toolFailureInjection = System.getenv("TOOL_FAILURE_INJECTION")
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                ?: emptySet(),
            pendingTtlMinutes = System.getenv("PENDING_TTL_MINUTES")?.toLongOrNull() ?: 10,
            maxAgentSteps = System.getenv("MAX_AGENT_STEPS")?.toIntOrNull()?.coerceIn(1, 30) ?: 14,
            maxPendingActions = System.getenv("MAX_PENDING_ACTIONS")?.toIntOrNull()?.coerceIn(1, 30) ?: 12,
            inputCostPer1M = System.getenv("MODEL_INPUT_USD_PER_1M")?.toDoubleOrNull() ?: 0.27,
            outputCostPer1M = System.getenv("MODEL_OUTPUT_USD_PER_1M")?.toDoubleOrNull() ?: 1.10,
            maxLlmRetries = System.getenv("MAX_LLM_RETRIES")?.toIntOrNull()?.coerceIn(0, 5) ?: 1,
            llmRetryDelayMs = System.getenv("LLM_RETRY_DELAY_MS")?.toLongOrNull()?.coerceIn(0, 10_000) ?: 250,
            internalApiToken = System.getenv("INTERNAL_API_TOKEN").orEmpty().trim(),
            observerUrl = System.getenv("OBSERVER_URL").orEmpty().trim().trimEnd('/'),
            cheapModel = System.getenv("DEEPSEEK_CHEAP_MODEL")
                ?.takeIf { it.isNotBlank() }
                ?: "deepseek-chat",
            cheapInputCostPer1M = System.getenv("MODEL_CHEAP_INPUT_USD_PER_1M")?.toDoubleOrNull() ?: 0.14,
            cheapOutputCostPer1M = System.getenv("MODEL_CHEAP_OUTPUT_USD_PER_1M")?.toDoubleOrNull() ?: 0.28,
            llmTimeoutMs = (System.getenv("LLM_TIMEOUT_SECONDS")?.toDoubleOrNull()?.coerceIn(0.1, 300.0) ?: 30.0)
                .times(1000).toLong(),
            maxConcurrentLlmCalls = System.getenv("MAX_CONCURRENT_LLM_CALLS")?.toIntOrNull()?.coerceIn(1, 100) ?: 4,
            llmQueueTimeoutMs = System.getenv("LLM_QUEUE_TIMEOUT_MS")?.toLongOrNull()?.coerceIn(100, 300_000) ?: 15_000,
            cacheEnabled = System.getenv("RESPONSE_CACHE_ENABLED")?.lowercase()?.let { it != "false" && it != "0" } ?: true,
            cacheTtlMinutes = System.getenv("RESPONSE_CACHE_TTL_MINUTES")?.toLongOrNull()?.coerceIn(0, 7 * 24 * 60) ?: 30,
            ragTopK = System.getenv("RAG_TOP_K")?.toIntOrNull()?.coerceIn(1, 10) ?: 3,
            historyLimit = System.getenv("HISTORY_LIMIT")?.toIntOrNull()?.coerceIn(2, 50) ?: 12,
            maxMessageChars = System.getenv("MAX_MESSAGE_CHARS")?.toIntOrNull()?.coerceIn(100, 32_000) ?: 4_000,
            userRateLimitPerMinute = System.getenv("USER_RATE_LIMIT_PER_MINUTE")?.toIntOrNull()?.coerceIn(0, 10_000) ?: 20,
            userDailyLimitUsd = System.getenv("USER_DAILY_LIMIT_USD")?.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.50,
            dailyBudgetUsd = System.getenv("DAILY_BUDGET_USD")?.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 1.00,
            seedDemoNotes = System.getenv("SEED_DEMO_NOTES")?.lowercase()?.let {
                it == "true" || it == "1" || it == "yes"
            } ?: false,
        )

        private val DEFAULT_CORS_HOSTS = listOf(
            "localhost:8080",
            "localhost:8081",
            "127.0.0.1:8080",
            "127.0.0.1:8081",
            "10.0.2.2:8081",
        )
    }
}
