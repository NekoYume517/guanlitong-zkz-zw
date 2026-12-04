package com.sdmu.zkz

import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * 在 PDF 文字层所有字符之间插入 U+200B（零宽空格）。
 *
 * 渲染仍由原字体映射决定，页面像素不变；但复制 / 文字提取得到的文本不再连续，
 * 「准考证」等关键词因此匹配不到，避免打印店服务端按关键词加价。
 *
 * 逐个顶层对象识别 ToUnicode CMap，把每个映射值改成「每个字符后 + U+200B」，
 * 然后用未压缩的 CMap 替换原流，最后重建 xref。已经带 U+200B 的值不会重复追加。
 * 只处理传统 `trailer` + 顶层对象结构的 PDF；对象流 / 加密 PDF 会明确失败。
 */
object ZwPdfPatcher {

    private val ZWSP = Char(0x200B) // 零宽空格

    private val OBJECT = Regex("(?<![0-9])(\\d+)\\s+0\\s+obj")
    private val STREAM_HEAD = Regex("stream\r?\n")
    private val BFRANGE = Regex("<([0-9a-fA-F]{4})>\\s*<([0-9a-fA-F]{4})>\\s*<([0-9a-fA-F]{4})>")
    private val BFRANGE_BLOCK = Regex("beginbfrange(.*?)endbfrange", RegexOption.DOT_MATCHES_ALL)
    private val BFCHAR_BLOCK = Regex("beginbfchar(.*?)endbfchar", RegexOption.DOT_MATCHES_ALL)
    private val BFCHAR_PAIR = Regex("<([0-9a-fA-F]{4})>\\s*<([0-9a-fA-F]+)>")
    private val SIZE = Regex("/Size\\s+(\\d+)")
    private val ROOT = Regex("/Root\\s+(\\d+)\\s+0\\s+R")
    private val INFO = Regex("/Info\\s+(\\d+)\\s+0\\s+R")
    private val ID = Regex("/ID\\s*\\[[^\\]]*\\]")

    private const val MAX_STREAM_BYTES = 64 * 1024 * 1024

    class Result(val patchedObjects: Int, val bytes: ByteArray)

    /** 处理失败时抛出带中文说明的 [IllegalArgumentException]。 */
    fun patch(input: ByteArray): Result {
        require(input.isNotEmpty()) { "PDF 内容为空" }
        val d = String(input, Charsets.ISO_8859_1)

        val starts = OBJECT.findAll(d)
            .map { it.range.first to it.groupValues[1].toInt() }
            .sortedBy { it.first }
            .toList()
        require(starts.isNotEmpty()) { "不是可识别的 PDF：没有找到对象" }

        val trailerOffset = d.lastIndexOf("trailer")
        require(trailerOffset >= 0) { "不支持的 PDF 结构：缺少传统 trailer（可能是对象流或加密 PDF）" }
        val trailer = d.substring(trailerOffset, minOf(d.length, trailerOffset + 800))
        val size = SIZE.find(trailer)?.groupValues?.get(1)?.toIntOrNull()
            ?: (starts.maxOf { it.second } + 1)
        val root = ROOT.find(trailer)?.groupValues?.get(1)
        val info = INFO.find(trailer)?.groupValues?.get(1)
        val id = ID.find(trailer)?.value

        val blocks = LinkedHashMap<Int, String>()
        starts.forEachIndexed { index, (offset, number) ->
            val end = if (index + 1 < starts.size) starts[index + 1].first else trailerOffset
            blocks[number] = d.substring(offset, end)
        }

        val patched = HashMap<Int, String>()
        blocks.forEach { (number, block) ->
            val head = STREAM_HEAD.find(block) ?: return@forEach
            val streamEnd = block.indexOf("endstream", head.range.last + 1)
            if (streamEnd < 0) return@forEach
            val dictionary = block.substring(0, head.range.first)
            var raw = block.substring(head.range.last + 1, streamEnd)
            raw = when {
                raw.endsWith("\r\n") -> raw.dropLast(2)
                raw.endsWith("\n") || raw.endsWith("\r") -> raw.dropLast(1)
                else -> raw
            }
            val data = if ("FlateDecode" in dictionary) {
                val compressed = raw.toByteArray(Charsets.ISO_8859_1)
                val inflated = inflate(compressed)
                    ?: inflate(compressed, rawDeflate = true)
                    ?: return@forEach
                String(inflated, Charsets.ISO_8859_1)
            } else {
                raw
            }
            if (!data.contains("begincmap") &&
                !data.contains("beginbfrange") &&
                !data.contains("beginbfchar")
            ) {
                return@forEach
            }
            val mapping = parseCmap(data)
            if (mapping.isEmpty()) return@forEach

            var changed = false
            mapping.keys.toList().forEach { code ->
                val value = mapping[code] ?: return@forEach
                val spaced = insertZeroWidth(value)
                if (spaced != value) {
                    mapping[code] = spaced
                    changed = true
                }
            }
            if (!changed) return@forEach

            val newCmap = buildCmap(mapping)
            patched[number] = "<< /Length ${newCmap.toByteArray(Charsets.ISO_8859_1).size} >>\n" +
                "stream\n$newCmap" + "endstream"
        }

        // 没有任何命中时保留原文件，避免无意义地重写结构。
        if (patched.isEmpty()) return Result(0, input)

        val out = ByteArrayOutputStream(input.size + 1024)
        out.write("%PDF-1.4\n".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(0x25, 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), 0x0A))

        val offsets = HashMap<Int, Int>()
        blocks.keys.sorted().forEach { number ->
            val inner = patched[number] ?: innerOf(blocks.getValue(number))
            offsets[number] = out.size()
            out.write("$number 0 obj\n".toByteArray(Charsets.ISO_8859_1))
            out.write(inner.toByteArray(Charsets.ISO_8859_1))
            out.write("\nendobj\n".toByteArray(Charsets.ISO_8859_1))
        }

        val xref = out.size()
        out.write("xref\n0 $size\n0000000000 65535 f \n".toByteArray(Charsets.ISO_8859_1))
        for (number in 1 until size) {
            val offset = (offsets[number] ?: 0).toString().padStart(10, '0')
            out.write("$offset 00000 n \n".toByteArray(Charsets.ISO_8859_1))
        }
        val trailerOut = buildString {
            append("trailer\n<< /Size ").append(size)
            root?.let { append(" /Root ").append(it).append(" 0 R") }
            info?.let { append(" /Info ").append(it).append(" 0 R") }
            id?.let { append(' ').append(it) }
            append(" >>\nstartxref\n").append(xref).append("\n%%EOF\n")
        }
        out.write(trailerOut.toByteArray(Charsets.ISO_8859_1))
        return Result(patched.size, out.toByteArray())
    }

    /** 每个字符后追加 U+200B；下一个字符已经是 U+200B 时不重复追加，保证可重复处理。 */
    private fun insertZeroWidth(value: String): String = buildString {
        var i = 0
        while (i < value.length) {
            val codePoint = value.codePointAt(i)
            val width = Character.charCount(codePoint)
            append(value, i, i + width)
            i += width
            val next = if (i < value.length) value.codePointAt(i) else -1
            if (codePoint != 0x200B && next != 0x200B) append(ZWSP)
        }
    }

    /** 解析 CMap 中的 bfrange 与 bfchar；值可能是多字符。 */
    private fun parseCmap(text: String): LinkedHashMap<Int, String> {
        val mapping = LinkedHashMap<Int, String>()
        BFRANGE_BLOCK.findAll(text).forEach { block ->
            BFRANGE.findAll(block.groupValues[1]).forEach { match ->
                val lo = match.groupValues[1].toInt(16)
                val hi = match.groupValues[2].toInt(16)
                val dst = match.groupValues[3].toInt(16)
                if (hi < lo || hi - lo > 0xFFFF) return@forEach
                for (code in lo..hi) {
                    mapping[code] = (dst + (code - lo)).toChar().toString()
                }
            }
        }
        BFCHAR_BLOCK.findAll(text).forEach { block ->
            BFCHAR_PAIR.findAll(block.groupValues[1]).forEach { pair ->
                val src = pair.groupValues[1].toInt(16)
                val hex = pair.groupValues[2]
                if (hex.length % 4 != 0) return@forEach
                val value = buildString {
                    var i = 0
                    while (i < hex.length) {
                        append(hex.substring(i, i + 4).toInt(16).toChar())
                        i += 4
                    }
                }
                if (value.isNotEmpty()) mapping[src] = value
            }
        }
        return mapping
    }

    private fun buildCmap(mapping: LinkedHashMap<Int, String>): String {
        val lines = mutableListOf(
            "/CIDInit /ProcSet findresource begin",
            "12 dict begin",
            "begincmap",
            "/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def",
            "/CMapName /Adobe-Identity-UCS def",
            "/CMapType 2 def",
            "1 begincodespacerange",
            "<0000> <FFFF>",
            "endcodespacerange",
        )
        val items = mapping.entries.sortedBy { it.key }
        items.chunked(100).forEach { chunk ->
            lines += "${chunk.size} beginbfchar"
            chunk.forEach { (code, value) -> lines += "<${hex4(code)}> <${escapeHex(value)}>" }
            lines += "endbfchar"
        }
        lines += listOf(
            "endcmap",
            "CMapName currentdict /CMap defineresource pop",
            "end",
            "end",
        )
        return lines.joinToString("\n") + "\n"
    }

    private fun innerOf(block: String): String {
        val match = Regex("^(\\d+)\\s+0\\s+obj").find(block)
        var inner = if (match != null) block.substring(match.range.last + 1) else block
        val end = inner.lastIndexOf("endobj")
        if (end >= 0) inner = inner.substring(0, end)
        return inner.trim { it == '\r' || it == '\n' }
    }

    private fun inflate(raw: ByteArray, rawDeflate: Boolean = false): ByteArray? {
        val inflater = Inflater(rawDeflate)
        return try {
            inflater.setInput(raw)
            val out = ByteArrayOutputStream(minOf(raw.size * 4, MAX_STREAM_BYTES))
            val buffer = ByteArray(8192)
            while (!inflater.finished()) {
                val n = inflater.inflate(buffer)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                    continue
                }
                out.write(buffer, 0, n)
                if (out.size() > MAX_STREAM_BYTES) return null
            }
            if (out.size() == 0) null else out.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            inflater.end()
        }
    }

    private fun hex4(code: Int): String = code.toString(16).uppercase().padStart(4, '0')

    private fun escapeHex(value: String): String = buildString {
        value.forEach { append(hex4(it.code)) }
    }
}
