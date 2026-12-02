package app.linkbinder.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FontSlimmerTest {
    private val font = File("src/main/res/font/lora_regular.ttf").readBytes()

    @Test fun keepsOnlyUsedGlyphsAndNumbering() {
        val before = FontSlimmer.nonEmptyGlyphs(font)
        val slim = FontSlimmer.slim(font, setOf(36, 37, 38, 72, 73))!!
        val after = FontSlimmer.nonEmptyGlyphs(slim)
        assertTrue("before=$before after=$after", before > 300 && after in 2..12)
        assertTrue("size ${font.size} -> ${slim.size}", slim.size < font.size / 3)
        File("build/slim-lora.ttf").writeBytes(slim)   // checked with fontTools in development
    }

    @Test fun rejectsNonTrueType() = assertNull(FontSlimmer.slim("OTTO-not-a-font-really".toByteArray(), setOf(1)))

    @Test fun idempotent() {
        val once = FontSlimmer.slim(font, setOf(40, 41))!!
        val twice = FontSlimmer.slim(once, setOf(40, 41))!!
        assertEquals(FontSlimmer.nonEmptyGlyphs(once), FontSlimmer.nonEmptyGlyphs(twice))
    }
}
