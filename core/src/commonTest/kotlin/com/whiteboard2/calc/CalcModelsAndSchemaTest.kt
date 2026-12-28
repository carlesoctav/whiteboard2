package com.whiteboard2.calc

import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CalcModelsAndSchemaTest {

    @Test
    fun calcDocumentMultiPageRoundTripSerialization() {
        val stroke = WbStroke(
            id = "s-1",
            color = "#eceef2",
            size = 4f,
            tool = WbTool.PEN,
            points = listOf(WbPoint(10f, 20f, 0.7f, 0L), WbPoint(30f, 40f, 0.8f, 16L)),
        )
        val cell1 = CalcCell(
            id = "cell-1",
            order = 0,
            strokes = listOf(stroke),
            latex = "a = 5",
            woxiInput = "a = 5",
            modifier = CalcModifier.DEFINE,
            definedSymbols = listOf("a"),
            output = "5",
            status = CalcCellStatus.OK,
            ocrMs = 310L,
            evalMs = 12L,
            updatedAt = 1000L,
        )
        val cell2 = CalcCell(
            id = "cell-2",
            order = 1,
            latex = "a^2 + 1",
            woxiInput = "a^2 + 1",
            woxiOverride = "N[a^2 + 1]",
            modifier = CalcModifier.NUMERIC,
            referencedSymbols = listOf("a"),
            output = "26.",
            status = CalcCellStatus.OK,
            evalMs = 9L,
            updatedAt = 1005L,
        )
        val doc = CalcDocument(
            notebookId = "nb-1",
            sectionId = "sec-1",
            activePageIndex = 1,
            pages = listOf(
                CalcPage(id = "calc-page-1", title = "Scratch Calc", cells = listOf(cell1, cell2)),
                CalcPage(id = "calc-page-2", title = "Linear Algebra"),
            ),
            updatedAt = 1005L,
        )

        assertEquals("a = 5", cell1.effectiveWoxiInput)
        assertEquals("N[a^2 + 1]", cell2.effectiveWoxiInput)
        assertEquals("calc-page-2", doc.activePage.id)

        val json = doc.toJson()
        val decoded = CalcDocument.fromJson(json)
        assertEquals(doc, decoded)
    }

    @Test
    fun documentsSavedBeforeCorrectedWoxiExistedStillLoad() {
        val raw = """{"version":1,"notebookId":"nb","sectionId":"sec","activePageIndex":0,"pages":[{"id":"p","title":"t",
            "cells":[{"id":"c","order":0,"strokes":[],"latex":"x+1","woxiInput":"Factor[x^2-9]","woxiOverride":null,
            "modifier":"factor","definedSymbols":[],"referencedSymbols":["x"],"output":"","error":null,
            "status":"evaluating","ocrMs":1,"evalMs":2,"updatedAt":3}]}],"updatedAt":3}"""
        val cell = CalcDocument.fromJson(raw).activePage.cells.single()
        assertEquals("Factor[x^2-9]", cell.effectiveWoxiInput)
        assertEquals(null, cell.correctedWoxi)
        assertEquals(false, cell.needsOcr)
    }

    @Test
    fun schemaIncludesCalcDocumentsTableAndKeepsExistingTables() {
        val allDdl = WhiteboardSchema.ALL_DDL.joinToString("\n")
        assertTrue(allDdl.contains("CREATE TABLE IF NOT EXISTS calc_documents"))
        assertTrue(WhiteboardSchema.CREATE_CALC_DOCUMENTS.contains("notebook_id TEXT NOT NULL"))
        assertTrue(WhiteboardSchema.CREATE_CALC_DOCUMENTS.contains("section_id TEXT NOT NULL"))
        assertTrue(WhiteboardSchema.CREATE_CALC_DOCUMENTS.contains("doc_json TEXT NOT NULL"))
        assertTrue(WhiteboardSchema.CREATE_CALC_DOCUMENTS.contains("updated_at INTEGER NOT NULL"))
        assertTrue(WhiteboardSchema.CREATE_CALC_DOCUMENTS.contains("PRIMARY KEY (notebook_id, section_id)"))
        assertTrue(allDdl.contains("CREATE TABLE IF NOT EXISTS calc_documents_unreadable"))
        assertTrue(allDdl.contains("CREATE TABLE IF NOT EXISTS notebooks"))
        assertTrue(allDdl.contains("CREATE TABLE IF NOT EXISTS strokes"))
        assertTrue(allDdl.contains("CREATE TABLE IF NOT EXISTS app_meta"))
    }

    @Test
    fun damagedDocumentsFailWithTheExceptionTheStoreHandles() {
        val json = CalcDocument(notebookId = "nb", sectionId = "sec").toJson()
        for (damaged in listOf("", "{", json.dropLast(5), json.replace("\"nb\"", "null"))) {
            assertFailsWith<IllegalArgumentException> { CalcDocument.fromJson(damaged) }
        }
    }
}
