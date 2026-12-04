package com.sdmu.zkz

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

class ZwPdfPatcherTest {

    private val zwsp = Char(0x200B)

    @Test
    fun `bfchar 中的每个字符后都插入零宽空格`() {
        val pdf = buildPdf(cmap(cmapped = true), compressed = false)

        val result = ZwPdfPatcher.patch(pdf)

        assertEquals(1, result.patchedObjects)
        val text = String(result.bytes, Charsets.ISO_8859_1)
        assertTrue(text.contains("<0001> <51C6200B>"))
        assertTrue(text.contains("<0002> <8003200B>"))
        assertTrue(text.contains("<0003> <8BC1200B>"))
        assertFalse(text.contains("<0001> <51C6>"))
        // bfchar 块里的连续三元组不能被当成 bfrange。
        assertTrue(text.contains("3 beginbfchar"))
        assertFalse(text.contains("4 beginbfchar"))
        assertTrue(text.contains("/Root 1 0 R"))
    }

    @Test
    fun `FlateDecode 的 CMap 也能处理`() {
        val pdf = buildPdf(cmap(cmapped = true), compressed = true)

        val result = ZwPdfPatcher.patch(pdf)

        assertEquals(1, result.patchedObjects)
        val text = String(result.bytes, Charsets.ISO_8859_1)
        assertTrue(text.contains("<0001> <51C6200B>"))
    }

    @Test
    fun `非准考证字符也会插入零宽空格`() {
        val pdf = buildPdf(cmap(cmapped = false), compressed = false)

        val result = ZwPdfPatcher.patch(pdf)

        assertEquals(1, result.patchedObjects)
        val text = String(result.bytes, Charsets.ISO_8859_1)
        assertTrue(text.contains("<0001> <4E2D200B>"))
        assertTrue(text.contains("<0002> <6587200B>"))
    }

    @Test
    fun `重复处理不会叠加零宽空格`() {
        val once = ZwPdfPatcher.patch(buildPdf(cmap(cmapped = true), compressed = false))

        val twice = ZwPdfPatcher.patch(once.bytes)

        assertEquals(0, twice.patchedObjects)
        org.junit.Assert.assertArrayEquals(once.bytes, twice.bytes)
    }



    @Test
    fun `代理对字符只在完整字符后插入`() {
        val cmap = """
            /CIDInit /ProcSet findresource begin
            12 dict begin
            begincmap
            /CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def
            /CMapName /Adobe-Identity-UCS def
            /CMapType 2 def
            1 begincodespacerange
            <0000> <FFFF>
            endcodespacerange
            1 beginbfchar
            <0001> <D83DDE00>
            endbfchar
            endcmap
            CMapName currentdict /CMap defineresource pop
            end
            end
        """.trimIndent()

        val result = ZwPdfPatcher.patch(buildPdf(cmap, compressed = false))

        assertEquals(1, result.patchedObjects)
        val text = String(result.bytes, Charsets.ISO_8859_1)
        assertTrue(text.contains("<0001> <D83DDE00200B>"))
        assertFalse(text.contains("<0001> <D83D200B"))
    }

    @Test
    fun `bfrange 区间映射也能处理`() {
        val cmap = """
            /CIDInit /ProcSet findresource begin
            12 dict begin
            begincmap
            /CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def
            /CMapName /Adobe-Identity-UCS def
            /CMapType 2 def
            1 begincodespacerange
            <0000> <FFFF>
            endcodespacerange
            1 beginbfrange
            <0001> <0001> <51C6>
            endbfrange
            endcmap
            CMapName currentdict /CMap defineresource pop
            end
            end
        """.trimIndent()

        val result = ZwPdfPatcher.patch(buildPdf(cmap, compressed = false))

        assertEquals(1, result.patchedObjects)
        assertTrue(String(result.bytes, Charsets.ISO_8859_1).contains("<0001> <51C6200B>"))
    }

    @Test
    fun `敏感文件名自动改成安全名`() {
        assertEquals("doc_all_abcdef.pdf", outputName("准考证-张三.pdf", "abcdef1234567890"))
        assertEquals("doc_all_abcdef.pdf", outputName("期末考试安排.pdf", "abcdef1234567890"))
    }

    @Test
    fun `普通文件名保留原名`() {
        assertEquals("课程笔记_zw.pdf", outputName("课程笔记.pdf", "abcdef1234567890"))
    }

    private fun cmap(cmapped: Boolean): String {
        val pairs = if (cmapped) {
            "<0001> <51C6>\n<0002> <8003>\n<0003> <8BC1>"
        } else {
            "<0001> <4E2D>\n<0002> <6587>"
        }
        val count = pairs.lines().size
        return """
            /CIDInit /ProcSet findresource begin
            12 dict begin
            begincmap
            /CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def
            /CMapName /Adobe-Identity-UCS def
            /CMapType 2 def
            1 begincodespacerange
            <0000> <FFFF>
            endcodespacerange
            $count beginbfchar
            $pairs
            endbfchar
            endcmap
            CMapName currentdict /CMap defineresource pop
            end
            end
        """.trimIndent() + "\n"
    }

    private fun buildPdf(cmapText: String, compressed: Boolean): ByteArray {
        val cmapBytes = cmapText.toByteArray(Charsets.ISO_8859_1)
        val (streamBytes, dictExtra) = if (compressed) {
            inflateToBytes(cmapBytes) to " /Filter /FlateDecode"
        } else {
            cmapBytes to ""
        }
        val contentStream = "0.1 0.1 0.1 rg\n".toByteArray(Charsets.ISO_8859_1)
        return buildString {
            append("%PDF-1.4\n")
            append("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
            append("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n")
            append(
                "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] " +
                    "/Resources << /Font << /F1 5 0 R >> >> /Contents 4 0 R >>\nendobj\n"
            )
            append("4 0 obj\n<< /Length ${contentStream.size} >>\nstream\n")
            append(String(contentStream, Charsets.ISO_8859_1))
            append("endstream\nendobj\n")
            append(
                "5 0 obj\n<< /Type /Font /Subtype /Type0 /BaseFont /Test " +
                    "/Encoding /Identity-H /ToUnicode 6 0 R >>\nendobj\n"
            )
            append("6 0 obj\n<< /Length ${streamBytes.size}$dictExtra >>\nstream\n")
        }.toByteArray(Charsets.ISO_8859_1) + streamBytes + buildString {
            append("\nendstream\nendobj\n")
            append("trailer\n<< /Size 7 /Root 1 0 R >>\nstartxref\n0\n%%EOF\n")
        }.toByteArray(Charsets.ISO_8859_1)
    }

    private fun inflateToBytes(raw: ByteArray): ByteArray {
        val deflater = Deflater()
        deflater.setInput(raw)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (!deflater.finished()) {
            val n = deflater.deflate(buffer)
            out.write(buffer, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }
}