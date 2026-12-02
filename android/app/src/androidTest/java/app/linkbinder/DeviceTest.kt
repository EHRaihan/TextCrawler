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

    private fun build(o: PdfOptions, password: String = ""): Pair<File, Int> {
        val img = Images.process(photo(), ImageMode.COMPRESSED)!!
        val built = PdfBuilder(o, mapOf("https://img/1.png" to img.size)).build(items())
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
        assertTrue("compressed image keeps the PDF small: ${f.length()}", f.length() < 400_000)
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
}
