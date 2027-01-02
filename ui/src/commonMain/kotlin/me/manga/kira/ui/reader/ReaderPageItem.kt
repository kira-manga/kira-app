package me.manga.kira.ui.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.PlatformContext
import coil3.compose.LocalPlatformContext
import coil3.compose.SubcomposeAsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.maxBitmapSize
import me.manga.kira.core.error.AppError
import me.manga.kira.core.identity.CanonicalUrlNormalizer
import me.manga.kira.domain.model.reader.Page
import me.manga.kira.domain.model.reader.PageDownloadProgress
import me.manga.kira.domain.model.reader.PageProgressHandle
import me.manga.kira.ui.common.classifyPageLoadThrowable
import me.manga.kira.ui.common.rememberAppErrorMessageResolver
import me.manga.kira.ui.generated.resources.Res
import me.manga.kira.ui.generated.resources.action_open_in_browser
import me.manga.kira.ui.generated.resources.failed_to_load_image
import me.manga.kira.ui.generated.resources.retry
import me.manga.kira.ui.reader.internal.applyReaderDecoderHints
import me.manga.kira.ui.reader.internal.readerDecodeMaxBitmapSize
import me.manga.kira.ui.theme.LocalSpacing
import org.jetbrains.compose.resources.stringResource

@Composable
@Suppress("FunctionNaming", "LongParameterList", "ktlint:standard:function-naming")
internal fun ReaderPageItem(
    page: Page,
    screenHeightDb: Dp,
    onOpenInWebView: () -> Unit,
    progress: PageDownloadProgress,
    progressHandle: PageProgressHandle?,
    modifier: Modifier = Modifier.fillMaxWidth(),
    contentScale: ContentScale = ContentScale.FillWidth,
    sourceApi: String? = null,
    chapterCanonicalKey: String? = null,
    pageIndex: Int? = null,
    errorMessages: (AppError) -> String = rememberAppErrorMessageResolver(),
) {
    // Coil's Compose model equality ignores request Extras. An ownership-only change, manual Retry
    // tap, or return from WebView CF solver must still cancel the old painter and execute a fresh
    // request through CoilSourceHeaderInterceptor so newly captured cookies replace stale headers.
    val headerRefreshKey = LocalReaderHeaderRefreshKey.current
    var retryNonce by remember(page.url, sourceApi) { mutableIntStateOf(0) }
    key(progressHandle, sourceApi, headerRefreshKey, retryNonce) {
        val request = rememberReaderPageRequest(page, progressHandle, sourceApi, chapterCanonicalKey, pageIndex)
        SubcomposeAsyncImage(
            model = request,
            contentDescription = null,
            modifier = modifier,
            contentScale = contentScale,
            loading = { ReaderPageLoading(screenHeightDb, progress) },
            error = { errorState ->
                val detailMessage =
                    classifyPageLoadThrowable(errorState.result.throwable)?.let(errorMessages)
                ReaderPageError(
                    screenHeightDb = screenHeightDb,
                    message = detailMessage ?: stringResource(Res.string.failed_to_load_image),
                    onRetry = { retryNonce++ },
                    onOpenInWebView = onOpenInWebView,
                )
            },
        )
    }
}

@Composable
private fun rememberReaderPageRequest(
    page: Page,
    progressHandle: PageProgressHandle?,
    sourceApi: String?,
    chapterCanonicalKey: String?,
    pageIndex: Int?,
): ImageRequest {
    val context = LocalPlatformContext.current
    val windowWidthPx = LocalWindowInfo.current.containerSize.width
    return remember(page.url, page.headers, windowWidthPx, progressHandle, sourceApi, chapterCanonicalKey, pageIndex) {
        buildReaderPageRequest(
            context = context,
            page = page,
            windowWidthPx = windowWidthPx,
            progressHandle = progressHandle,
            sourceApi = sourceApi,
            chapterCanonicalKey = chapterCanonicalKey,
            pageIndex = pageIndex,
        )
    }
}

@Suppress("LongParameterList")
internal fun buildReaderPageRequest(
    context: PlatformContext,
    page: Page,
    windowWidthPx: Int,
    progressHandle: PageProgressHandle? = null,
    sourceApi: String? = null,
    chapterCanonicalKey: String? = null,
    pageIndex: Int? = null,
): ImageRequest {
    val headers =
        NetworkHeaders
            .Builder()
            .apply {
                page.headers.forEach { (key, value) -> add(key, value) }
            }.build()
    val cacheKey = readerPageCacheKey(sourceApi, page.url, chapterCanonicalKey, pageIndex)
    return ImageRequest
        .Builder(context)
        .data(page.url)
        .httpHeaders(headers)
        .sourceImageApi(sourceApi)
        .pageProgressHandle(progressHandle)
        .apply {
            if (cacheKey != null) {
                memoryCacheKey(cacheKey)
                diskCacheKey(cacheKey)
            }
        }.maxBitmapSize(readerDecodeMaxBitmapSize(windowWidthPx))
        .applyReaderDecoderHints()
        .build()
}

private fun readerPageCacheKey(
    sourceApi: String?,
    pageUrl: String,
    chapterCanonicalKey: String?,
    pageIndex: Int?,
): String? {
    val api = sourceApi?.takeIf { it.isNotBlank() }
    val isHttp =
        pageUrl.startsWith("http://", ignoreCase = true) ||
            pageUrl.startsWith("https://", ignoreCase = true)
    return when {
        api == null || !isHttp -> null
        !chapterCanonicalKey.isNullOrBlank() && pageIndex != null -> "page:$api:$chapterCanonicalKey:$pageIndex"
        else -> "page:$api:${CanonicalUrlNormalizer.canonicalMediaPath(pageUrl)}"
    }
}

@Composable
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
private fun ReaderPageLoading(
    screenHeightDb: Dp,
    progress: PageDownloadProgress,
) {
    val fraction = (progress as? PageDownloadProgress.InProgress)?.fraction
    Box(
        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = screenHeightDb),
        contentAlignment = Alignment.Center,
    ) {
        if (fraction != null) {
            CircularProgressIndicator(progress = { fraction.coerceIn(0f, 1f) })
        } else {
            CircularProgressIndicator()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
private fun ReaderPageError(
    screenHeightDb: Dp,
    message: String,
    onRetry: () -> Unit,
    onOpenInWebView: () -> Unit,
) {
    val spacing = LocalSpacing.current
    Box(
        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = screenHeightDb),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = spacing.lg),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(spacing.md),
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ReaderBorderedPrimaryButton(stringResource(Res.string.retry), onRetry)
                ReaderBorderedPrimaryButton(stringResource(Res.string.action_open_in_browser), onOpenInWebView)
            }
        }
    }
}

/** Accessible primary action button in the per-page error state. */
@Composable
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
private fun ReaderBorderedPrimaryButton(
    text: String,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = Modifier.defaultMinSize(minHeight = 48.dp),
        shape = RoundedCornerShape(16.dp),
        colors =
            ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
        elevation = ButtonDefaults.buttonElevation(defaultElevation = 4.dp),
        contentPadding = PaddingValues(vertical = 8.dp, horizontal = 28.dp),
    ) {
        Text(text)
    }
}
