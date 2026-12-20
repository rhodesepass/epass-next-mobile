package cc.iccmc.epassnext.wireless

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PackageOwnershipTest {
    @Test fun aFailedRefreshCannotLeaveAnActionableCatalog() = kotlinx.coroutines.runBlocking {
        val before = InstallCatalog(JSONObject(), null)
        var listing: InstallCatalog? = before
        val error = runCatching {
            listing = refreshAfterPackage({ listing = null }) { error("read failed") }
        }
        assertTrue(error.isFailure)
        assertNull(listing)
        listing = refreshAfterPackage({ listing = null }) { InstallCatalog(JSONObject(), null) }
        assertNotSame(before, listing)
    }

    @Test fun pendingJobCanOnlyResumeOnItsOwner() {
        assertTrue(canPollPackage("A", "A"))
        for (device in listOf(null, "", "B")) assertFalse(canPollPackage("A", device))
        assertFalse(canPollPackage(null, null))
    }

    @Test fun deviceVersionAndRemovalAreScopedToTheOriginalDevice() {
        val state = InstallState(InstallPhase.CONFIRM, deviceVersion = "9-r1", owner = "A")
        assertEquals("9-r1", state.versionFor("A"))
        assertNull(state.versionFor("B"))
        assertNull(state.versionFor(null))
        assertTrue(state.mayRemoveOn("B"))
        assertFalse(state.copy(removal = JSONObject()).mayRemoveOn("B"))
        assertTrue(state.copy(removal = JSONObject()).mayRemoveOn("A"))
    }
}
