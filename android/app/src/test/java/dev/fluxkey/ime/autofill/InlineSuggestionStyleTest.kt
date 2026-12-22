package dev.fluxkey.ime.autofill

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.os.Parcel
import android.view.inputmethod.InlineSuggestionsRequest
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.autofill.inline.Renderer
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.common.ImageViewStyle
import androidx.autofill.inline.common.TextViewStyle
import androidx.autofill.inline.common.ViewStyle
import androidx.autofill.inline.v1.InlineSuggestionUi
import dev.fluxkey.ime.FluxThemes
import dev.fluxkey.ime.InlineSuggestionStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Compares the hand-written style with the library that password managers and the system's renderer use. */
@RunWith(RobolectricTestRunner::class)
class InlineSuggestionStyleTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val rendererInfo: Bundle = Renderer.getSupportedInlineUiVersionsAsBundle()

    private fun request(qualifiers: String = "w411dp-h891dp-xxhdpi", theme: Int = 0): InlineSuggestionsRequest {
        RuntimeEnvironment.setQualifiers(qualifiers)
        val width = context.resources.displayMetrics.widthPixels
        return InlineSuggestionStyle.createRequest(context, rendererInfo, FluxThemes.byId(theme), width)!!
    }

    @Suppress("DEPRECATION")
    private fun content(value: Any?): Any? = when (value) {
        is Bundle -> value.keySet().associateWith { content(value.get(it)) }
        is IntArray -> value.toList()
        is ColorStateList -> value.defaultColor
        else -> value
    }

    @Test fun `the style is what the library would build`() {
        val theme = FluxThemes.byId(0)
        val d = 3f
        fun px(dp: Int) = (dp * d).toInt()
        fun chip(pad: Int) = ViewStyle.Builder().setBackgroundColor(Color.TRANSPARENT).setPadding(px(pad), 0, px(pad), 0).build()
        fun icon(color: Int, size: Int) = ImageViewStyle.Builder()
            .setMaxWidth(px(size)).setMaxHeight(px(size)).setTintList(ColorStateList.valueOf(color)).build()
        fun text(color: Int, size: Float) = TextViewStyle.Builder()
            .setLayoutMargin(px(5), 0, px(5), 0).setTextColor(color).setTextSize(size)
            .setTypeface("sans-serif-medium", 0).build()
        val style = InlineSuggestionUi.newStyleBuilder()
            .setSingleIconChipStyle(chip(9))
            .setSingleIconChipIconStyle(icon(theme.keyTextColor, 22))
            .setChipStyle(chip(12))
            .setStartIconStyle(icon(theme.keyTextColor, 20))
            .setTitleStyle(text(theme.keyTextColor, 14f))
            .setSubtitleStyle(text(theme.hintTextColor, 13f))
            .setEndIconStyle(icon(theme.hintTextColor, 20))
            .build()
        val expected = UiVersions.newStylesBuilder().addStyle(style).build()
        assertEquals(content(expected), content(InlineSuggestionStyle.style(theme, d)))
    }

    @Test fun `managers and renderer accept every style after it has crossed processes`() {
        for (id in FluxThemes.ALL.indices) {
            val sent = request(theme = id)
            // The system strips what may not cross over before it passes the request on.
            InlineSuggestionsRequest::class.java.getMethod("filterContentTypes").invoke(sent)
            val parcel = Parcel.obtain()
            sent.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            val got = InlineSuggestionsRequest.CREATOR.createFromParcel(parcel)
            parcel.recycle()
            assertEquals(content(sent.inlinePresentationSpecs[0].style), content(got.inlinePresentationSpecs[0].style))
            for (spec in got.inlinePresentationSpecs) {
                assertEquals(listOf(UiVersions.INLINE_UI_VERSION_1), UiVersions.getVersions(spec.style))
                assertNotNull(InlineSuggestionUi.fromBundle(spec.style.getBundle(UiVersions.INLINE_UI_VERSION_1)!!))
            }
        }
    }

    @Test fun `the renderer applies colours and leaves the chip transparent`() {
        val theme = FluxThemes.byId(2)
        val bundle = request(theme = 2).inlinePresentationSpecs[0].style.getBundle(UiVersions.INLINE_UI_VERSION_1)!!
        val style = InlineSuggestionUi.fromBundle(bundle)!!
        val chip = LinearLayout(context).apply { setBackgroundColor(Color.WHITE) }
        val (start, end) = ImageView(context) to ImageView(context)
        val (title, subtitle) = TextView(context) to TextView(context)
        for (v in listOf(start, title, subtitle, end)) chip.addView(v)
        style.applyStyle(chip, start, title, subtitle, end)
        assertEquals(theme.keyTextColor, title.currentTextColor)
        assertEquals(theme.hintTextColor, subtitle.currentTextColor)
        assertEquals(theme.keyTextColor, start.imageTintList!!.defaultColor)
        assertEquals(Color.TRANSPARENT, (chip.background as android.graphics.drawable.ColorDrawable).color)
        style.applyStyle(chip, start)
        assertEquals(theme.keyTextColor, start.imageTintList!!.defaultColor)
    }

    @Test fun `without a renderer for this style the system keeps its popup`() {
        fun create(extras: Bundle) = InlineSuggestionStyle.createRequest(context, extras, FluxThemes.byId(0), 1000)
        assertNull(create(Bundle()))
        assertNull(create(Bundle().apply {
            putStringArrayList("androidx.autofill.inline.ui.version:key", arrayListOf("androidx.autofill.inline.ui.version:v2"))
        }))
        assertNotNull(create(rendererInfo))
    }

    @Test fun `count, specs, sizes and locales`() {
        for (q in listOf("w320dp-h480dp-hdpi", "w411dp-h891dp-xxhdpi", "w891dp-h411dp-land-xxhdpi", "w800dp-h1280dp-xhdpi")) {
            val r = request(q)
            val dm = context.resources.displayMetrics
            assertEquals(8, r.maxSuggestionCount)
            assertEquals(r.maxSuggestionCount, r.inlinePresentationSpecs.size)
            assertEquals(context.resources.configuration.locales, r.supportedLocales)
            for (spec in r.inlinePresentationSpecs) {
                assertEquals((40 * dm.density).toInt(), spec.minSize.height)
                assertEquals(spec.minSize.height, spec.maxSize.height)
                assertEquals(spec.minSize.height, spec.minSize.width)
                assertTrue(q, spec.maxSize.width in (200 * dm.density).toInt()..minOf((320 * dm.density).toInt(), dm.widthPixels * 3 / 4))
            }
        }
    }

    @Test fun `text is readable on the pill in every theme`() {
        for (t in FluxThemes.ALL) {
            assertTrue(t.name, contrast(t.keyTextColor, t.keyBgColor) >= 4.5)
            assertTrue(t.name, contrast(t.hintTextColor, t.keyBgColor) >= 3.0)
        }
    }

    private fun contrast(a: Int, b: Int): Double {
        val (x, y) = Color.luminance(a).toDouble() to Color.luminance(b).toDouble()
        return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05)
    }
}
