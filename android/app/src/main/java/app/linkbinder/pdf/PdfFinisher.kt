package app.linkbinder.pdf

import android.content.Context
import app.linkbinder.model.PdfOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.contentstream.PDContentStream
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.font.PDCIDFontType2
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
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
            slimFonts(doc)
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

    /**
     * Android's PDF engine embeds whole font files (~130 KB each, per style). Keep only the glyphs the pages draw
     * ([FontSlimmer]); a font whose usage can't be read completely is left untouched.
     */
    private fun slimFonts(doc: PDDocument) {
        val used = HashMap<COSStream, MutableSet<Int>>()
        val maps = HashMap<COSStream, ByteArray?>()   // CIDToGIDMap stream bytes, or null for Identity
        val unsafe = HashSet<COSStream>()

        fun fontsOf(res: PDResources?): Map<String, COSStream> {
            val m = HashMap<String, COSStream>()
            for (name in res?.fontNames ?: emptyList()) {
                val f = try { res!!.getFont(name) } catch (e: Exception) { null } ?: continue
                val ff = (f as? PDType0Font)?.descendantFont?.fontDescriptor?.fontFile2?.cosObject
                if (ff == null) continue
                m[name.name] = ff
                if (ff !in maps) {
                    val cid = (f.descendantFont as? PDCIDFontType2)?.cosObject?.getDictionaryObject(COSName.CID_TO_GID_MAP)
                    maps[ff] = (cid as? COSStream)?.createInputStream()?.use { it.readBytes() }
                }
            }
            return m
        }

        fun add(font: COSStream?, bytes: ByteArray) {
            font ?: return
            val set = used.getOrPut(font) { HashSet() }
            val map = maps[font]
            var i = 0
            while (i + 1 < bytes.size) {
                val cid = ((bytes[i].toInt() and 0xFF) shl 8) or (bytes[i + 1].toInt() and 0xFF)
                set += if (map != null && cid * 2 + 1 < map.size)
                    ((map[cid * 2].toInt() and 0xFF) shl 8) or (map[cid * 2 + 1].toInt() and 0xFF) else cid
                i += 2
            }
        }

        fun scan(stream: PDContentStream, res: PDResources?, depth: Int) {
            val fonts = fontsOf(res)
            val parser = PDFStreamParser(stream)
            parser.parse()
            var current: COSStream? = null
            val operands = ArrayList<Any?>()
            for (t in parser.tokens) {
                if (t is Operator) {
                    when (t.name) {
                        "Tf" -> current = (operands.firstOrNull() as? COSName)?.let { fonts[it.name] }
                        "Tj", "'", "\"" -> (operands.lastOrNull() as? COSString)?.let { add(current, it.bytes) }
                        "TJ" -> (operands.lastOrNull() as? COSArray)?.forEach { if (it is COSString) add(current, it.bytes) }
                        "Do" -> (operands.firstOrNull() as? COSName)?.let { n ->
                            val x = try { res?.getXObject(n) } catch (e: Exception) { null }
                            if (x is PDFormXObject) {
                                if (depth < 8) scan(x, x.resources ?: res, depth + 1)
                                else fontsOf(x.resources).values.forEach { unsafe += it }
                            }
                        }
                    }
                    operands.clear()
                } else operands += t
            }
        }

        try {
            for (page in doc.pages) scan(page, page.resources, 0)
        } catch (e: Exception) {
            return   // couldn't read the pages completely: keep every font as it is
        }
        for ((stream, gids) in used) {
            if (stream in unsafe || gids.isEmpty()) continue
            try {
                val original = stream.createInputStream().use { it.readBytes() }
                val slim = FontSlimmer.slim(original, gids) ?: continue
                if (slim.size >= original.size) continue
                stream.createOutputStream(COSName.FLATE_DECODE).use { it.write(slim) }
                stream.setInt(COSName.LENGTH1, slim.size)
            } catch (e: Exception) { }
        }
    }
}
