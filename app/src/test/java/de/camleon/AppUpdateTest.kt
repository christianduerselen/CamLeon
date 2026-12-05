package de.camleon

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateTest {
    @Test fun newerVersions() {
        assertTrue(AppUpdate.isNewer("1.10.0", "1.9.0"))      // numeric, not alphabetic
        assertTrue(AppUpdate.isNewer("v1.9.1", "1.9.0"))
        assertTrue(AppUpdate.isNewer("2.0.0", "1.99.99"))
        assertTrue(AppUpdate.isNewer("1.9.1", "1.9.0-g1a2b3c4d-debug"))
    }

    @Test fun sameOrOlderVersions() {
        assertFalse(AppUpdate.isNewer("1.9.0", "1.9.0"))
        assertFalse(AppUpdate.isNewer("v1.9.0", "1.9.0-debug"))
        assertFalse(AppUpdate.isNewer("1.8.1", "1.9.0"))
        assertFalse(AppUpdate.isNewer("1.9.0", "1.10.0"))
    }

    @Test fun dialogIsDueUnlessAnswered() {
        assertTrue(AppUpdate.promptDue("1.10.0", dismissed = null, ignored = null, requested = false))
        assertFalse(AppUpdate.promptDue("1.10.0", dismissed = "1.10.0", ignored = null, requested = false))   // "Later"
        assertFalse(AppUpdate.promptDue("1.10.0", dismissed = null, ignored = "1.10.0", requested = false))   // "Skip this version"
        assertTrue(AppUpdate.promptDue("1.11.0", dismissed = null, ignored = "1.10.0", requested = false))    // a newer release asks again
        assertTrue(AppUpdate.promptDue("1.10.0", dismissed = "1.10.0", ignored = "1.10.0", requested = true)) // the user asked for it
    }

    @Test fun unreadableVersionsNeverTrigger() {
        assertFalse(AppUpdate.isNewer("latest", "1.9.0"))
        assertFalse(AppUpdate.isNewer("1.10.0", "0.0"))
    }
}
