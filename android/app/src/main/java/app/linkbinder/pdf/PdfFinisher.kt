package app.linkbinder.pdf

import android.content.Context
import app.linkbinder.model.PdfOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.PageMode
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageXYZDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import java.io.OutputStream
import java.security.SecureRandom
import java.util.Calendar

/** Adds what Android's PdfDocument can't: clickable contents, bookmarks, metadata and AES-256 protection. */
object PdfFinisher {
    /** [images]: JPEG bytes by image URL (already downscaled / greyscaled), drawn where the layout left room. */
    fun finish(context: Context, built: BuiltPdf, o: PdfOptions, out: OutputStream, images: Map<String, ByteArray> = emptyMap()) {
        PDFBoxResourceLoader.init(context.applicationContext)
        PDDocument.load(built.bytes).use { doc ->
            val xobjects = HashMap<String, PDImageXObject>()
            for (img in built.images) {
                if (img.page !in 0 until doc.numberOfPages) continue
                val bytes = images[img.url] ?: continue
                val x = xobjects[img.url]
                    ?: (try { JPEGFactory.createFromByteArray(doc, bytes) } catch (e: Exception) { null })?.also { xobjects[img.url] = it }
                    ?: continue
                PDPageContentStream(doc, doc.getPage(img.page), PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                    cs.drawImage(x, img.left, img.bottom, img.width, img.height)
                }
            }
            doc.documentInformation.apply {
                title = built.title
                if (o.author.isNotBlank()) author = o.author
                subject = "Compiled with LinkBinder"
                creator = "LinkBinder"
                producer = "LinkBinder"
                creationDate = Calendar.getInstance()
            }

            fun dest(page: Int, top: Float) = PDPageXYZDestination().apply {
                this.page = doc.getPage(page.coerceIn(0, doc.numberOfPages - 1))
                this.top = top.toInt()
                this.left = 0
            }

            for (l in built.links) {
                if (l.page !in 0 until doc.numberOfPages) continue
                val link = PDAnnotationLink().apply {
                    rectangle = PDRectangle(l.left, l.bottom, l.right - l.left, l.top - l.bottom)
                    borderStyle = PDBorderStyleDictionary().apply { width = 0f }
                    action = if (l.uri != null) PDActionURI().apply { uri = l.uri }
                    else PDActionGoTo().apply { destination = dest(l.targetPage, l.targetTop) }
                }
                doc.getPage(l.page).annotations.add(link)
            }

            if (built.outline.isNotEmpty()) {
                val root = PDDocumentOutline()
                doc.documentCatalog.documentOutline = root
                var current: PDOutlineItem? = null
                for (e in built.outline) {
                    val item = PDOutlineItem().apply { title = e.title; destination = dest(e.page, e.top) }
                    if (e.level == 0 || current == null) { root.addLast(item); current = item } else current.addLast(item)
                }
                root.openNode()
                doc.documentCatalog.pageMode = PageMode.USE_OUTLINES
            }

            val restricted = !o.allowPrinting || !o.allowCopying
            if (o.password.isNotEmpty() || restricted) {
                val ap = AccessPermission().apply {
                    setCanPrint(o.allowPrinting)
                    setCanPrintFaithful(o.allowPrinting)
                    setCanExtractContent(o.allowCopying)
                    setCanExtractForAccessibility(true)
                }
                val owner = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
                val policy = StandardProtectionPolicy(owner, o.password, ap).apply { encryptionKeyLength = 256 }
                doc.protect(policy)
            }
            doc.save(out)
        }
    }
}
