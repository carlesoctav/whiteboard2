package com.whiteboard2.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The rows of the `item_types` table. */
@Serializable
enum class ItemType(val dbValue: String, val label: String) {
    @SerialName("problem")
    PROBLEM("problem", "Problem"),

    @SerialName("explanation")
    EXPLANATION("explanation", "Explanation");

    companion object {
        fun fromDb(raw: String): ItemType? = entries.firstOrNull { it.dbValue == raw }
    }
}

/**
 * Something the AI made: a problem or an explanation. It is in one notebook, and can be in several of its notes or in
 * none, see [com.whiteboard2.db.WbReader.itemsOf].
 * The AI writes its texts in Typst, and the server turns each into HTML once, see [com.whiteboard2.typst.TypstPage].
 */
@Serializable
data class Item(
    val id: String,
    val type: ItemType,
    /** Plain text for lists. */
    val title: String,
    /** Typst: the statement of a problem, or the explanation itself. */
    val body: String,
    /** [body] as a page. Blank until the server has made it. */
    @SerialName("body_html")
    val bodyHtml: String = "",
    /** Where it comes from, in words, such as "Abbott, Exercise 1.3.4". */
    val reference: String = "",
    /** The textbook that opens after this item. Blank for the notebook's active one. */
    @SerialName("source_sha256")
    val sourceSha256: String = "",
    /** The page of that textbook, from 1. 0 when unknown. */
    @SerialName("source_page")
    val sourcePage: Int = 0,
    @SerialName("created_at")
    val createdAt: Long = 0L,
    @SerialName("updated_at")
    val updatedAt: Long = 0L,
    /** Only for a problem. Typst. The app shows it once [solutionUnlockedAt] is set. */
    val solution: String = "",
    @SerialName("solution_html")
    val solutionHtml: String = "",
    @SerialName("solution_unlocked_at")
    val solutionUnlockedAt: Long = 0L,
    /** Only for a problem, newest first. */
    val marks: List<Mark> = emptyList(),
    /** Stays as it is after the item was made. Blank in what an older version sent. */
    @SerialName("notebook_id")
    val notebookId: String = "",
)

@Serializable
enum class Verdict(val dbValue: String, val label: String) {
    @SerialName("correct")
    CORRECT("correct", "Correct"),

    @SerialName("partial")
    PARTIAL("partial", "Partly correct"),

    @SerialName("wrong")
    WRONG("wrong", "Not correct yet");

    companion object {
        fun fromDb(raw: String): Verdict? = entries.firstOrNull { it.dbValue == raw }
    }
}

/** The AI's judgement of the handwriting on the pages of a problem. */
@Serializable
data class Mark(
    val id: String,
    @SerialName("problem_id")
    val problemId: String,
    val verdict: Verdict,
    /** Typst. */
    val feedback: String = "",
    @SerialName("feedback_html")
    val feedbackHtml: String = "",
    @SerialName("created_at")
    val createdAt: Long,
)

/** An [Item] without its texts, for lists. */
@Serializable
data class ItemMeta(
    val id: String,
    val type: ItemType,
    val title: String,
    val reference: String = "",
    @SerialName("source_sha256")
    val sourceSha256: String = "",
    @SerialName("source_page")
    val sourcePage: Int = 0,
    /** Only for a problem, as are the rest. Pages with ink or a picture. */
    @SerialName("written_pages")
    val writtenPages: Int = 0,
    @SerialName("worked_at")
    val workedAt: Long = 0L,
    /** Of the newest mark. */
    val verdict: Verdict? = null,
    @SerialName("marked_at")
    val markedAt: Long = 0L,
    @SerialName("solution_unlocked")
    val solutionUnlocked: Boolean = false,
    @SerialName("updated_at")
    val updatedAt: Long = 0L,
) {
    val status: ProblemStatus
        get() = when {
            verdict == Verdict.CORRECT -> ProblemStatus.SOLVED
            verdict != null -> ProblemStatus.TRY_AGAIN
            writtenPages > 0 -> ProblemStatus.STARTED
            else -> ProblemStatus.NEW
        }
}

enum class ProblemStatus(val label: String) {
    NEW("Not started"),
    STARTED("Started"),
    TRY_AGAIN("Try again"),
    SOLVED("Solved"),
}
