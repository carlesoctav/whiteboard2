package com.whiteboard2.calc

data class MathOcrResult(
    val latex: String,
    val elapsedMs: Long,
)

interface MathOcrBackend {
    suspend fun recognize(pngBytes: ByteArray): MathOcrResult
}

data class WoxiEvalResult(
    val output: String,
    val error: String?,
    val elapsedMs: Long,
)

interface WoxiBackend {
    suspend fun evaluate(program: String, timeoutMs: Long = 5_000L): WoxiEvalResult
}
