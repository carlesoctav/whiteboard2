package com.whiteboard2.calc

import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WhiteboardJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class CalcModifier(val label: String) {
    @SerialName("auto")
    AUTO("Auto"),

    @SerialName("define")
    DEFINE("Define"),

    @SerialName("eval")
    EVAL("Eval"),

    @SerialName("numeric")
    NUMERIC("N"),

    @SerialName("solve")
    SOLVE("Solve"),

    @SerialName("nsolve")
    NSOLVE("N[Solve]"),

    @SerialName("simplify")
    SIMPLIFY("Simplify"),

    @SerialName("factor")
    FACTOR("Factor"),

    @SerialName("expand")
    EXPAND("Expand"),

    @SerialName("det")
    DET("Det"),

    @SerialName("eigenvalues")
    EIGENVALUES("Eigenvalues"),

    @SerialName("inverse")
    INVERSE("Inverse"),

    @SerialName("transpose")
    TRANSPOSE("Transpose"),

    @SerialName("derive")
    DERIVE("d/dx"),

    @SerialName("integrate")
    INTEGRATE("∫ dx"),
}

@Serializable
enum class CalcCellStatus {
    @SerialName("idle")
    IDLE,

    @SerialName("recognizing")
    RECOGNIZING,

    @SerialName("evaluating")
    EVALUATING,

    @SerialName("ok")
    OK,

    @SerialName("error")
    ERROR,
}

@Serializable
data class CalcCell(
    val id: String,
    val order: Int,
    val strokes: List<WbStroke> = emptyList(),
    val latex: String = "",
    val woxiInput: String = "",
    val woxiOverride: String? = null,
    val modifier: CalcModifier = CalcModifier.AUTO,
    val definedSymbols: List<String> = emptyList(),
    val referencedSymbols: List<String> = emptyList(),
    val output: String = "",
    val error: String? = null,
    val status: CalcCellStatus = CalcCellStatus.IDLE,
    val ocrMs: Long = 0L,
    val evalMs: Long = 0L,
    val updatedAt: Long = 0L,
    /** Text the user typed, without the modifier. Null when the formula comes from [latex]. */
    val correctedWoxi: String? = null,
    /** The strokes changed after [latex] was recognized. */
    val needsOcr: Boolean = false,
) {
    val effectiveWoxiInput: String
        get() = woxiOverride ?: woxiInput
}

@Serializable
data class CalcPage(
    val id: String = "calc-page-1",
    val title: String = "Scratch Calc",
    val cells: List<CalcCell> = emptyList(),
)

@Serializable
data class CalcDocument(
    val version: Int = 1,
    val notebookId: String,
    val sectionId: String,
    val activePageIndex: Int = 0,
    val pages: List<CalcPage> = listOf(CalcPage()),
    val updatedAt: Long = 0L,
) {
    val activePage: CalcPage
        get() = pages[activePageIndex]

    fun toJson(): String = WhiteboardJson.encodeToString(serializer(), this)

    companion object {
        fun fromJson(raw: String): CalcDocument = WhiteboardJson.decodeFromString(serializer(), raw)
    }
}
