package me.manga.kira.ui.reader

import androidx.compose.runtime.compositionLocalOf
import coil3.Extras
import coil3.getExtra
import coil3.request.ImageRequest

/**
 * Monotonic counter bumped when the user returns from an in-app WebView session (e.g. solving
 * Cloudflare on a failed reader page) so [ReaderPageItem] re-runs Coil requests with fresh headers.
 */
val LocalReaderHeaderRefreshKey = compositionLocalOf { 0 }

private val sourceImageApiKey = Extras.Key<String?>(null)

/**
 * Tags a Coil [ImageRequest] with the owning source API so the composition root's
 * `CoilSourceHeaderInterceptor` can enforce per-source host trust before sending sensitive headers.
 */
fun ImageRequest.Builder.sourceImageApi(api: String?): ImageRequest.Builder =
    apply {
        extras[sourceImageApiKey] = api?.takeIf { it.isNotBlank() }
    }

/** Source API owning this image request, or null when unspecified. */
val ImageRequest.sourceImageApi: String?
    get() = getExtra(sourceImageApiKey)

/** Source API owning this request's [Extras], or null when unspecified. */
val Extras.sourceImageApi: String?
    get() = this[sourceImageApiKey]
