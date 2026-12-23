package dev.fluxkey.ime

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build

data class ClipboardChip(
    val displayLabel: String,
    val pasteText: String,
    val isOtp: Boolean,
)

/**
 * Zero-clutter, privacy-respecting smart clipboard monitor:
 * - Inspects `primaryClipDescription` timestamp FIRST so Android 12–15 clipboard-access toasts
 *   never fire for stale or already-checked clips.
 * - Masks `EXTRA_IS_SENSITIVE` password-manager clips (`Paste ••••••••`) instead of exposing secrets.
 * - Extracts 4–8 digit OTP / 2FA codes automatically (`"Your code is 847291"` -> paste `847291`).
 * - Surfaces a single translucent paste chip for clips copied within the last 60 seconds,
 *   never repeating an already pasted clip unless re-copied with a newer timestamp.
 */
class SmartClipboardMonitor(
    context: Context,
    private val onCopied: () -> Unit = {},
    private val isEnabled: () -> Boolean = { true },
) {
    private val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    private var lastCheckedTs: Long = -1L
    private var lastSeenRaw: String = ""
    private var lastSeenMs: Long = 0L
    private var lastSeenSensitive: Boolean = false
    private var consumedTs: Long = -1L
    private var consumedRaw: String = ""

    private val otpRegex = Regex("""(?<!\d)\d{4,8}(?!\d)""")

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (isEnabled()) {
            refreshFromSystem(fromCallback = true)
            onCopied()
        }
    }

    fun start() {
        runCatching { cm?.addPrimaryClipChangedListener(clipListener) }
    }

    fun stop() {
        runCatching { cm?.removePrimaryClipChangedListener(clipListener) }
    }

    private fun isSensitiveDesc(desc: ClipDescription?): Boolean {
        val extras = desc?.extras ?: return false
        val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ClipDescription.EXTRA_IS_SENSITIVE
        } else {
            "android.content.extra.IS_SENSITIVE"
        }
        return extras.getBoolean(key, false) || extras.getBoolean("android.content.extra.IS_SENSITIVE", false)
    }

    fun refreshFromSystem(fromCallback: Boolean = false) {
        if (!isEnabled()) return
        val mgr = cm ?: return
        val now = System.currentTimeMillis()

        // Check ClipDescription metadata BEFORE reading `primaryClip` to avoid triggering
        // Android 12–15 clipboard-access notifications on stale or already-checked clips!
        val desc = runCatching { mgr.primaryClipDescription }.getOrNull()
        if (desc == null) {
            // Cleared, for example by a password manager: stop offering the old text.
            forgetClip()
            return
        }
        val descTs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) desc.timestamp else 0L
        if (!fromCallback && descTs > 0L) {
            val age = now - descTs
            if (age < 0L || age > 60_000L || descTs == lastCheckedTs) {
                return
            }
        }

        val clip = runCatching { mgr.primaryClip }.getOrNull() ?: return
        val clipTs = if (descTs > 0L) descTs else now
        lastCheckedTs = clipTs
        val text = if (clip.itemCount > 0) clip.getItemAt(0)?.text?.toString()?.trim().orEmpty() else ""
        if (text.isEmpty() || text.length > 2048) {
            // An image or a long text replaced the clip we knew.
            forgetClip()
            return
        }
        val sensitive = isSensitiveDesc(clip.description ?: desc)

        if (clipTs > lastSeenMs || text != lastSeenRaw) {
            lastSeenRaw = text
            lastSeenMs = clipTs
            lastSeenSensitive = sensitive
            if (clipTs != consumedTs) {
                consumedRaw = ""
            }
        }
    }

    private fun forgetClip() {
        lastSeenRaw = ""
        lastSeenSensitive = false
    }

    /** Returns a fresh ClipboardChip if something was copied in the last 60 seconds and not yet pasted. */
    fun getFreshChip(): ClipboardChip? {
        if (!isEnabled()) return null
        refreshFromSystem(fromCallback = false)
        if (lastSeenRaw.isEmpty()) return null
        if (lastSeenMs == consumedTs && lastSeenRaw == consumedRaw) return null
        val ageMs = System.currentTimeMillis() - lastSeenMs
        if (ageMs < 0L || ageMs > 60_000L) return null

        if (lastSeenSensitive) {
            return ClipboardChip("Paste ••••••••", lastSeenRaw, isOtp = false)
        }

        // Check for OTP / 2FA verification code inside short SMS/notification clips.
        if (lastSeenRaw.length <= 160) {
            val lower = lastSeenRaw.lowercase()
            val looksLikeOtpMsg = lastSeenRaw.all { it.isDigit() } ||
                lower.contains("code") || lower.contains("otp") ||
                lower.contains("verify") || lower.contains("verification") ||
                lower.contains("passcode") || lower.contains("pin")
            if (looksLikeOtpMsg) {
                val m = otpRegex.find(lastSeenRaw)
                if (m != null) {
                    val code = m.value
                    return ClipboardChip("Paste $code", code, isOtp = true)
                }
            }
        }

        val singleLine = lastSeenRaw.replace('\n', ' ').trim()
        val preview = if (singleLine.length > 24) singleLine.substring(0, 24) + "…" else singleLine
        return ClipboardChip("Paste \"$preview\"", lastSeenRaw, isOtp = false)
    }

    fun markConsumed() {
        consumedRaw = lastSeenRaw
        consumedTs = lastSeenMs
    }
}
