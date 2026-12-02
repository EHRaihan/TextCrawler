package app.linkbinder

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.linkbinder.export.EpubExporter
import app.linkbinder.export.ExportMeta
import app.linkbinder.model.Block
import app.linkbinder.model.ImageMode
import app.linkbinder.model.ItemResult
import app.linkbinder.model.MarginPreset
import app.linkbinder.model.PageSize
import app.linkbinder.model.Part
import app.linkbinder.model.PdfOptions
import app.linkbinder.pdf.PdfBuilder
import app.linkbinder.pdf.PdfFinisher
import app.linkbinder.platform.Images
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

/** PDF layout, images and encryption on a real Android runtime (they use android.graphics). */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val outDir = File(ctx.getExternalFilesDir(null), "devtest").apply { mkdirs() }

    private val para = "Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod tempor incididunt ut labore " +
        "et dolore magna aliqua. Ut enim ad minim veniam, quis nostrud exercitation ullamco laboris."

    private fun photo(): ByteArray {
        val b = Bitmap.createBitmap(1600, 900, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.rgb(30, 120, 200))
        c.drawCircle(800f, 450f, 300f, android.graphics.Paint().apply { color = Color.YELLOW })
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun items() = listOf(
        ItemResult("https://a.com/1", "First chapter", mutableListOf(Part("First chapter", "https://a.com/1", (listOf(
            Block(Block.Kind.P, "$para See <a href=\"https://a.com/2\">the second chapter</a> or <a href=\"https://web.org\">a website</a>."),
            Block(Block.Kind.PRE, "fun main() {\n    println(&quot;hi&quot;)\n}"),
            Block(Block.Kind.IMG, "https://img/1.png", marker = "A picture"),
            Block(Block.Kind.CAPTION, "The caption"),
            Block(Block.Kind.BOX, "<b>Prep</b> 10 min", marker = "At a glance"),
            Block(Block.Kind.COMMENT, "A comment", 0, "u/a · today"), Block(Block.Kind.COMMENT, "A reply", 1, "u/b · today"),
        ) + List(40) { Block(Block.Kind.P, para) }).toMutableList()))),
        ItemResult("https://a.com/2", "Second chapter", mutableListOf(Part("Second chapter", "https://a.com/2", MutableList(30) { Block(Block.Kind.P, para) }))),
    )

    private var sizes = ""

    private fun build(o: PdfOptions, password: String = ""): Pair<File, Int> {
        val img = Images.process(photo(), ImageMode.COMPRESSED)!!
        val built = PdfBuilder(o, mapOf("https://img/1.png" to img.size)).build(items())
        sizes = "layout=${built.bytes.size} jpeg=${img.jpeg.size} pages=${built.pageCount}"
        val f = File(outDir, "test_${o.pageSize.name}_${o.margin.name}.pdf")
        f.outputStream().use { PdfFinisher.finish(ctx, built, o.copy(password = password), it, mapOf("https://img/1.png" to img.jpeg)) }
        return f to built.pageCount
    }

    @Test fun pdfWithImagesLinksAndBoxes() {
        PDFBoxResourceLoader.init(ctx)
        val (f, pages) = build(PdfOptions(title = "Device test", webLinks = true))
        assertTrue(pages >= 4)
        PDDocument.load(f).use { doc ->
            val text = PDFTextStripper().getText(doc)
            assertTrue(text.contains("fun main()"))
            assertTrue(text.contains("The caption"))
            assertTrue(text.contains("u/b · today"))
            val links = (0 until doc.numberOfPages).flatMap { doc.getPage(it).annotations }.filterIsInstance<PDAnnotationLink>()
            assertTrue("external link", links.any { (it.action as? PDActionURI)?.uri == "https://web.org" })
            // TOC links + the in-book link to chapter 2 jump inside the PDF.
            assertTrue(links.count { it.action is PDActionGoTo } >= 3)
            val images = (0 until doc.numberOfPages).sumOf { p -> doc.getPage(p).resources.xObjectNames.count() }
            assertTrue("image embedded", images >= 1)
        }
        assertTrue("compressed image keeps the PDF small: final=${f.length()} $sizes", f.length() < 200_000)
    }

    @Test fun continuousPageIsOneTallPage() {
        PDFBoxResourceLoader.init(ctx)
        val (f, pages) = build(PdfOptions(pageSize = PageSize.CONTINUOUS, coverPage = false, tableOfContents = false))
        assertEquals(1, pages)
        PDDocument.load(f).use { doc -> assertTrue(doc.getPage(0).mediaBox.height > 2000f) }
    }

    @Test fun notesMarginAndPassword() {
        PDFBoxResourceLoader.init(ctx)
        val (f, _) = build(PdfOptions(margin = MarginPreset.NOTES), password = "secret123")
        PDDocument.load(f, "secret123").use { doc -> assertTrue(doc.isEncrypted) }
    }

    @Test fun grayscaleImages() {
        val g = Images.process(photo(), ImageMode.GRAYSCALE)!!
        val bmp = android.graphics.BitmapFactory.decodeByteArray(g.jpeg, 0, g.jpeg.size)
        val px = bmp.getPixel(400, 100)
        assertTrue(Math.abs(Color.red(px) - Color.blue(px)) < 12)   // grey: channels nearly equal
        assertTrue(g.size.width <= 1100)
    }

    @Test fun previewRenders() {
        val bmp = PdfBuilder(PdfOptions(coverPage = false, tableOfContents = false)).preview(items(), 600)
        assertEquals(600, bmp.width)
    }

    @Test fun epubOnDevice() {
        val bytes = EpubExporter.bytes(items(), ExportMeta("Device"))
        File(outDir, "device.epub").writeBytes(bytes)
        assertTrue(bytes.size > 1000)
    }

    /** Renders a PDF page with Android's own renderer and counts dark pixels (text actually drawn). */
    private fun inkOf(bytes: ByteArray, page: Int): Int {
        val f = File(outDir, "render.pdf").apply { writeBytes(bytes) }
        android.os.ParcelFileDescriptor.open(f, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            android.graphics.pdf.PdfRenderer(fd).use { r ->
                r.openPage(page).use { p ->
                    val bmp = Bitmap.createBitmap(p.width * 2, p.height * 2, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(Color.WHITE)
                    p.render(bmp, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    var n = 0
                    val px = IntArray(bmp.width * bmp.height); bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                    for (c in px) if (Color.red(c) < 128) n++
                    return n
                }
            }
        }
    }

    @Test fun fontsAreSlimmedAndStillDraw() {
        PDFBoxResourceLoader.init(ctx)
        app.linkbinder.platform.Fonts.init(ctx)
        val report = StringBuilder()
        for (font in listOf(app.linkbinder.model.FontChoice.SERIF, app.linkbinder.model.FontChoice.EB_GARAMOND,
                app.linkbinder.model.FontChoice.SANS)) {
            val o = PdfOptions(font = font, coverPage = false, tableOfContents = false)
            val built = PdfBuilder(o).build(items())
            val out = ByteArrayOutputStream().also { PdfFinisher.finish(ctx, built, o, it) }.toByteArray()
            report.append("$font ${built.bytes.size / 1024}K->${out.size / 1024}K; ")
            // Same ink on the page before and after: no glyph went missing.
            for (page in listOf(0, 1)) {
                val a = inkOf(built.bytes, page); val b = inkOf(out, page)
                assertTrue("$font page $page ink $a -> $b", a > 1000 && Math.abs(a - b) <= a / 100)
            }
            assertTrue("$font: ${built.bytes.size} -> ${out.size}", out.size < built.bytes.size * 0.6)
        }
        android.util.Log.i("LinkBinderTest", "font slimming: $report")
    }
}
