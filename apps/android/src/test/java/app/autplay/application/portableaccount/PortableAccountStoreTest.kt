package app.autplay.application.portableaccount

import app.autplay.data.security.CredentialJournalSlots
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.domain.ServerProfileId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PortableAccountStoreTest {
    @Test fun offlineRotationKeepsHistoryAfterCodeAndFileAcknowledgmentAndEnrollmentDisablesOfflineReset() = runBlocking {
        val credentials = MemoryCredentials()
        val settings = MemorySettings()
        val store = PortableAccountStore(credentials, settings)
        val password = "offline rotation fixture phrase!".toCharArray()
        try {
            val previous = store.create("owner", password)
            assertTrue(store.canRotateOffline())
            val oldBytes = requireNotNull(store.recoveryExport())
            try {
                PortableRecoveryFile.parse(oldBytes).use { oldFile ->
                    PortableAccountCrypto.create("owner", password, previous.accountId).use { replacement ->
                        store.offlineRotate(previous, replacement, oldFile)
                        assertEquals(previous.accountId, store.read()?.accountId)
                        assertEquals(0L, store.ownership()?.standaloneSinceMs)
                        assertTrue(store.canRotateOffline())
                        store.lineage()!!.use { assertEquals(1, it.predecessors.size); assertFalse(it.everEnrolled) }
                        store.findPredecessor(previous)!!.use { assertTrue(it.code.contentEquals(oldFile.code)) }
                        val code = requireNotNull(store.recoveryCodeExport())
                        try { store.acknowledgeRecoveryCode(code) } finally { code.fill('\u0000') }
                        val archive = requireNotNull(store.recoveryExport())
                        try {
                            store.acknowledgeRecoveryExport(archive)
                            assertNull(store.recoveryExport())
                            store.findPredecessor(previous)!!.close()
                            store.markServerEnrollmentAttempted(replacement.document)
                            val restarted = PortableAccountStore(credentials, settings)
                            assertFalse(restarted.canRotateOffline())
                            PortableRecoveryFile.parse(archive).use { exported ->
                                PortableAccountCrypto.create("owner", password, previous.accountId).use { third ->
                                    assertTrue(runCatching { restarted.offlineRotate(replacement.document, third, exported) }.isFailure)
                                }
                            }
                            assertEquals(replacement.document.keyThumbprint, restarted.read()?.keyThumbprint)
                            restarted.lineage()!!.use { assertTrue(it.everEnrolled); assertEquals(1, it.predecessors.size) }
                        } finally { archive.fill(0) }
                    }
                }
            } finally { oldBytes.fill(0) }
        } finally { password.fill('\u0000'); credentials.clear(CredentialJournalSlots.portableAccount) }
    }

    @Test fun rootlessOfflineFileRestoreIsConservativeAndPropagationCannotOverwriteCurrentRoot() = runBlocking {
        val credentials = MemoryCredentials()
        val settings = MemorySettings()
        val store = PortableAccountStore(credentials, settings)
        val password = "rootless recovery fixture phrase!".toCharArray()
        try {
            PortableAccountCrypto.create("owner", password).use { original ->
                PortableRecoveryFile.create(original.document, original.recoveryCode).use { file ->
                    PortableAccountCrypto.create("owner", password, original.document.accountId).use { replacement ->
                        store.offlineRotate(original.document, replacement, file)
                        assertFalse(store.canRotateOffline())
                        val ownership = requireNotNull(store.ownership())
                        assertTrue(ownership.standaloneSinceMs > 0)
                        val saved = requireNotNull(store.recoveryExport())
                        try {
                            store.commitRotation(original.document, replacement.document, null)
                            assertEquals(ownership, store.ownership())
                            val export = store.recoveryExport()
                            try { assertTrue(export != null && saved.contentEquals(export)) } finally { export?.fill(0) }
                            assertTrue(runCatching { store.commitRotation(replacement.document, original.document, null) }.isFailure)
                            assertEquals(replacement.document.keyThumbprint, store.read()?.keyThumbprint)
                            store.lineage()!!.use { assertTrue(it.everEnrolled); assertEquals(1, it.predecessors.size) }
                        } finally { saved.fill(0) }
                    }
                }
            }
        } finally { password.fill('\u0000'); credentials.clear(CredentialJournalSlots.portableAccount) }
    }

    @Test fun encryptedRootRecoversLostMarkersAndPersistsOneConservativeOwnershipCutoff() = runBlocking {
        val credentials = MemoryCredentials()
        val settings = MemorySettings()
        val password = "local account fixture phrase!".toCharArray()
        try {
            PortableAccountCrypto.create("owner", password).use { created ->
                val encoded = SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope("portable-account", null, 0,
                    portableAccountDocument = created.document.encode().toString(Charsets.UTF_8)))
                try { credentials.write(CredentialJournalSlots.portableAccount, encoded) } finally { encoded.fill(0) }
                val store = PortableAccountStore(credentials, settings)
                val ownership = requireNotNull(store.ownership())
                assertEquals(created.document.accountId, ownership.accountId)
                assertTrue(ownership.standaloneSinceMs > 0)
                val persisted = requireNotNull(credentials.read(CredentialJournalSlots.portableAccount))
                try {
                    assertEquals(ownership.standaloneSinceMs, SessionCredentialEnvelopeCodec.decode(persisted).portableAccountStandaloneSinceMs)
                } finally { persisted.fill(0) }
                assertNull(settings.settings.value.portableAccountId)
                val restarted = PortableAccountStore(credentials, settings)
                assertFalse(restarted.canRotateOffline())
                restarted.recoverIdentity()
                assertEquals(ownership, restarted.ownership())
                assertEquals(created.document.accountId, settings.settings.value.portableAccountId)
                assertEquals(created.document.keyThumbprint, settings.settings.value.portableAccountKeyThumbprint)
                assertTrue(restarted.verify("owner", password))
            }
        } finally { password.fill('\u0000'); credentials.clear(CredentialJournalSlots.portableAccount) }
    }

    @Test fun emptyLocalRemovalRequiresPasswordAndNeverEnrolledLineage() = runBlocking {
        val credentials = MemoryCredentials(); val settings = MemorySettings()
        var cleaned: String? = null
        val store = PortableAccountStore(credentials, settings) { cleaned = it }
        val password = "fixture7!".toCharArray()
        try {
            val account = store.create("temporary", password)
            assertTrue(runCatching { store.removeEmptyLocalAccount("temporary", "bad!123".toCharArray()) }.isFailure)
            assertNull(cleaned)
            store.removeEmptyLocalAccount("temporary", password)
            assertEquals(account.accountId, cleaned)
            assertNull(store.read()); assertNull(settings.settings.value.portableAccountId)
            assertNull(settings.settings.value.pendingPublicId)
            store.create("enrolled", password); store.markServerEnrollmentAttempted()
            assertTrue(runCatching { store.removeEmptyLocalAccount("enrolled", password) }.isFailure)
            assertNotNull(store.read())
        } finally { password.fill('\u0000') }
    }

    @Test fun inspectedFileMustMatchTheOwnerAndTheExactCurrentRoot() = runBlocking {
        val settings = MemorySettings()
        val store = PortableAccountStore(MemoryCredentials(), settings)
        val password = "fixture-secret!".toCharArray()
        try {
            val current = store.create("owner", password)
            val actual = requireNotNull(store.recoveryExport())
            try {
                assertEquals("owner", store.inspectRecoveryFile(actual))
                assertTrue(runCatching { store.inspectRecoveryFile(byteArrayOf(1, 2)) }.isFailure)
                for (id in listOf(null, current.accountId)) {
                    PortableAccountCrypto.create("owner", password, id).use { other ->
                        val file = PortableRecoveryFile.encode(other.document, other.recoveryCode)
                        try {
                            assertTrue(runCatching { store.inspectRecoveryFile(file) }.isFailure)
                            assertEquals(current.fields, store.read()?.fields)
                        } finally { file.fill(0) }
                    }
                }
                val rootless = PortableAccountStore(MemoryCredentials(), settings)
                assertTrue(runCatching { rootless.inspectRecoveryFile(actual) }.isFailure)
                assertNull(rootless.read())
            } finally { actual.fill(0) }
        } finally { password.fill('\u0000') }
    }

    @Test fun copyGrantIsSingleUseAndOnlyMatchingReadBackRemovesTheReminder() = runBlocking {
        val settings = MemorySettings()
        val store = PortableAccountStore(MemoryCredentials(), settings)
        val password = "fixture-secret!".toCharArray()
        val wrong = "fixture-wrong!".toCharArray()
        try {
            store.create("owner", password)
            assertTrue(runCatching { store.authorizeCopy("owner", wrong) }.isFailure)
            val stale = store.authorizeCopy("owner", password)
            settings.update(settings.settings.value.copy(accountSignedOut = true))
            var exposed = false
            assertTrue(runCatching { store.withRecoveryCopy(stale) { exposed = true } }.isFailure)
            assertFalse(exposed)
            val code = requireNotNull(store.recoveryCodeExport())
            try { store.acknowledgeRecoveryCode(code) } finally { code.fill('\u0000') }
            assertTrue(store.hasUnsavedRecovery())
            val permission = store.authorizeCopy("owner", password)
            var buffer: ByteArray? = null
            val copy = store.withRecoveryCopy(permission) { bytes -> buffer = bytes; bytes.copyOf() }
            try {
                assertTrue(requireNotNull(buffer).all { it == 0.toByte() })
                assertTrue(runCatching { store.withRecoveryCopy(permission) { exposed = true } }.isFailure)
                assertFalse(exposed)
                assertTrue(runCatching { store.acknowledgeRecoveryExport(byteArrayOf(1, 2)) }.isFailure)
                assertTrue(store.hasUnsavedRecovery())
                store.acknowledgeRecoveryExport(copy)
                assertFalse(store.hasUnsavedRecovery())
                assertTrue(settings.settings.value.accountSignedOut)
            } finally { copy.fill(0) }
        } finally { password.fill('\u0000'); wrong.fill('\u0000') }
    }

    @Test fun rootlessFileImportNeverOpensHomeOnAnUpgradedPhoneEvenAfterRestart() = runBlocking {
        val credentials = MemoryCredentials()
        val settings = MemorySettings()
        settings.update(NonSecretSettings(onboardingRevision = app.autplay.ONBOARDING_REVISION))
        val store = PortableAccountStore(credentials, settings)
        val password = "fixture-secret!".toCharArray()
        try {
            PortableAccountCrypto.create("owner", password).use { original ->
                PortableAccountCrypto.create("owner", password, original.document.accountId).use { replacement ->
                    PortableRecoveryFile.create(original.document, original.recoveryCode).use { file ->
                        store.offlineRotate(original.document, replacement, file)
                        val restarted = PortableAccountStore(credentials, settings)
                        restarted.recoverIdentity()
                        assertEquals(replacement.document.fields, restarted.read()?.fields)
                        assertTrue(settings.settings.value.accountSignedOut)
                        assertFalse(app.autplay.hasCompletedOnboarding(settings.settings.value))
                        assertNull(settings.settings.value.m5Binding)
                        assertFalse(restarted.canRotateOffline())
                    }
                }
            }
        } finally { password.fill('\u0000') }
    }

    private class MemorySettings : NonSecretSettingsStore {
        override val settings = MutableStateFlow(NonSecretSettings())
        override suspend fun update(settings: NonSecretSettings) { this.settings.value = settings }
    }

    private class MemoryCredentials : CredentialStore {
        private val values = mutableMapOf<ServerProfileId, ByteArray>()
        override suspend fun read(profileId: ServerProfileId): ByteArray? = values[profileId]?.copyOf()
        override suspend fun write(profileId: ServerProfileId, material: ByteArray) {
            values.put(profileId, material.copyOf())?.fill(0)
        }
        override suspend fun clear(profileId: ServerProfileId) { values.remove(profileId)?.fill(0) }
        override suspend fun hasPublicAccessPendingRegistration(): Boolean = false
    }
}
