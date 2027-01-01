package me.manga.kira.sources.contracts

/** Structured error for HTTP 429/503 responses carrying an optional bounded integer Retry-After delay. */
class SourceCatalogRateLimitedException(
    val statusCode: Int,
    val retryAfterSeconds: Long?,
    message: String,
) : IllegalStateException(message)
