package dev.fluxkey.ime

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.widget.Toast

/**
 * Asks for the microphone, which a keyboard cannot do by itself, and goes back to the field. There is nothing to see but the
 * question of the system. Once that no longer comes because the user has refused for good, the page in the system settings
 * opens where it can be changed.
 */
class MicPermissionActivity : Activity() {
    private var hadRefusedOnce = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hadRefusedOnce = savedInstanceState?.getBoolean(HAD_REFUSED) ?: shouldShowRequestPermissionRationale(MICROPHONE)
        // After a turn of the screen the answer still comes.
        if (savedInstanceState == null) requestPermissions(arrayOf(MICROPHONE), 0)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(HAD_REFUSED, hadRefusedOnce)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        // Android does not say if there was a question at all. It lets us explain ourselves after the first refusal, and
        // no longer after the last.
        val store = getPreferences(MODE_PRIVATE)
        when {
            grantResults.isEmpty() -> {}
            grantResults[0] == PackageManager.PERMISSION_GRANTED -> store.edit().clear().apply()
            hadRefusedOnce || shouldShowRequestPermissionRationale(MICROPHONE) -> store.edit().putBoolean(HAD_REFUSED, true).apply()
            store.getBoolean(HAD_REFUSED, false) -> openSettings()
        }
        finishAndRemoveTask()
    }

    private fun openSettings() {
        val page = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        try {
            startActivity(page.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            // The message says enough.
        }
        Toast.makeText(this, ALLOW, Toast.LENGTH_LONG).show()
    }

    /** Nobody should be left in front of a window that cannot be seen. */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        finishAndRemoveTask()
        return true
    }

    companion object {
        const val ALLOW = "Allow the microphone to dictate"
        private const val MICROPHONE = Manifest.permission.RECORD_AUDIO
        private const val HAD_REFUSED = "refused"

        fun isAllowed(context: Context) = context.checkSelfPermission(MICROPHONE) == PackageManager.PERMISSION_GRANTED

        /** Returns false if the system does not let the keyboard ask. */
        fun ask(context: Context): Boolean = runCatching {
            context.startActivity(
                Intent(context, MicPermissionActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            )
        }.isSuccess
    }
}
