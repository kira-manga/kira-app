package me.manga.kira.data.remote.di

import me.manga.kira.data.remote.ktor.sharedBaseOkHttpClient
import okhttp3.OkHttpClient
import org.koin.core.module.Module
import org.koin.core.qualifier.named

internal val baseOkHttpClientQualifier = named("base-okhttp")

internal actual fun Module.registerPlatformHttpPool() {
    single<OkHttpClient>(baseOkHttpClientQualifier) { sharedBaseOkHttpClient() }
}
