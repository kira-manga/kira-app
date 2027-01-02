package me.manga.kira.platform.download

/**
 * Optional control surface implemented by background download repositories so the iOS host
 * bridge can cooperatively cancel in-flight CPU work (preparation, CBZ finalization, retry
 * timers) when a `BGProcessingTask` or `BGContinuedProcessingTask` expiration handler fires,
 * without cancelling durable out-of-process `NSURLSession` transfers.
 */
interface IosBackgroundWorkController {
    suspend fun cancelInFlightBackgroundWork(timeoutMillis: Long = DEFAULT_CANCEL_TIMEOUT_MILLIS)

    companion object {
        const val DEFAULT_CANCEL_TIMEOUT_MILLIS: Long = 1_500L
    }
}
