package app.autplay.application.library

import app.autplay.application.portableaccount.PortableAccountDataRepository
import app.autplay.application.sync.remoteLocalId
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreProductRepositoryPolicyTest {
    @Test
    fun `browse hides preference replay chains and retains independent releases and saves`() {
        val owner = UUID.randomUUID().toString()
        val profile = UUID.randomUUID().toString()
        val source = CoreLibraryEntrySummary(null, UUID.randomUUID().toString(), "Adieu", "Rammstein",
            0, "PENDING", false, false, loved = true)
        fun project(parent: CoreLibraryEntrySummary): CoreLibraryEntrySummary {
            val id = PortableAccountDataRepository.stableId(owner, "track:v1:${parent.localUserTrackRefId}")
            return source.copy(localUserTrackRefId = remoteLocalId(profile, id),
                serverUserTrackRefId = id, preferenceOnly = true)
        }
        val copy = project(source)
        val copyOfCopy = project(copy)
        val sameTitleOtherRelease = source.copy(localUserTrackRefId = UUID.randomUUID().toString(),
            serverUserTrackRefId = UUID.randomUUID().toString(), preferenceOnly = true)
        val savedCopy = project(copyOfCopy).copy(preferenceOnly = false, localLibraryEntryId = UUID.randomUUID().toString())
        val entries = listOf(copyOfCopy, copy, savedCopy, sameTitleOtherRelease, source)

        assertEquals(listOf(savedCopy, sameTitleOtherRelease, source), withoutPortablePreferenceReplays(entries, owner))
        assertEquals(entries, withoutPortablePreferenceReplays(entries, UUID.randomUUID().toString()))
    }

    @Test fun `MediaStore does not require a persistable SAF grant but respects actual revocation`() {
        val media = CoreAudioCapabilityState("AVAILABLE", false, requiresPersistedUriPermission = false)
        assertEquals(CoreTrackAvailability.PLAYABLE_LOCAL, CoreProductDetailPolicy.availability(listOf(media)))
        assertTrue(CoreProductDetailPolicy.capabilities(input(audioStates = listOf(media))).contains(CoreTrackDetailCapability.PLAY))
        assertEquals(CoreTrackAvailability.PERMISSION_REVOKED,
            CoreProductDetailPolicy.availability(listOf(media.copy(status = "PERMISSION_REVOKED"))))
        assertEquals(CoreTrackAvailability.PERMISSION_REVOKED,
            CoreProductDetailPolicy.availability(listOf(CoreAudioCapabilityState("AVAILABLE", false))))
    }
    @Test
    fun `available persisted content can play and revoked content cannot`() {
        assertEquals(CoreTrackAvailability.PLAYABLE_LOCAL, CoreProductDetailPolicy.availability(listOf(audio("AVAILABLE", true))))
        assertEquals(CoreTrackAvailability.PERMISSION_REVOKED, CoreProductDetailPolicy.availability(listOf(audio("PERMISSION_REVOKED", false))))

        val capabilities = CoreProductDetailPolicy.capabilities(input(audioStates = listOf(audio("PERMISSION_REVOKED", false))))
        assertFalse(capabilities.contains(CoreTrackDetailCapability.PLAY))
        assertTrue(capabilities.contains(CoreTrackDetailCapability.REAUTHORIZE_LIBRARY_ROOT))
    }

    @Test
    fun `library mutation capability reflects existing entry state`() {
        val active = CoreProductDetailPolicy.capabilities(input(libraryEntry = libraryEntry(removedAtMs = null)))
        val removed = CoreProductDetailPolicy.capabilities(input(libraryEntry = libraryEntry(removedAtMs = 10)))

        assertTrue(active.contains(CoreTrackDetailCapability.REMOVE_FROM_LIBRARY))
        assertFalse(active.contains(CoreTrackDetailCapability.RESTORE_TO_LIBRARY))
        assertTrue(removed.contains(CoreTrackDetailCapability.RESTORE_TO_LIBRARY))
        assertFalse(removed.contains(CoreTrackDetailCapability.REMOVE_FROM_LIBRARY))
    }

    @Test
    fun `unresolved identity exposes review while resolved does not`() {
        assertTrue(CoreProductDetailPolicy.capabilities(input(resolutionStatus = "UNRESOLVED")).contains(CoreTrackDetailCapability.OPEN_IDENTITY_REVIEW))
        assertFalse(CoreProductDetailPolicy.capabilities(input(resolutionStatus = "RESOLVED")).contains(CoreTrackDetailCapability.OPEN_IDENTITY_REVIEW))
    }

    @Test
    fun `download appears only when an owning variant is available`() {
        assertTrue(
            CoreProductDetailPolicy.capabilities(input(hasDownloadableVariant = true))
                .contains(CoreTrackDetailCapability.DOWNLOAD),
        )
        assertFalse(
            CoreProductDetailPolicy.capabilities(input(hasDownloadableVariant = false))
                .contains(CoreTrackDetailCapability.DOWNLOAD),
        )
    }

    @Test
    fun `resolved server playback candidate can play without a local source`() {
        assertEquals(
            CoreTrackAvailability.SERVER_CANDIDATE,
            CoreProductDetailPolicy.availability(emptyList(), hasServerPlaybackCandidate = true),
        )
        assertTrue(
            CoreProductDetailPolicy.capabilities(input(hasServerPlaybackCandidate = true))
                .contains(CoreTrackDetailCapability.PLAY),
        )
    }

    private fun input(
        libraryEntry: CoreLibraryMembership? = null,
        audioStates: List<CoreAudioCapabilityState> = emptyList(),
        resolutionStatus: String = "RESOLVED",
        hasDownloadableVariant: Boolean = false,
        hasServerPlaybackCandidate: Boolean = false,
    ) = CoreTrackCapabilityInput(
        libraryMembership = libraryEntry,
        audioStates = audioStates,
        hasDownloadableVariant = hasDownloadableVariant,
        hasServerPlaybackCandidate = hasServerPlaybackCandidate,
        resolutionStatus = resolutionStatus,
    )

    private fun libraryEntry(removedAtMs: Long?) = CoreLibraryMembership(removedAtMs != null)

    private fun audio(status: String, persisted: Boolean) = CoreAudioCapabilityState(status, persisted)
}
