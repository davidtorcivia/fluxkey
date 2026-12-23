package dev.fluxkey.ime

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
class MicPermissionActivityTest {
    private val app = RuntimeEnvironment.getApplication()

    /** Opens it and gives [answer]. Android says before and after whether an explanation is due. Returns what it opens. */
    private fun ask(answer: IntArray, before: Boolean, after: Boolean): String? {
        val packages = shadowOf(app.packageManager)
        packages.setShouldShowRequestPermissionRationale(MIC, before)
        val activity = Robolectric.buildActivity(MicPermissionActivity::class.java).create().get()
        assertEquals(listOf(MIC), shadowOf(activity).lastRequestedPermission.requestedPermissions.toList())
        shadowOf(activity).nextStartedActivity // The question.
        packages.setShouldShowRequestPermissionRationale(MIC, after)
        activity.onRequestPermissionsResult(0, arrayOf(MIC), answer)
        assertTrue(activity.isFinishing)
        return shadowOf(activity).nextStartedActivity?.action
    }

    private val yes = intArrayOf(PackageManager.PERMISSION_GRANTED)
    private val no = intArrayOf(PackageManager.PERMISSION_DENIED)

    @Test fun `it goes back at once`() {
        assertNull(ask(yes, before = false, after = false))
        assertNull(ShadowToast.getLatestToast())
    }

    @Test fun `only a refusal for good opens the settings`() {
        assertNull("the question was dismissed", ask(no, before = false, after = false))
        assertNull("the first refusal", ask(no, before = false, after = true))
        assertNull("the last one", ask(no, before = true, after = false))
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, ask(no, before = false, after = false))
        assertEquals("Allow the microphone to dictate", ShadowToast.getTextOfLatestToast())
        assertNull("nothing was asked", ask(intArrayOf(), before = false, after = false))
    }

    @Test fun `turning the phone does not ask twice`() {
        val state = Bundle()
        Robolectric.buildActivity(MicPermissionActivity::class.java).create().saveInstanceState(state)
        val again = Robolectric.buildActivity(MicPermissionActivity::class.java).create(state).get()
        assertNull(shadowOf(again).lastRequestedPermission)
    }

    private companion object {
        const val MIC = Manifest.permission.RECORD_AUDIO
    }
}
