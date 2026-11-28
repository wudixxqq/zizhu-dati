package com.local.quizassist.data.xlsx

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.util.zip.ZipFile

/**
 * 轻量 xlsx 读取器：Zip + XmlPullParser 直接解析 OOXML，
 * 不引入 Apache POI（POI 在 Android 上体积大且需大量 desugaring）。
 *
 * 支持共享字符串、内联字符串、数字单元格；按列字母定位，
 * 空单元格补空串，因此每行是按列下标对齐的 List。
 */
class MiniXlsxReader {

    data class Sheet(val name: String, val rows: List<List<String>>)

    fun read(file: File): List<Sheet> = ZipFile(file).use { zf ->
        val shared = readSharedStrings(zf)
        val rels = readRelationships(zf)
        readSheetList(zf).mapNotNull { (name, rid) ->
            val target = rels[rid] ?: return@mapNotNull null
            val path = when {
                target.startsWith("/") -> target.removePrefix("/")
                target.startsWith("xl/") -> target
                else -> "xl/$target"
            }
            val entry = zf.getEntry(path) ?: return@mapNotNull null
            Sheet(name, readRows(zf.getInputStream(entry), shared))
        }
    }

    // ---------- sharedStrings.xml ----------

    private fun readSharedStrings(zf: ZipFile): List<String> {
        val entry = zf.getEntry("xl/sharedStrings.xml") ?: return emptyList()
        val out = mutableListOf<String>()
        zf.getInputStream(entry).use { input ->
            val p = newParser(input)
            var inSi = false
            var capture = false
            val sb = StringBuilder()
            while (p.eventType != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (p.name) {
                        "si" -> { inSi = true; sb.clear() }
                        "t" -> if (inSi) capture = true
                    }
                    XmlPullParser.TEXT -> if (capture) sb.append(p.text)
                    XmlPullParser.END_TAG -> when (p.name) {
                        "t" -> capture = false
                        "si" -> { out += sb.toString(); inSi = false }
                    }
                }
                p.next()
            }
        }
        return out
    }

    // ---------- workbook.xml / rels ----------

    private fun readSheetList(zf: ZipFile): List<Pair<String, String>> {
        val entry = zf.getEntry("xl/workbook.xml") ?: return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        zf.getInputStream(entry).use { input ->
            val p = newParser(input)
            while (p.eventType != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.name == "sheet") {
                    val name = p.getAttributeValue(null, "name") ?: ""
                    val rid = p.getAttributeValue(null, "r:id")
                        ?: p.getAttributeValue(REL_NS, "id") ?: ""
                    out += name to rid
                }
                p.next()
            }
        }
        return out
    }

    private fun readRelationships(zf: ZipFile): Map<String, String> {
        val entry = zf.getEntry("xl/_rels/workbook.xml.rels") ?: return emptyMap()
        val out = mutableMapOf<String, String>()
        zf.getInputStream(entry).use { input ->
            val p = newParser(input)
            while (p.eventType != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.name == "Relationship") {
                    val id = p.getAttributeValue(null, "Id") ?: ""
                    val target = p.getAttributeValue(null, "Target") ?: ""
                    if (id.isNotEmpty()) out[id] = target
                }
                p.next()
            }
        }
        return out
    }

    // ---------- sheetN.xml ----------

    private fun readRows(input: InputStream, shared: List<String>): List<List<String>> = input.use { stream ->
        val p = newParser(stream)
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        var curCol = -1
        var cellType = ""
        var inCell = false
        var inInlineStr = false
        var capture = false
        val cellBuf = StringBuilder()

        fun flushCell() {
            if (curCol < 0) return
            while (row.size <= curCol) row += ""
            row[curCol] = when (cellType) {
                "s" -> shared.getOrNull(cellBuf.toString().trim().toIntOrNull() ?: -1) ?: ""
                else -> cellBuf.toString()
            }
        }

        while (p.eventType != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "row" -> row = mutableListOf()
                    "c" -> {
                        inCell = true
                        curCol = colIndex(p.getAttributeValue(null, "r") ?: "")
                        cellType = p.getAttributeValue(null, "t") ?: ""
                        cellBuf.clear()
                    }
                    "v" -> if (inCell) capture = true
                    "is" -> if (inCell) inInlineStr = true
                    "t" -> if (inCell && inInlineStr) capture = true
                }
                XmlPullParser.TEXT -> if (capture) cellBuf.append(p.text)
                XmlPullParser.END_TAG -> when (p.name) {
                    "v", "t" -> capture = false
                    "is" -> inInlineStr = false
                    "c" -> { flushCell(); inCell = false; curCol = -1 }
                    "row" -> if (row.any { it.isNotEmpty() }) rows += row.toList()
                }
            }
            p.next()
        }
        rows
    }

    /** "BC12" → 列下标（0 起） */
    private fun colIndex(ref: String): Int {
        var n = 0
        for (ch in ref) {
            val up = ch.uppercaseChar()
            if (up in 'A'..'Z') n = n * 26 + (up - 'A' + 1) else break
        }
        return n - 1
    }

    private fun newParser(input: InputStream): XmlPullParser {
        val factory = XmlPullParserFactory.newInstance()
        factory.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        val parser = factory.newPullParser()
        parser.setInput(InputStreamReader(input, Charsets.UTF_8))
        return parser
    }

    companion object {
        private const val REL_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    }
}
