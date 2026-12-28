package app.autplay

import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.data.settings.*
import app.autplay.ui.AppLanguage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Runs only on the disposable test emulator; exercises the complete Activity owner chain. */
class LanguageRegressionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var activity: ActivityScenario<MainActivity>? = null
    @Before fun prepare() = runBlocking {
        AutPlayRuntime.closeDatabaseForTests()
        context.deleteDatabase("autplay.db")
        applicationNonSecretSettingsStore(context).update(NonSecretSettings(onboardingRevision = CURRENT_ONBOARDING_REVISION, pendingPublicId = "language_fixture"))
    }
    @After fun finish(): Unit = runBlocking {
        activity?.close()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { synchronizeFrameworkAppLanguage(context, AppLanguage.Russian) }
        applicationNonSecretSettingsStore(context).update(NonSecretSettings(onboardingRevision = CURRENT_ONBOARDING_REVISION, pendingPublicId = "language_fixture"))
        AutPlayRuntime.closeDatabaseForTests()
        context.deleteDatabase("autplay.db")
        Unit
    }
    @Test fun languageSwitchRecreationAndColdActivityLaunchRetainAllOwners() {
        activity = ActivityScenario.launch(MainActivity::class.java)
        awaitNavigation(AppLanguage.Russian)
        for (language in listOf(AppLanguage.English, AppLanguage.Russian, AppLanguage.English)) {
            runBlocking {
                applicationNonSecretSettingsStore(context).update(NonSecretSettings(appLanguage = language.storedValue, onboardingRevision = CURRENT_ONBOARDING_REVISION, pendingPublicId = "language_fixture"))
            }
            InstrumentationRegistry.getInstrumentation().runOnMainSync { synchronizeFrameworkAppLanguage(context, language) }
            awaitNavigation(language)
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                org.junit.Assert.assertEquals(language.languageTag, context.getSystemService(android.app.LocaleManager::class.java).applicationLocales.toLanguageTags())
            }
            activity!!.recreate()
            awaitNavigation(language)
            activity!!.close()
            activity = ActivityScenario.launch(MainActivity::class.java)
            awaitNavigation(language)
        }
    }
    private fun awaitNavigation(language: AppLanguage) {
        val text = localizedAppContext(context, language).getString(R.string.nav_library)
        compose.waitUntil(15_000) { compose.onAllNodesWithContentDescription(text).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        val opposite = if (language == AppLanguage.Russian) AppLanguage.English else AppLanguage.Russian
        val oppositeText = localizedAppContext(context, opposite).getString(R.string.nav_library)
        org.junit.Assert.assertTrue(compose.onAllNodesWithContentDescription(oppositeText).fetchSemanticsNodes().isEmpty())
    }
}
