package dev.fluxkey.ime.autofill

import android.util.Size
import android.view.SurfaceControlViewHost
import android.view.inputmethod.InlineSuggestion
import android.view.inputmethod.InlineSuggestionInfo
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.inline.InlineContentView
import android.widget.inline.InlinePresentationSpec
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy

/**
 * Suggestions as the system hands them out, with this class playing the process that renders them. The
 * types it needs are not in the SDK, so it reaches them by reflection; everything between them and the
 * keyboard is the framework's own code.
 */
class RemoteChip(
    val width: Int,
    pinned: Boolean = false,
    private val auto: Boolean = true,
    spec: InlinePresentationSpec = spec(),
) {
    /** The size the keyboard asked for, once it has. */
    var asked: Size? = null
        private set
    private var callback: Any? = null

    val suggestion: InlineSuggestion = run {
        val providerType = Class.forName("com.android.internal.view.inline.IInlineContentProvider")
        val provider = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(providerType)) { self, method, args ->
            when (method.name) {
                "provideContent" -> {
                    asked = Size(args[0] as Int, args[1] as Int)
                    callback = args[2]
                    if (auto) answer()
                    null
                }
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args[0]
                "toString" -> "provider"
                else -> null
            }
        }
        val info = InlineSuggestionInfo::class.java.getMethod(
            "newInlineSuggestionInfo", InlinePresentationSpec::class.java, String::class.java,
            Array<String>::class.java, String::class.java, Boolean::class.javaPrimitiveType,
        ).invoke(null, spec, InlineSuggestionInfo.SOURCE_AUTOFILL, null, InlineSuggestionInfo.TYPE_SUGGESTION, pinned)
        InlineSuggestion::class.java.getConstructor(InlineSuggestionInfo::class.java, providerType)
            .newInstance(info, provider) as InlineSuggestion
    }

    /** Delivers the finished view, or the news that there is none. */
    fun answer(rendered: Boolean = true) {
        call("onContent", if (rendered) surfacePackage() else null, width, asked!!.height)
    }

    private fun surfacePackage(): SurfaceControlViewHost.SurfacePackage {
        val type = Class.forName("android.view.ISurfaceControlViewHost")
        val remote = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(type)) { _, _, _ -> null }
        return Shadow.newInstanceOf(SurfaceControlViewHost.SurfacePackage::class.java).also {
            ReflectionHelpers.setField(it, "mRemoteInterface", remote)
        }
    }

    fun tap() = call("onClick")

    private fun call(name: String, vararg args: Any?) {
        val type = Class.forName("com.android.internal.view.inline.IInlineContentCallback")
        type.methods.first { it.name == name }.invoke(callback, *args)
    }

    companion object {
        fun spec(min: Size = Size(10, 10), max: Size = Size(2000, 400)): InlinePresentationSpec =
            InlinePresentationSpec.Builder(min, max).build()
    }
}

fun response(vararg chips: RemoteChip): InlineSuggestionsResponse =
    InlineSuggestionsResponse::class.java.getMethod("newInlineSuggestionsResponse", List::class.java)
        .invoke(null, chips.map { it.suggestion }) as InlineSuggestionsResponse

fun chipViews(root: android.view.View): List<InlineContentView> = when (root) {
    is InlineContentView -> listOf(root)
    is android.view.ViewGroup -> (0 until root.childCount).flatMap { chipViews(root.getChildAt(it)) }
    else -> emptyList()
}
