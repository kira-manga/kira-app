package me.manga.kira.presentation.features.download.domain.clean

import io.ktor.client.HttpClient
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.platform.media.PageBytePolicy
import me.manga.kira.platform.media.PageMediaInspector

/**
 * Inputs for one bounded HTTP page-transfer boundary: an uncached client, host-trust policy, and
 * its publication checks. Engines retain their existing client guard and cancellation/temporary-
 * file ownership. The byte ceiling defaults to [PageBytePolicy] and host trust fails closed when
 * unspecified.
 */
class PageDownloadTransfer(
    val httpClient: HttpClient,
    val mediaInspector: PageMediaInspector,
    val pageBytePolicy: PageBytePolicy = PageBytePolicy(),
    val hostTrust: SourceHostTrust = SourceHostTrust { _, _ -> false },
)
