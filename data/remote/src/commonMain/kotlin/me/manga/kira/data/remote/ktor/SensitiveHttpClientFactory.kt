package me.manga.kira.data.remote.ktor

import io.ktor.client.HttpClient

/**
 * Creates an isolated single-hop [HttpClient] for sensitive source protocols (`dilar-ecies-v16`).
 * Guarantees no automatic redirects, cookies, HTTP logging, retries, authentication callbacks,
 * or persistent response caching on every target platform.
 */
expect fun createSensitiveHttpClient(): HttpClient
