package dev.fluxkey.ime

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.hardware.input.InputManager
import android.net.Uri
import android.os.Looper
import android.provider.Settings
import android.view.InputDevice
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import dev.fluxkey.ime.keys.inputDevice
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.ExecutorService

/** What the tests of the settings screens share: finding what is on screen, and waiting for the background work. */
internal fun Activity.shownViews(): List<View> {
    fun walk(v: View): List<View> = if (v.visibility != View.VISIBLE) emptyList() else
        listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { walk(g.getChildAt(it)) } }.orEmpty())
    return walk(window.decorView)
}

internal fun Activity.shownText() = shownViews().filterIsInstance<TextView>().joinToString("\n") { it.text }

/** The visible view that reads or is described as [label], or null. A caption on a second line does not count. */
internal fun Activity.find(label: String): View? = shownViews().lastOrNull {
    it.contentDescription?.toString() == label || (it as? TextView)?.text?.toString()?.substringBefore('\n') == label
}

/** Clicks the view called [label], or the row it is in. */
internal fun Activity.tap(label: String) {
    val found = checkNotNull(find(label)) { "no \"$label\" in:\n${shownText()}" }
    generateSequence(found) { it.parent as? View }.first { it.hasOnClickListeners() || it.isClickable }.performClick()
    settle()
}

/** Finishes the work the activity has running and shows its result. */
internal fun Activity.settle() {
    shadowOf(Looper.getMainLooper()).idle()
    if (this is SettingsActivity) {
        val f = SettingsActivity::class.java.getDeclaredField("io").apply { isAccessible = true }
        (f.get(this) as ExecutorService).submit {}.get()
        shadowOf(Looper.getMainLooper()).idle()
    }
}

/** Hands the picked document to Settings, as the system's file chooser does. */
internal fun SettingsActivity.picked(request: Int, uri: Uri, wait: Boolean = true) {
    SettingsActivity::class.java
        .getDeclaredMethod("onActivityResult", Int::class.java, Int::class.java, Intent::class.java)
        .apply { isAccessible = true }
        .invoke(this, request, Activity.RESULT_OK, Intent().setData(uri))
    if (wait) settle() else shadowOf(Looper.getMainLooper()).idle()
}

/** Puts the keyboard in the system's list of enabled keyboards, and in use if [current]. */
internal fun installKeyboard(enabled: Boolean, current: Boolean) {
    val app = RuntimeEnvironment.getApplication()
    val id = ComponentName(app, FluxKeyImeService::class.java)
    val info = InputMethodInfo(app.packageName, id.className, "FluxKey", null)
    val imm = app.getSystemService(InputMethodManager::class.java)
    shadowOf(imm).setEnabledInputMethodInfoList(if (enabled) listOf(info) else emptyList())
    Settings.Secure.putString(
        app.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD,
        if (current) id.flattenToShortString() else "com.example.other/.Keyboard",
    )
}

/** Makes this a phone with keys of its own, on which somebody has typed. */
internal fun haveKeys() {
    val app = RuntimeEnvironment.getApplication()
    FluxPrefs(app).realKeysUsed = true
    shadowOf(app.getSystemService(InputManager::class.java)).addInputDevice(inputDevice(5, "keys", InputDevice.SOURCE_KEYBOARD, isAlphabetic = true))
}
