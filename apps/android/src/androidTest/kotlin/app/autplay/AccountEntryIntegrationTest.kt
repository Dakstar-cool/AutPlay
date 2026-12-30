package app.autplay

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.portableaccount.PortableAccountCrypto
import app.autplay.application.portableaccount.PortableAccountDocument
import app.autplay.application.portableaccount.PortableAccountStore
import app.autplay.application.portableaccount.PortableRecoveryFile
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.ui.AppLanguage
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Run each method on a fresh isolated QA install with -e accountEntryFixture true. */
class AccountEntryIntegrationTest {
    @get:Rule val ui = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val language = localizedAppContext(context, AppLanguage.Russian)
    private val storage by lazy { applicationNonSecretSettingsStore(context) }
    private val store by lazy { PortableAccountStore(AndroidKeystoreCredentialStore(context.applicationContext), storage) }
    private val username = "fixture_user"
    private val original = "Qa-original-831!"
    private val replacement = "Qa-new-password-726!"

    @Before fun requireEmptyQaInstall() {
        assumeTrue(context.packageName == "app.autplay.qa" &&
            InstrumentationRegistry.getArguments().getString("accountEntryFixture") == "true")
        val initial = settings()
        check(!hasCompletedOnboarding(initial) && !initial.accountSignedOut && initial.portableAccountId == null &&
            initial.m5Binding == null && initial.activeUserId == null && runBlocking { store.read() } == null)
    }

    private fun settings() = runBlocking { storage.settings.first() }
    private fun node(id: Int) = ui.onNodeWithText(language.getString(id))
    private fun waitFor(id: Int) {
        val label = language.getString(id)
        ui.waitUntil(90_000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun click(id: Int) = node(id).performScrollTo().assertIsEnabled().performClick()
    private fun enter(id: Int, value: String) = node(id).performScrollTo().performTextReplacement(value)

    @Test fun cancelFromStartAndFromServerFormKeepsOnlyAddressAndId() {
        ActivityScenario.launch(MainActivity::class.java).use {
            waitFor(R.string.account_start_recover)
            node(R.string.account_start_second_phone).assertExists()
            click(R.string.account_start_recover)
            waitFor(R.string.account_restore_intro)
            click(R.string.account_restore_return)
            click(R.string.onboarding_connect_sona)
            click(R.string.account_start_forgot)
            click(R.string.account_restore_return)
            node(R.string.profile_server_origin).assertExists()
            val origin = "https://sona.example"
            enter(R.string.profile_server_origin, origin)
            enter(R.string.ui_friends_refresh_public_id_label, username)
            enter(R.string.portable_account_password, original)
            click(R.string.account_start_forgot)
            click(R.string.account_restore_use_code)
            click(R.string.account_restore_return)
            node(R.string.profile_server_origin).assertTextContains(origin)
            node(R.string.ui_friends_refresh_public_id_label).assertTextContains(username)
            check(node(R.string.portable_account_password).fetchSemanticsNode()
                .config[SemanticsProperties.EditableText].text.isEmpty())
            check(settings().portableAccountId == null && settings().m5Binding == null)
        }
    }

    @Test fun postponedBackupDoesNotReopenOnRestart() {
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            waitFor(R.string.onboarding_listen_offline)
            click(R.string.onboarding_listen_offline)
            enter(R.string.ui_friends_refresh_public_id_label, username)
            enter(R.string.portable_account_password, original)
            enter(R.string.portable_account_password_repeat, original)
            click(R.string.onboarding_continue_local)
            waitFor(R.string.account_restore_save_title)
            click(R.string.account_restore_later)
            check(hasCompletedOnboarding(settings()))
            activity.recreate()
            ui.waitUntil(90_000) { ui.onAllNodesWithTag("home-product-list").fetchSemanticsNodes().isNotEmpty() }
            node(R.string.account_restore_save_title).assertDoesNotExist()
            check(settings().pendingPublicId == username && settings().m5Binding == null)
        }
    }

    @Test fun signedOutLocalProfileCanChangePasswordWithCodeAndSignIn() {
        val password = original.toCharArray()
        val before = try { runBlocking { store.create(username, password) } } finally { password.fill('\u0000') }
        val code = runBlocking { requireNotNull(store.recoveryCodeExport()) }
        try {
            runBlocking { storage.mutate { it.copy(accountSignedOut = true, onboardingRevision = ONBOARDING_REVISION) } }
            ActivityScenario.launch(MainActivity::class.java).use {
                waitFor(R.string.account_sign_in_offline)
                click(R.string.account_sign_in_offline)
                waitFor(R.string.account_sign_in)
                click(R.string.account_start_forgot)
                click(R.string.account_restore_use_code)
                enter(R.string.portable_account_recovery_code, code.concatToString())
                finishLocalRestore(before)
            }
        } finally { code.fill('\u0000') }
    }

    @Test fun freshPhoneCanRestoreFromFileAndSignInOffline() {
        val folder = File(context.cacheDir, "autoplay-update").apply { mkdirs() }
        val file = File.createTempFile("account-fixture", ".json", folder)
        val picker = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_OPEN_DOCUMENT) return null
                val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", file)
                return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        val password = original.toCharArray()
        instrumentation.addMonitor(picker)
        try {
            val before = PortableAccountCrypto.create(username, password).use {
                val data = PortableRecoveryFile.encode(it.document, it.recoveryCode)
                try { file.writeBytes(data) } finally { data.fill(0) }
                it.document
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                waitFor(R.string.account_start_recover)
                click(R.string.account_start_recover)
                click(R.string.portable_account_import_file)
                waitFor(R.string.portable_account_file_ready)
                finishLocalRestore(before)
            }
        } finally {
            password.fill('\u0000')
            instrumentation.removeMonitor(picker)
            file.delete()
        }
    }

    private fun finishLocalRestore(before: PortableAccountDocument) {
        enter(R.string.portable_account_new_password, replacement)
        enter(R.string.portable_account_password_repeat, replacement)
        click(R.string.portable_account_restore_local)
        waitFor(R.string.account_restore_success)
        check(settings().accountSignedOut && !hasCompletedOnboarding(settings()))
        val after = runBlocking { requireNotNull(store.read()) }
        check(before.accountId == after.accountId && before.keyThumbprint != after.keyThumbprint)
        click(R.string.account_restore_later)
        waitFor(R.string.account_sign_in)
        enter(R.string.portable_account_password, replacement)
        click(R.string.account_sign_in)
        ui.waitUntil(90_000) { hasCompletedOnboarding(settings()) }
        check(settings().portableAccountId == before.accountId && settings().pendingPublicId == username &&
            settings().m5Binding == null)
    }
}
