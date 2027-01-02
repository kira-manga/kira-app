package me.manga.kira

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MainActivityLaunchIntentGuardTest {
    @Test
    fun freshLaunchIntentIsHandled() {
        val intent =
            Intent(Intent.ACTION_VIEW, Uri.parse("https://kiramanga.me/add-repo?url=https://example.org/repo.json"))
        assertTrue(MainActivity.shouldHandleLaunchIntent(savedInstanceState = null, intent = intent))
    }

    @Test
    fun recentsHistoryRelaunchIntentIsIgnored() {
        val intent =
            Intent(Intent.ACTION_VIEW, Uri.parse("https://kiramanga.me/add-repo?url=https://example.org/repo.json"))
                .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        assertFalse(MainActivity.shouldHandleLaunchIntent(savedInstanceState = null, intent = intent))
    }

    @Test
    fun activityRecreationIntentIsIgnored() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://kiramanga.me/activate"))
        assertFalse(MainActivity.shouldHandleLaunchIntent(savedInstanceState = Bundle(), intent = intent))
    }
}
