package com.whiteboard2.app

import com.whiteboard2.model.WbDocument
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import com.whiteboard2.app.ink.InkDocument
import com.whiteboard2.app.ink.InkImage
import com.whiteboard2.app.ink.InkPage
import com.whiteboard2.app.ink.InkPoint
import com.whiteboard2.app.ink.InkStroke
import com.whiteboard2.app.ink.InkTool
import com.whiteboard2.app.ink.PaperTemplate
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

// Same enum constants on both sides; valueOf fails fast if either side drifts.
fun InkTool.toWb(): WbTool = WbTool.valueOf(name)
fun WbTool.toInk(): InkTool = InkTool.valueOf(name)
fun PaperTemplate.toWb(): WbPaperTemplate = WbPaperTemplate.valueOf(name)
fun WbPaperTemplate.toInk(): PaperTemplate = PaperTemplate.valueOf(name)

fun InkPoint.toWb() = WbPoint(x, y, pressure, elapsedTimeMillis, tiltRadians, orientationRadians)
fun WbPoint.toInk() = InkPoint(x, y, pressure, elapsedTimeMillis, tiltRadians, orientationRadians)

fun InkStroke.toWb() = WbStroke(id, color, size, tool.toWb(), points.map { it.toWb() }, encodedInputs)
fun WbStroke.toInk() = InkStroke(id, color, size, tool.toInk(), points.map { it.toInk() }, encodedInputs)

@OptIn(ExperimentalEncodingApi::class)
fun InkImage.toWb() = WbImage(id, x, y, width, height, Base64.encode(pngBytes))

@OptIn(ExperimentalEncodingApi::class)
fun WbImage.toInk() = InkImage(id, x, y, width, height, Base64.decode(pngBase64))

fun InkPage.toWb() = WbPage(id, background.toWb(), strokes.map { it.toWb() }, images.map { it.toWb() }, problemId, scratch)
fun WbPage.toInk() = InkPage(strokes.map { it.toInk() }, id, background.toInk(), images.map { it.toInk() }, problemId, scratch)

fun InkDocument.toWb() = WbDocument(version, activePage, pages.map { it.toWb() }, canvasWidth, canvasHeight)
fun WbDocument.toInk() = InkDocument(version, activePage, pages.map { it.toInk() }, canvasWidth, canvasHeight)
