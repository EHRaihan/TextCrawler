package app.linkbinder.pdf

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Shrinks an embedded TrueType font to the glyphs a document uses, without renumbering anything: unused glyph
 * outlines are emptied (glyph IDs stay valid, so the PDF's text needs no rewriting), and tables a PDF viewer
 * never needs are dropped. Android's PDF engine embeds whole fonts; this typically turns ~130 KB per font into
 * ~15–30 KB. Pure Kotlin, so it is unit-tested on the JVM.
 */
object FontSlimmer {
    /** Tables that only matter for layout engines or hinting, not for drawing already-positioned glyphs. */
    private val DROP = setOf("GSUB", "GPOS", "GDEF", "BASE", "JSTF", "MATH", "DSIG", "hdmx", "VDMX", "LTSH", "kern",
        "morx", "mort", "feat", "prop", "STAT", "meta", "PCLT", "VORG", "COLR", "CPAL",
        "SVG ", "sbix", "CBDT", "CBLC", "EBDT", "EBLC", "EBSC", "avar", "fvar", "gvar", "HVAR", "MVAR", "VVAR", "cvar")

    private class Table(val tag: String, var data: ByteArray)

    private fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    private fun s16(b: ByteArray, o: Int) = u16(b, o).toShort().toInt()
    private fun u32(b: ByteArray, o: Int) = ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or
        ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)

    private fun parse(font: ByteArray): List<Table>? {
        if (font.size < 12) return null
        val version = u32(font, 0)
        if (version != 0x00010000L && version != 0x74727565L) return null   // TrueType outlines only (not CFF/'OTTO')
        val n = u16(font, 4)
        return (0 until n).map { i ->
            val r = 12 + i * 16
            val tag = String(font, r, 4, Charsets.ISO_8859_1)
            val off = u32(font, r + 8).toInt(); val len = u32(font, r + 12).toInt()
            if (off < 0 || len < 0 || off + len > font.size) return null
            Table(tag, font.copyOfRange(off, off + len))
        }
    }

    /** Glyph IDs referenced by composite glyphs, recursively. */
    private fun closure(glyf: ByteArray, offsets: LongArray, used: Set<Int>): Set<Int> {
        val all = HashSet<Int>()
        val stack = ArrayDeque(used.filter { it >= 0 && it < offsets.size - 1 })
        while (stack.isNotEmpty()) {
            val g = stack.removeLast()
            if (!all.add(g)) continue
            val start = offsets[g].toInt(); val end = offsets[g + 1].toInt()
            if (end - start < 10 || end > glyf.size) continue
            if (s16(glyf, start) >= 0) continue          // simple glyph
            var p = start + 10
            while (p + 4 <= end) {                       // composite: walk components
                val flags = u16(glyf, p); val comp = u16(glyf, p + 2)
                if (comp < offsets.size - 1) stack.add(comp)
                p += 4 + (if (flags and 0x0001 != 0) 4 else 2)
                p += when {
                    flags and 0x0008 != 0 -> 2
                    flags and 0x0040 != 0 -> 4
                    flags and 0x0080 != 0 -> 8
                    else -> 0
                }
                if (flags and 0x0020 == 0) break         // MORE_COMPONENTS
            }
        }
        return all
    }

    /**
     * Returns the slimmed font, or null when the font can't be handled (CFF, broken tables): the caller then keeps
     * the original. Glyph 0 (.notdef) is always kept.
     */
    fun slim(font: ByteArray, usedGlyphs: Set<Int>): ByteArray? = try {
        val tables = parse(font) ?: return null
        val head = tables.firstOrNull { it.tag == "head" } ?: return null
        val maxp = tables.firstOrNull { it.tag == "maxp" } ?: return null
        val loca = tables.firstOrNull { it.tag == "loca" } ?: return null
        val glyf = tables.firstOrNull { it.tag == "glyf" } ?: return null
        val numGlyphs = u16(maxp.data, 4)
        val longLoca = s16(head.data, 50) == 1
        val offsets = LongArray(numGlyphs + 1) { i ->
            if (longLoca) u32(loca.data, i * 4) else u16(loca.data, i * 2) * 2L
        }
        val keep = closure(glyf.data, offsets, usedGlyphs + 0)

        // New glyf: kept outlines (4-byte aligned), every other glyph empty.
        val g = ByteArrayOutputStream()
        val newOffsets = LongArray(numGlyphs + 1)
        for (i in 0 until numGlyphs) {
            newOffsets[i] = g.size().toLong()
            if (i in keep) {
                val s = offsets[i].toInt(); val e = offsets[i + 1].toInt()
                if (e > s && e <= glyf.data.size) {
                    g.write(glyf.data, s, e - s)
                    while (g.size() % 4 != 0) g.write(0)
                }
            }
        }
        newOffsets[numGlyphs] = g.size().toLong()
        glyf.data = g.toByteArray()
        val lb = ByteBuffer.allocate((numGlyphs + 1) * 4)
        newOffsets.forEach { lb.putInt(it.toInt()) }
        loca.data = lb.array()
        head.data = head.data.copyOf().also { it[50] = 0; it[51] = 1; for (k in 8..11) it[k] = 0 }   // long loca; checksum adj. later
        // 'post' version 3: no glyph names.
        tables.firstOrNull { it.tag == "post" }?.let { p ->
            if (p.data.size >= 32) p.data = p.data.copyOf(32).also { it[0] = 0; it[1] = 3; it[2] = 0; it[3] = 0 }
        }
        write(tables.filter { it.tag !in DROP })
    } catch (e: Exception) {
        null
    }

    private fun checksum(b: ByteArray): Long {
        var sum = 0L
        val padded = if (b.size % 4 == 0) b else b.copyOf((b.size + 3) / 4 * 4)
        for (i in padded.indices step 4) sum = (sum + u32(padded, i)) and 0xFFFFFFFFL
        return sum
    }

    private fun write(tables: List<Table>): ByteArray {
        val sorted = tables.sortedBy { it.tag }
        val n = sorted.size
        var pow = 1; var log = 0
        while (pow * 2 <= n) { pow *= 2; log++ }
        val headerLen = 12 + 16 * n
        val out = ByteBuffer.allocate(headerLen + sorted.sumOf { (it.data.size + 3) / 4 * 4 })
        out.putInt(0x00010000); out.putShort(n.toShort()); out.putShort((pow * 16).toShort())
        out.putShort(log.toShort()); out.putShort((n * 16 - pow * 16).toShort())
        var offset = headerLen
        for (t in sorted) {
            out.put(t.tag.toByteArray(Charsets.ISO_8859_1)); out.putInt(checksum(t.data).toInt())
            out.putInt(offset); out.putInt(t.data.size)
            offset += (t.data.size + 3) / 4 * 4
        }
        for (t in sorted) { out.put(t.data); repeat((4 - t.data.size % 4) % 4) { out.put(0) } }
        val bytes = out.array()
        // head.checkSumAdjustment = 0xB1B0AFBA - checksum(whole font)
        val headIndex = sorted.indexOfFirst { it.tag == "head" }
        if (headIndex >= 0) {
            val headOff = u32(bytes, 12 + headIndex * 16 + 8).toInt()
            val adj = (0xB1B0AFBAL - checksum(bytes)) and 0xFFFFFFFFL
            ByteBuffer.wrap(bytes).putInt(headOff + 8, adj.toInt())
        }
        return bytes
    }

    /** Number of glyphs with outline data (for tests). */
    fun nonEmptyGlyphs(font: ByteArray): Int {
        val tables = parse(font) ?: return -1
        val head = tables.first { it.tag == "head" }; val maxp = tables.first { it.tag == "maxp" }
        val loca = tables.first { it.tag == "loca" }
        val n = u16(maxp.data, 4); val longLoca = s16(head.data, 50) == 1
        val off = LongArray(n + 1) { i -> if (longLoca) u32(loca.data, i * 4) else u16(loca.data, i * 2) * 2L }
        return (0 until n).count { off[it + 1] > off[it] }
    }
}
