package com.whiteboard2.desktop.cli

import com.whiteboard2.course.CourseChapter
import com.whiteboard2.course.CourseFigure
import com.whiteboard2.course.CourseJson
import com.whiteboard2.course.CourseKp
import com.whiteboard2.course.CourseProblem
import com.whiteboard2.course.CourseStep
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.io.PrintStream

/** `wb2 course pull` and `push`: a course draft as a folder of Markdown files. [call] runs an MCP tool and returns its JSON. */
internal class CourseFolderSync(
    private val call: (tool: String, args: JsonObject) -> JsonObject,
    private val out: PrintStream,
) {
    fun pull(courseId: String, chapterOpt: String?, dir: File) {
        val onServer = chapterIds(courseId)
        val ids = if (chapterOpt == null) onServer else listOf(chapterOpt)
        if (ids.isEmpty()) fail("Course '$courseId' has no chapters yet")
        // Everything is read and checked before the first file is written.
        val chapters = ids.map { id ->
            CourseFolder.checkId(id, "chapter")
            val target = File(dir, id)
            if (target.exists()) fail("${target.path} already exists. Move it away, or use another --out folder.")
            target to CourseFolder.write(chapter(courseId, id))
        }
        for ((target, files) in chapters) {
            for ((path, content) in files) {
                File(target, path).apply { parentFile.mkdirs() }.writeText(content)
            }
            out.println("pulled ${target.name}: ${files.size} files in ${target.absolutePath}")
        }
    }

    fun push(dir: File, delete: Boolean) {
        val folders = when {
            File(dir, CourseFolder.CHAPTER_FILE).isFile -> listOf(dir.absoluteFile.normalize())
            else -> dir.listFiles().orEmpty().filter { File(it, CourseFolder.CHAPTER_FILE).isFile }.sortedBy { it.name }
        }
        if (folders.isEmpty()) fail("No chapter folder with a ${CourseFolder.CHAPTER_FILE} in ${dir.path}")
        val plans = folders
            .map { CourseFolder.read(it.name, readFiles(it)) }
            .sortedWith(compareBy({ it.order }, { it.id }))
            .map { local -> local to if (local.id in chapterIds(local.courseId)) chapter(local.courseId, local.id) else null }

        val deletions = plans.flatMap { (local, server) -> if (server == null) emptyList() else removed(local, server) }
        if (deletions.isNotEmpty() && !delete) {
            fail(
                "The server has things that the folder doesn't:\n" + deletions.joinToString("\n") { "  $it" } +
                    "\nNothing was sent. Pull again to get them, or push with --delete to delete them.",
            )
        }
        for ((local, server) in plans) pushChapter(local, server)
    }

    private fun removed(local: CourseChapter, server: CourseChapter): List<String> {
        val kpIds = local.kps.map { it.id }.toSet()
        val problemIds = local.problems.map { it.id }.toSet()
        val figureIds = local.figures.map { it.id }.toSet()
        // A page that moved to another kp isn't lost.
        val stepIds = local.kps.flatMap { it.steps }.map { it.id }.toSet()
        return server.kps.filter { it.id !in kpIds }.map { "${local.id}: kp ${it.id}" } +
            server.kps.flatMap { kp -> kp.steps.filter { it.id !in stepIds }.map { "${local.id}: step ${it.id} of kp ${kp.id}" } } +
            server.problems.filter { it.id !in problemIds }.map { "${local.id}: problem ${it.id}" } +
            server.figures.filter { it.id !in figureIds }.map { "${local.id}: figure ${it.id}" }
    }

    private fun pushChapter(local: CourseChapter, server: CourseChapter?) {
        val done = ArrayList<String>()
        fun ids(build: JsonObjectBuilder.() -> Unit) = buildJsonObject {
            put("course", local.courseId)
            put("chapter", local.id)
            build()
        }

        if (server == null || server.withoutItems() != local.withoutItems()) {
            val fields = CourseJson.encodeToJsonElement(CourseChapter.serializer(), local).jsonObject
            call(
                "course_put_chapter",
                JsonObject((fields - setOf("kps", "problems", "figures", "course_id")) + ("course" to JsonPrimitive(local.courseId))),
            )
            done += if (server == null) "created the chapter" else "updated the chapter"
        }

        val oldFigures = server?.figures.orEmpty().associateBy { it.id }
        for (figure in local.figures.filter { oldFigures[it.id] != it }) {
            val fields = CourseJson.encodeToJsonElement(CourseFigure.serializer(), figure).jsonObject
            call("course_put_figure", ids { fields.forEach { (key, value) -> put(key, value) } })
            done += (if (figure.id in oldFigures) "updated" else "created") + " figure ${figure.id}"
        }

        // The order on the server while the kps go out one by one.
        val order = server?.kps?.map { it.id }.orEmpty().toMutableList()
        local.kps.forEachIndexed { i, kp ->
            val old = server?.kps?.firstOrNull { it.id == kp.id }
            val afterPrevious = if (i == 0) 0 else order.indexOf(local.kps[i - 1].id) + 1
            val moves = old == null || order.indexOf(kp.id) < afterPrevious
            if (old == kp && !moves) return@forEachIndexed
            val fields = CourseJson.encodeToJsonElement(CourseKp.serializer(), kp).jsonObject
            var position: Int? = null
            if (moves) {
                order.remove(kp.id)
                position = if (i == 0) 0 else order.indexOf(local.kps[i - 1].id) + 1
                order.add(position, kp.id)
            }
            call(
                "course_put_kp",
                ids {
                    fields.forEach { (key, value) -> if (key != "steps") put(key, value) }
                    put("steps", CourseJson.encodeToJsonElement(ListSerializer(CourseStep.serializer()), kp.steps))
                    if (position != null) put("order", position)
                },
            )
            done += when {
                old == null -> "created kp ${kp.id}"
                old == kp -> "moved kp ${kp.id}"
                else -> "updated kp ${kp.id}"
            }
        }

        val oldProblems = server?.problems.orEmpty().associateBy { it.id }
        val changed = local.problems.filter { oldProblems[it.id] != it }
        for (batch in changed.chunked(PROBLEMS_PER_CALL)) {
            call(
                "course_put_problems",
                ids {
                    putJsonArray("problems") {
                        batch.forEach { add(CourseJson.encodeToJsonElement(CourseProblem.serializer(), it)) }
                    }
                },
            )
        }
        changed.forEach { done += (if (it.id in oldProblems) "updated" else "created") + " problem ${it.id}" }

        // Last, so that a problem that moved to another kp isn't deleted with its old one.
        if (server != null) {
            for (gone in server.problems.map { it.id } - local.problems.map { it.id }.toSet()) {
                call("course_delete_item", ids { put("problem", gone) })
                done += "deleted problem $gone"
            }
            for (gone in server.kps.map { it.id } - local.kps.map { it.id }.toSet()) {
                call("course_delete_item", ids { put("kp", gone) })
                done += "deleted kp $gone"
            }
            for (gone in server.figures.map { it.id } - local.figures.map { it.id }.toSet()) {
                call("course_delete_item", ids { put("figure", gone) })
                done += "deleted figure $gone"
            }
            val keptSteps = local.kps.flatMap { it.steps }.map { it.id }.toSet()
            for (kp in server.kps) kp.steps.filter { it.id !in keptSteps }.forEach { done += "deleted step ${it.id} of kp ${kp.id}" }
        }

        if (done.isEmpty()) {
            out.println("${local.id}: no changes")
        } else {
            done.forEach { out.println("${local.id}: $it") }
            out.println("next: wb2 course validate ${local.courseId} ${local.id}")
        }
    }

    private fun CourseChapter.withoutItems() = copy(kps = emptyList(), problems = emptyList(), figures = emptyList())

    private fun chapterIds(courseId: String): List<String> =
        call("course_get", buildJsonObject { put("course", courseId) })["chapters"]!!.jsonArray
            .map { it.jsonObject["id"]!!.jsonPrimitive.content }

    private fun chapter(courseId: String, id: String): CourseChapter {
        val reply = call("course_get", buildJsonObject { put("course", courseId); put("chapter", id) })
        return CourseJson.decodeFromJsonElement(CourseChapter.serializer(), reply["chapter"]!!)
    }

    /** The JSON, Markdown and figure files of a chapter folder. Hidden files and editor leftovers are skipped. */
    private fun readFiles(folder: File): Map<String, String> = folder.walkTopDown()
        .onEnter { it == folder || !it.name.startsWith(".") }
        .filter { it.isFile && !it.name.startsWith(".") && it.extension in setOf("md", "json", "svg", "html") }
        .associate { it.relativeTo(folder).invariantSeparatorsPath to it.readText() }

    private companion object {
        const val PROBLEMS_PER_CALL = 50
    }
}
