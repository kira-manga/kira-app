package me.manga.kira.presentation.common.componants.images

import me.manga.kira.reader.ReaderNativeBridge

internal actual fun clearPlatformNativeImageCaches() {
    ReaderNativeBridge.clearImageCaches()
}
