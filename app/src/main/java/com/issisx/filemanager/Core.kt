package com.issisx.filemanager

import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import java.io.StringReader
import org.xml.sax.helpers.DefaultHandler
import kotlin.math.sqrt

object Content {
    const val MAX_BYTES = 2 * 1024 * 1024
    const val MAX_CHARS = 100_000
    data class Extracted(val text: String, val state: String)
    fun bounded(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() <= limit) {
            val n = input.read(buffer, 0, minOf(buffer.size, limit + 1 - out.size()))
            if (n < 0) break
            if (n == 0) continue
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
    fun text(input: InputStream): Extracted {
        val bytes = bounded(input, MAX_BYTES)
        val truncated = bytes.size > MAX_BYTES
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        val value = decoder.decode(ByteBuffer.wrap(bytes, 0, minOf(bytes.size, MAX_BYTES))).toString()
        require(!value.contains('\u0000')) { "Binary content" }
        return finish(value.removePrefix("\uFEFF"), truncated)
    }
    fun finish(value: String, partial: Boolean = false): Extracted = Extracted(
        value.take(MAX_CHARS), when {
            partial || value.length > MAX_CHARS -> "partial"
            value.isBlank() -> "empty"
            else -> "indexed"
        }
    )
    fun docx(input: InputStream): Extracted {
        ZipInputStream(input).use { zip ->
            var total = 0
            repeat(512) {
                val entry = zip.nextEntry ?: error("Missing document body")
                val bytes = bounded(zip, MAX_BYTES - total)
                total += bytes.size
                require(total <= MAX_BYTES) { "Archive extraction limit" }
                if (entry.name == "word/document.xml") {
                    val xml = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
                    require(!xml.contains("<!DOCTYPE") && !xml.contains('\u0000')) { "Unsafe XML" }
                    val factory = SAXParserFactory.newInstance().apply {
                        isNamespaceAware = true
                        setFeature("http://xml.org/sax/features/external-general-entities", false)
                        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                    }
                    val out = StringBuilder()
                    var inText = false
                    factory.newSAXParser().parse(InputSource(StringReader(xml)), object : DefaultHandler() {
                        override fun startElement(uri: String, local: String, q: String, a: Attributes) {
                            if (uri == "http://schemas.openxmlformats.org/wordprocessingml/2006/main" || uri == "http://schemas.openxmlformats.org/officeDocument/2006/math") {
                                if (local == "t") inText = true
                                if (local == "tab") out.append(' ')
                                if (local == "br") out.append('\n')
                            }
                        }
                        override fun characters(ch: CharArray, start: Int, length: Int) {
                            if (inText) out.append(ch, start, length)
                        }
                        override fun endElement(uri: String, local: String, q: String) {
                            if (uri == "http://schemas.openxmlformats.org/wordprocessingml/2006/main" || uri == "http://schemas.openxmlformats.org/officeDocument/2006/math") {
                                if (local == "t") inText = false
                                if (local == "p") out.append('\n')
                            }
                        }
                    })
                    return finish(out.toString())
                }
            }
            error("Archive entry limit")
        }
    }
    data class Part(val offset: Int, val text: String)
    fun chunks(text: String): List<Part> {
        val result = mutableListOf<Part>()
        var start = 0
        while (start < text.length) {
            var end = minOf(start + 600, text.length)
            if (end < text.length) {
                val boundary = text.lastIndexOf(' ', end - 1)
                if (boundary >= start + 300) end = boundary + 1
                if (Character.isHighSurrogate(text[end - 1])) end--
            }
            val segment = text.substring(start, end)
            if (segment.isNotBlank()) result.add(Part(start, segment))
            if (end == text.length) break
            start = end - 100
            if (Character.isLowSurrogate(text[start])) start--
        }
        return result
    }
}

object Retrieval {
    private val words = Regex("[\\p{L}\\p{N}_]+")
    fun tokens(text: String): Set<String> = words.findAll(text.lowercase(Locale.ROOT)).map { it.value }.toSet()
    fun keyword(query: Set<String>, text: String): Double = if (query.isEmpty()) 0.0 else
        query.intersect(tokens(text)).size.toDouble() / query.size
    fun cosine(a: FloatArray, b: FloatArray): Double {
        require(a.size == b.size && a.isNotEmpty()) { "Embedding dimensions differ" }
        var dot = 0.0; var aa = 0.0; var bb = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble(); val y = b[i].toDouble()
            require(x.isFinite() && y.isFinite()) { "Invalid embedding" }
            dot += x*y; aa += x*x; bb += y*y
        }
        return if (aa == 0.0 || bb == 0.0) 0.0 else (dot / sqrt(aa*bb)).coerceIn(-1.0, 1.0)
    }
    fun pack(v: FloatArray): ByteArray = ByteBuffer.allocate(v.size*4).order(ByteOrder.LITTLE_ENDIAN).apply { v.forEach { putFloat(it) } }.array()
    fun unpack(bytes: ByteArray): FloatArray {
        require(bytes.size % 4 == 0)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / 4) { buffer.float }
    }
    data class Hit(val id: String, val name: String, val path: String, val part: String, val text: String, val lexical: Double, val semantic: Double?)
    fun rank(hits: Collection<Hit>, limit: Int = 20): List<Hit> {
        val scores = mutableMapOf<String, Double>()
        fun add(sorted: List<Hit>) {
            sorted.distinctBy { it.id }.take(100).forEachIndexed { i, hit ->
                scores[hit.id] = (scores[hit.id] ?: 0.0) + 1.0/(20+i)
            }
        }
        add(hits.filter { it.lexical > 0 }.sortedByDescending { it.lexical })
        add(hits.filter { it.semantic != null && it.semantic > 0 }.sortedByDescending { it.semantic })
        val best = hits.groupBy { it.id }.mapValues { (_, parts) -> parts.maxByOrNull { it.lexical + (it.semantic ?: 0.0).coerceAtLeast(0.0) }!! }
        return scores.entries.sortedByDescending { it.value }.take(limit).map { best.getValue(it.key) }
    }
}
