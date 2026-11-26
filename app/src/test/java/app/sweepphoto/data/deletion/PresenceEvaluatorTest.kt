package app.sweepphoto.data.deletion

import app.sweepphoto.media.MediaPermissionState
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * §7.1 B2: a missing item may only become DELETED when FULL permission is granted, the volume is
 * known/normal and the MediaStore query succeeded (non-null cursor with no row).
 */
class PresenceEvaluatorTest {

    @Test
    fun nullCursorIsAlwaysUnverifiable() {
        assertEquals(
            MediaPresence.UNVERIFIABLE,
            PresenceEvaluator.evaluate(hasRow = null, permission = MediaPermissionState.FULL, volumeKnown = true)
        )
    }

    @Test
    fun presentRowIsPresentEvenWithPartialPermission() {
        assertEquals(
            MediaPresence.PRESENT,
            PresenceEvaluator.evaluate(hasRow = true, permission = MediaPermissionState.PARTIAL, volumeKnown = true)
        )
    }

    @Test
    fun missingRowNeedsFullPermissionAndKnownVolume() {
        assertEquals(
            MediaPresence.MISSING,
            PresenceEvaluator.evaluate(hasRow = false, permission = MediaPermissionState.FULL, volumeKnown = true)
        )
    }

    @Test
    fun missingRowWithPartialPermissionIsUnverifiable() {
        assertEquals(
            MediaPresence.UNVERIFIABLE,
            PresenceEvaluator.evaluate(hasRow = false, permission = MediaPermissionState.PARTIAL, volumeKnown = true)
        )
    }

    @Test
    fun missingRowWithoutPermissionIsUnverifiable() {
        assertEquals(
            MediaPresence.UNVERIFIABLE,
            PresenceEvaluator.evaluate(hasRow = false, permission = MediaPermissionState.NONE, volumeKnown = true)
        )
    }

    @Test
    fun missingRowWithUnknownVolumeIsUnverifiable() {
        assertEquals(
            MediaPresence.UNVERIFIABLE,
            PresenceEvaluator.evaluate(hasRow = false, permission = MediaPermissionState.FULL, volumeKnown = false)
        )
    }
}
