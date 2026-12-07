package com.mzstd.hxmyproxy

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import com.mzstd.hxmyproxy.core.model.AppLanguage
import com.mzstd.hxmyproxy.data.repository.SettingsRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test

class DnsConcurrencySettingsUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun editAndRestoreSystemDnsLimitWithBackupDnsOff() {
        val repo = SettingsRepository(ApplicationProvider.getApplicationContext())
        val initial = runBlocking { repo.settings.first() }
        try {
            runBlocking { repo.update { it.copy(language = AppLanguage.ENGLISH, maxConcurrentDnsQueries = 12, backupDnsEnabled = false) } }
            fun hasTag(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
            compose.waitUntil(15000) { hasTag("nav_settings") || hasTag("onboarding_skip") }
            if (hasTag("onboarding_skip")) compose.onNodeWithTag("onboarding_skip").performClick()
            compose.onNodeWithTag("nav_settings").performClick()
            compose.onNodeWithText("Egress", useUnmergedTree = true).performClick()
            compose.onNodeWithTag("settings_dns").performScrollTo().performClick()
            val field = compose.onNodeWithTag("settings_dns_limit_input")
            val save = compose.onNodeWithTag("settings_dns_limit_save")
            field.performScrollTo().assertTextContains("12")
            for (invalid in listOf("0", "65", "abc", "")) {
                field.performTextReplacement(invalid)
                save.assertIsNotEnabled()
            }
            field.performTextReplacement("23")
            save.performScrollTo().performClick()
            compose.waitUntil(5000) { runBlocking { repo.settings.first().maxConcurrentDnsQueries == 23 } }
            compose.onNodeWithTag("settings_dns_limit_reset").performScrollTo().performClick()
            compose.waitUntil(5000) { runBlocking { repo.settings.first().maxConcurrentDnsQueries == 12 } }
            field.assertTextContains("12")
        } finally { runBlocking { repo.update { initial } } }
    }
}
