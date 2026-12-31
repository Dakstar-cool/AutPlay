package app.autplay.ui.social

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.autplay.application.social.PublicIdRegistrationState
import app.autplay.application.social.SocialRuntimeState
import app.autplay.data.settings.NonSecretSettings
import app.autplay.localizedAppContext
import app.autplay.ui.AppLanguage
import app.autplay.ui.AutPlayTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ProfileIdentityTest {
    @get:Rule val compose = createComposeRule()

    @Test fun russianLocalNameAtDoubleFontScale() = editLocalName(AppLanguage.Russian)
    @Test fun englishLocalNameAtDoubleFontScale() = editLocalName(AppLanguage.English)

    private fun editLocalName(language: AppLanguage) {
        val saved = mutableListOf<String>()
        render(PublicIdRegistrationState.Pending("meloman"), name = "meloman", serverAvailable = false,
            language = language, fontScale = 2f, actions = SocialActions(submitPublicId = { saved += it }))

        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        val avatar = compose.onNodeWithTag("settings-avatar-actions")
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).assertHasClickAction()
        val edit = compose.onNodeWithTag("profile-edit-id").assertHasClickAction()
        val photoBounds = avatar.getUnclippedBoundsInRoot()
        val editBounds = edit.getUnclippedBoundsInRoot()
        assertTrue(
            photoBounds.right <= editBounds.left || editBounds.right <= photoBounds.left ||
                photoBounds.bottom <= editBounds.top || editBounds.bottom <= photoBounds.top,
        )
        edit.performScrollTo().assertIsDisplayed().performClick()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(1)
        val field = compose.onNode(hasSetTextAction())
        val save = compose.onNodeWithTag("profile-save-id")
        field.performScrollTo().performTextReplacement("bad name")
        save.performScrollTo().assertIsNotEnabled()
        field.performScrollTo().performTextReplacement(" @Local_Listener ")
        save.performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("local_listener"), saved) }
    }

    @Test fun confirmedPublicIdAppearsOnceAndCannotBeRenamed() {
        render(PublicIdRegistrationState.Confirmed("public_id"), name = "public_id")
        compose.onAllNodesWithText("@public_id").assertCountEquals(1)
        compose.onNodeWithText("@public_id").assertIsDisplayed()
        compose.onNodeWithText("public_id").assertDoesNotExist()
        compose.onNodeWithTag("profile-edit-id").assertDoesNotExist()
        compose.onNodeWithTag("profile-save-id").assertDoesNotExist()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
    }

    @Test fun conflictOpensEditorAndCheckingPreventsDuplicateSubmission() {
        val state = render(PublicIdRegistrationState.Conflict("taken_name"), name = "taken_name")
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(1)
        compose.onNodeWithTag("profile-save-id").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextReplacement("new_name")
        val save = compose.onNodeWithTag("profile-save-id")
        save.performScrollTo().assertIsEnabled()
        compose.runOnIdle { state.value = state.value.copy(publicIdLoading = true) }
        save.performScrollTo().assertIsNotEnabled()
    }

    @Test fun localNameUpdatesTheHeaderOnlyAfterSavingAndCancelDropsTheDraft() {
        val state = render(PublicIdRegistrationState.Pending("meloman"), name = "meloman", serverAvailable = false)
        val edit = compose.onNodeWithTag("profile-edit-id")
        val field = compose.onNode(hasSetTextAction())
        edit.performScrollTo().performClick()
        field.performScrollTo().performTextReplacement("discarded")
        edit.performScrollTo().performClick()
        field.assertDoesNotExist()
        edit.performScrollTo().performClick()
        field.assertTextContains("meloman")
        field.performScrollTo().performTextReplacement("new_name")
        compose.onNodeWithTag("profile-save-id").performScrollTo().performClick()
        field.assertExists()
        compose.runOnIdle {
            state.value = state.value.copy(publicIdRegistration = PublicIdRegistrationState.Pending("new_name"))
        }
        field.assertDoesNotExist()
        compose.onNodeWithText("new_name").assertExists()
    }

    private fun render(
        registration: PublicIdRegistrationState,
        name: String,
        serverAvailable: Boolean = true,
        language: AppLanguage = AppLanguage.English,
        fontScale: Float = 1f,
        actions: SocialActions = SocialActions(),
    ): MutableState<SocialRuntimeState> {
        val state = mutableStateOf(SocialRuntimeState(publicIdRegistration = registration))
        val settings = NonSecretSettings(pendingPublicId = name, appLanguage = language.storedValue)
        compose.setContent {
            val base = LocalContext.current
            val localized = remember(base, language) { localizedAppContext(base, language) }
            CompositionLocalProvider(
                LocalContext provides localized,
                LocalResources provides localized.resources,
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
            ) {
                AutPlayTheme(interfaceAnimationsEnabled = false) {
                    Column(Modifier.width(288.dp).verticalScroll(rememberScrollState())) {
                        val display = (state.value.publicIdRegistration as? PublicIdRegistrationState.Pending)?.publicId ?: name
                        ProfileIdentityCard(settings, state.value, actions, serverAvailable, display, onEditAvatar = {})
                    }
                }
            }
        }
        return state
    }
}
