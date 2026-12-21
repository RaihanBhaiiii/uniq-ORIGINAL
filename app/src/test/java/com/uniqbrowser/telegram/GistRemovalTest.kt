package com.uniqbrowser.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards the migration from GitHub Gist sync to Telegram Cloud Sync.
 * Gradle runs unit tests from the app module directory; the helper also works
 * from the repository root.
 */
class GistRemovalTest {

    private fun appFile(relative: String): File {
        val direct = File(relative)
        if (direct.exists()) return direct
        return File("app", relative)
    }

    private fun read(relative: String): String = appFile(relative).readText()

    @Test
    fun oldGistSyncSourcesAreRemoved() {
        val removed = listOf(
            "src/main/java/com/uniqbrowser/sync/BrowserSyncManager.kt",
            "src/main/java/com/uniqbrowser/sync/GitHubClient.kt",
            "src/main/java/com/uniqbrowser/sync/SendHistory.kt",
            "src/main/java/com/uniqbrowser/sync/SyncCrypto.kt",
            "src/main/java/com/uniqbrowser/sync/SyncWorker.kt"
        )
        removed.forEach { path ->
            assertFalse("$path must be removed", appFile(path).exists())
        }
        assertTrue("ProfileStore stays", appFile("src/main/java/com/uniqbrowser/sync/ProfileStore.kt").exists())
        assertFalse("Cloudflare OAuth worker must be removed", File("cloudflare").exists() || File("../cloudflare").exists())
        assertFalse("Old Gist sync doc must be removed", File("docs/SYNC_1.5.md").exists() || File("../docs/SYNC_1.5.md").exists())
    }

    @Test
    fun browserActivityHasNoGistOrOAuthSyncReferences() {
        val activity = read("src/main/java/com/uniqbrowser/BrowserActivity.kt")
        val forbidden = listOf(
            "BrowserSyncManager",
            "GitHubClient",
            "SendHistory",
            "SyncCrypto",
            "SyncWorker.enqueueNow",
            "import com.uniqbrowser.sync.SyncWorker",
            "github.com/login/device",
            "com.uniqbrowser://oauth",
            "handleGitHubOAuthCallback",
            "Sign in with GitHub",
            "browser-sync-v1",
            "private Gist"
        )
        forbidden.forEach { token ->
            assertFalse("BrowserActivity must not contain $token", activity.contains(token))
        }
        val required = listOf(
            "TelegramSyncManager",
            "TelegramSyncWorker",
            "Cloud Sync",
            "Connect Telegram",
            "Sync Now",
            "Restore from Telegram",
            "Automatic backup",
            "notifyHistoryChanged"
        )
        required.forEach { token ->
            assertTrue("BrowserActivity must contain $token", activity.contains(token))
        }
    }

    @Test
    fun manifestDropsOAuthCallbackAndKeepsUnrelatedIntents() {
        val manifest = read("src/main/AndroidManifest.xml")
        assertFalse(manifest.contains("com.uniqbrowser"))
        assertFalse(manifest.contains("oauth"))
        assertTrue(manifest.contains("android.intent.action.VIEW"))
        assertTrue(manifest.contains("android:scheme=\"https\""))
    }

    @Test
    fun dependenciesAndSettingsUseTdlibAndJitpackOnly() {
        val appGradle = read("build.gradle.kts")
        val rootGradle = File("settings.gradle.kts").takeIf { it.exists() }?.readText()
            ?: File("../settings.gradle.kts").readText()
        assertTrue(appGradle.contains("com.github.capullo-tech:lib-tdlib-android"))
        assertTrue(appGradle.contains("org.json:json"))
        assertTrue(rootGradle.contains("https://jitpack.io"))
        // Unrelated GitHub features (app updates and filter lists) stay.
        assertTrue(File("src/main/java/com/uniqbrowser/AppUpdate.kt").exists() ||
            File("app/src/main/java/com/uniqbrowser/AppUpdate.kt").exists())
    }

    @Test
    fun telegramConfigCarriesTheRequestedApiIdAndVaultName() {
        assertEquals(37385618, TelegramConfig.API_ID)
        assertEquals("b1bab01cb333af3cc6e784f287fdcf4f", TelegramConfig.API_HASH)
        assertEquals("AppSyncVault", TelegramConfig.VAULT_TITLE)
    }

    @Test
    fun noSecretsOrSessionsAreCommittedByGitignore() {
        val ignore = File(".gitignore").takeIf { it.exists() }?.readText()
            ?: File("../.gitignore").readText()
        listOf("*.jks", "*.keystore", "keystore.properties", ".env", "*.session", "tdlib/").forEach {
            assertTrue(".gitignore must include $it", ignore.contains(it))
        }
    }
}
