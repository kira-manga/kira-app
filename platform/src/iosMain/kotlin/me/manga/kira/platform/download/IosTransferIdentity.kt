package me.manga.kira.platform.download

/** Stable taskDescription identity, including the nonnegative page-index rule used after relaunch. */
internal data class IosTransferIdentity(
    val mangaId: Long,
    val chapterId: Long,
    val pageIndex: Int,
    val attemptToken: String,
    val api: String = "",
) {
    fun encode(): String {
        val safeApi = api.takeIf { it.isNotBlank() && '|' !in it }
        return if (safeApi == null) {
            "v2|$mangaId|$chapterId|$pageIndex|$attemptToken"
        } else {
            "v2|$mangaId|$chapterId|$pageIndex|$attemptToken|$safeApi"
        }
    }

    companion object {
        fun decode(description: String?): IosTransferIdentity? =
            description
                ?.split('|')
                ?.takeIf {
                    (it.size == COMPONENT_COUNT || it.size == COMPONENT_COUNT_WITH_API) && it[0] == "v2"
                }?.let { parts ->
                    val mangaId = parts[1].toLongOrNull()
                    val chapterId = parts[2].toLongOrNull()
                    val pageIndex = parts[3].toIntOrNull()?.takeIf { it >= 0 }
                    val token = parts[4].takeIf { TOKEN.matches(it) }
                    val api = if (parts.size == COMPONENT_COUNT_WITH_API) parts[5] else ""
                    if (mangaId != null && chapterId != null && pageIndex != null && token != null) {
                        IosTransferIdentity(mangaId, chapterId, pageIndex, token, api)
                    } else {
                        null
                    }
                }

        private const val COMPONENT_COUNT = 5
        private const val COMPONENT_COUNT_WITH_API = 6
        private val TOKEN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
