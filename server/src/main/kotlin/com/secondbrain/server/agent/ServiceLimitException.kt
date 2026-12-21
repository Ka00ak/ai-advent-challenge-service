package com.secondbrain.server.agent

/**
 * Понятный отказ при исчерпании лимитов: HTTP 429 + ApiError(code, message)
 * и заголовок Retry-After.
 */
class ServiceLimitException(
    val code: String,
    override val message: String,
    val retryAfterSeconds: Long,
) : RuntimeException(message)
