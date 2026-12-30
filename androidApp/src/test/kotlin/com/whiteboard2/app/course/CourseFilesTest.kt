package com.whiteboard2.app.course

import com.whiteboard2.course.CourseChapter
import com.whiteboard2.course.CourseCheck
import com.whiteboard2.course.CourseLevel
import com.whiteboard2.course.KIND_COURSE_CHAPTER
import com.whiteboard2.course.KIND_COURSE_CHECK
import com.whiteboard2.course.ProblemResult
import com.whiteboard2.model.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CourseFilesTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun damagedBlobsAreReportedAsUnreadable() {
        val files = CourseFiles(folder.root)
        for ((sha, text) in listOf("a" to "", "b" to "%PDF-1.7", "c" to "{\"course_id\":\"x\"}", "d" to "[1", "e" to "null")) {
            files.file(sha).writeText(text)
            assertFalse(text, files.isReadable(sha, KIND_COURSE_CHAPTER))
            assertFalse(text, files.isReadable(sha, KIND_COURSE_CHECK))
        }
        assertNull(files.chapter("missing"))
    }

    @Test
    fun arrivalIsAnnouncedOnce() {
        val files = CourseFiles(folder.root)
        files.file("v1").writeText(CourseChapter("sde", "ito", "Itô calculus", level = CourseLevel.PHD).toJson())
        files.file("v2").writeText(CourseChapter("sde", "ito", "Itô calculus II", level = CourseLevel.PHD).toJson())
        files.file("c").writeText(
            CourseCheck("s", "course/sde/ito", "kp", listOf(ProblemResult("p", true), ProblemResult("q", false)), checkedAt = 1).toJson(),
        )
        fun message(before: List<Source>, sha: String, kind: String = KIND_COURSE_CHAPTER, id: String = "course/sde/ito") =
            courseArrivalMessage(files, before, kind, sha, id)

        val v1 = Source("v1", "ito", KIND_COURSE_CHAPTER, externalSourceId = "course/sde/ito")
        assertEquals("New chapter: Itô calculus", message(emptyList(), "v1"))
        assertNull(message(listOf(v1), "v1"))
        assertEquals("Chapter updated: Itô calculus II", message(listOf(v1), "v2"))
        assertEquals("Claude checked your work: 1 of 2 solved", message(listOf(v1), "c", KIND_COURSE_CHECK, "check/s/kp"))

        // This is how the hub removes a chapter.
        files.file("gone").writeText(CourseCheck("", "course/sde/ito", "", emptyList(), checkedAt = 1).toJson())
        assertEquals("Chapter removed: Itô calculus", message(listOf(v1), "gone", KIND_COURSE_CHECK))
        assertNull("it was never here", message(emptyList(), "gone", KIND_COURSE_CHECK))
    }
}
