package com.whiteboard2.calc

import com.whiteboard2.model.WbStroke

data class MathOcrResult(
    val latex: String,
    val elapsedMs: Long,
)

interface MathOcrBackend {
    suspend fun recognize(strokes: List<WbStroke>): MathOcrResult
}

data class WoxiEvalResult(
    val output: String,
    val error: String?,
    val elapsedMs: Long,
)

interface WoxiBackend {
    suspend fun evaluate(program: String, timeoutMs: Long = 5_000L): WoxiEvalResult
}
