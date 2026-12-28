package com.whiteboard2.app.calc

/** The files of a handwriting model, and where to download them. */
internal data class OcrModel(
    val directory: String,
    val baseUrl: String,
    val files: List<ModelFileSpec>,
)

internal data class ModelFileSpec(val name: String, val expectedBytes: Long, val sha256: String)
