package app.linkbinder.platform

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import app.linkbinder.R
import app.linkbinder.model.FontChoice

/**
 * The bundled open-source (OFL) fonts: EB Garamond, Lora, Open Sans and Liberation Serif, each Regular/Bold/Italic,
 * subset to Latin scripts to keep the app small (other scripts fall back to the phone's fonts). Bold and italic
 * spans pick the right file because each family holds all three.
 */
object Fonts {
    private var context: Context? = null
    private val cache = HashMap<FontChoice, Typeface?>()

    fun init(c: Context) { context = c.applicationContext }

    private fun files(f: FontChoice): Triple<Int, Int, Int>? = when (f) {
        FontChoice.EB_GARAMOND -> Triple(R.font.ebgaramond_regular, R.font.ebgaramond_bold, R.font.ebgaramond_italic)
        FontChoice.LORA -> Triple(R.font.lora_regular, R.font.lora_bold, R.font.lora_italic)
        FontChoice.OPEN_SANS -> Triple(R.font.opensans_regular, R.font.opensans_bold, R.font.opensans_italic)
        FontChoice.LIBERATION_SERIF -> Triple(R.font.liberationserif_regular, R.font.liberationserif_bold, R.font.liberationserif_italic)
        else -> null
    }

    /** The typeface for a bundled font, or null (system fonts, custom fonts, or before [init]). */
    fun typeface(f: FontChoice): Typeface? = synchronized(cache) {
        cache.getOrPut(f) {
            val c = context ?: return@getOrPut null
            val (regular, bold, italic) = files(f) ?: return@getOrPut null
            try {
                val res = c.resources
                val family = FontFamily.Builder(Font.Builder(res, regular).setWeight(400).setSlant(FontStyle.FONT_SLANT_UPRIGHT).build())
                    .addFont(Font.Builder(res, bold).setWeight(700).setSlant(FontStyle.FONT_SLANT_UPRIGHT).build())
                    .addFont(Font.Builder(res, italic).setWeight(400).setSlant(FontStyle.FONT_SLANT_ITALIC).build())
                    .build()
                Typeface.CustomFallbackBuilder(family).setSystemFallback(if (f == FontChoice.OPEN_SANS) "sans-serif" else "serif").build()
            } catch (e: Exception) { null }
        }
    }

    const val CREDITS = "Bundled fonts: EB Garamond, Lora, Open Sans (SIL Open Font License) and Liberation Serif (SIL OFL)."
}
