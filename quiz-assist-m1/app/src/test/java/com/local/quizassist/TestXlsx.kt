package com.local.quizassist

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 在内存中构造一个最小合法 xlsx，用于 MiniXlsxReader / Importer 单测 */
object TestXlsx {

    fun bank(): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            fun entry(name: String, content: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            entry("[Content_Types].xml", "<Types/>") // reader 不校验此文件

            entry("xl/workbook.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                          xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <sheets>
                    <sheet name="单选题" sheetId="1" r:id="rId1"/>
                    <sheet name="判断题" sheetId="2" r:id="rId2"/>
                  </sheets>
                </workbook>
            """.trimIndent())

            entry("xl/_rels/workbook.xml.rels", """
                <?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Target="worksheets/sheet1.xml"/>
                  <Relationship Id="rId2" Target="worksheets/sheet2.xml"/>
                </Relationships>
            """.trimIndent())

            entry("xl/sharedStrings.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="8" uniqueCount="8">
                  <si><t>题干</t></si>
                  <si><t>选项</t></si>
                  <si><t>答案</t></si>
                  <si><t>A、小于1秒#B、1-2秒#C、超过2秒</t></si>
                  <si><t>B</t></si>
                  <si><t>在心肺复苏急救中推荐的每次吹气时间为[  ]。</t></si>
                  <si><t>对#错</t></si>
                  <si><t>对</t></si>
                </sst>
            """.trimIndent())

            // 单选题：表头 + 数据行 + 一行重复题（验证去重）
            entry("xl/worksheets/sheet1.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <sheetData>
                    <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c><c r="C1" t="s"><v>2</v></c></row>
                    <row r="2"><c r="A2" t="s"><v>5</v></c><c r="B2" t="s"><v>3</v></c><c r="C2" t="s"><v>4</v></c></row>
                    <row r="3"><c r="A3" t="s"><v>5</v></c><c r="B3" t="s"><v>3</v></c><c r="C3" t="s"><v>4</v></c></row>
                  </sheetData>
                </worksheet>
            """.trimIndent())

            // 判断题：含内联字符串单元格（inlineStr 路径覆盖）
            entry("xl/worksheets/sheet2.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <sheetData>
                    <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c><c r="C1" t="s"><v>2</v></c></row>
                    <row r="2"><c r="A2" t="inlineStr"><is><t>骨折伤员固定伤处力求稳妥牢固。</t></is></c><c r="B2" t="s"><v>6</v></c><c r="C2" t="s"><v>7</v></c></row>
                  </sheetData>
                </worksheet>
            """.trimIndent())
        }
        return bos.toByteArray()
    }
}
