package com.whiteboard2.server.mcp

import com.whiteboard2.course.CourseChapter
import com.whiteboard2.course.CourseCheck
import com.whiteboard2.course.KIND_COURSE_CHAPTER
import com.whiteboard2.course.KIND_COURSE_CHECK
import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.model.NoteTag
import com.whiteboard2.model.Source
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import com.whiteboard2.server.configureWb2Server
import com.whiteboard2.server.course.CourseStore
import com.whiteboard2.server.oauth.OAuth2Server
import com.whiteboard2.server.render.Wb2Renderer
import com.whiteboard2.server.render.sha256Hex
import com.whiteboard2.server.source.SourceInspector
import com.whiteboard2.server.sync.ServerConfig
import com.whiteboard2.server.sync.SyncService
import com.whiteboard2.server.sync.VaultMirrorProjector
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.synccore.VaultOpRecord
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val PAT = "course-pat"
private const val VAULT = ServerConfig.DEFAULT_VAULT_ID

class CourseToolsTest {
    private class ToolReply(val isError: Boolean, val content: List<JsonObject>) {
        val text: String get() = content.first()["text"]!!.jsonPrimitive.content
        val json: JsonObject get() = Json.parseToJsonElement(text).jsonObject
        val images: Int get() = content.count { it["type"]!!.jsonPrimitive.content == "image" }
        fun strings(key: String): List<String> = json[key]!!.jsonArray.map { it.jsonPrimitive.content }
        fun str(key: String): String? = json[key]?.jsonPrimitive?.contentOrNull
        fun bool(key: String): Boolean = json[key]!!.jsonPrimitive.booleanOrNull!!
        fun int(key: String): Int = json[key]!!.jsonPrimitive.int
    }

    private class Env(val app: ApplicationTestBuilder, val service: SyncService, val config: ServerConfig) {
        private val projector: VaultMirrorProjector get() = service.projector
        private var seq = 0L
        val manifest get() = projector.readManifest(VAULT)

        suspend fun rpc(method: String, params: JsonObject): JsonObject {
            val body = buildJsonObject { put("jsonrpc", "2.0"); put("id", 1); put("method", method); put("params", params) }
            val response = app.client.post("/mcp") {
                header(HttpHeaders.Authorization, "Bearer $PAT")
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
            return Json.parseToJsonElement(response.bodyAsText()).jsonObject["result"]!!.jsonObject
        }

        suspend fun call(tool: String, args: JsonObjectBuilder.() -> Unit = {}): ToolReply {
            val result = rpc("tools/call", buildJsonObject { put("name", tool); put("arguments", buildJsonObject(args)) })
            return ToolReply(
                result["isError"]?.jsonPrimitive?.booleanOrNull == true,
                result["content"]!!.jsonArray.map { it.jsonObject },
            )
        }

        suspend fun ok(tool: String, args: JsonObjectBuilder.() -> Unit = {}): ToolReply =
            call(tool, args).also { assertFalse(it.isError, "$tool: ${it.text}") }

        fun apply(vararg ops: WbOpPayload) = projector.applyVaultOps(
            VAULT,
            projector.getMirrorMeta(VAULT).writerEpoch,
            ops.map {
                seq++
                VaultOpRecord(
                    VAULT, seq, "op-$seq", "tablet", 1L, "op", InternetSyncJson.encodeToString(WbOpPayload.serializer(), it), seq,
                )
            },
        )

        fun blob(source: Source): String = projector.resolveBlobFile(config.defaultTenantId, source.sha256)!!.readText()
    }

    private fun courseTest(dir: File, block: suspend Env.() -> Unit) = testApplication {
        System.setProperty("java.awt.headless", "true")
        val config = ServerConfig(
            bindHost = "127.0.0.1", bindPort = 8080, dataDir = dir, publicOrigin = "https://wb.example.test",
            mcpPat = PAT, adminPassword = "pass", hmacSecret = "fedcba9876543210fedcba9876543210",
        )
        val service = SyncService.open(config)
        val oauth = OAuth2Server(
            dataDir = dir, publicOrigin = config.publicOrigin, adminPassword = "pass", mcpPat = PAT, hmacSecret = config.hmacSecret,
        )
        val mcp = Wb2McpServer(
            service.mirrorAccess, Wb2Renderer(service.mirrorAccess, config.cacheDir), SourceInspector(config.cacheDir), oauth,
            courseStore = CourseStore(config.coursesDir),
        )
        application { configureWb2Server(service, oauth, mcp) }
        try {
            Env(this, service, config).block()
        } finally {
            mcp.close()
            oauth.close()
            service.close()
        }
    }

    private fun onePagePdf(): ByteArray = ByteArrayOutputStream().also { out ->
        PDDocument().use { it.addPage(PDPage()); it.save(out) }
    }.toByteArray()

    private fun JsonObjectBuilder.at(course: String = "sde", chapter: String = "ito") {
        put("course", course)
        put("chapter", chapter)
    }

    private fun solutionOf(id: String) = "SECRET-$id"

    private suspend fun Env.writeChapter() {
        ok("course_create") { put("title", "SDE"); put("level", "graduate"); put("goal", "Learn this book") }
        ok("course_put_chapter") { put("course", "sde"); put("id", "ito"); put("title", "Ito calculus"); put("order", 0) }
        putKp("Here \$(dW)^2 = dt\$.")
        val specs = listOf(
            "a" to ("do" to "kp"), "b" to ("why" to "kp"), "c" to ("break" to "kp"), "d" to ("connect" to "kp"),
            "r1" to ("do" to "review"), "r2" to ("why" to "review"),
            "q1" to ("do" to "quiz"), "q2" to ("why" to "quiz"), "q3" to ("prove" to "quiz"),
        )
        ok("course_put_problems") {
            at()
            putJsonArray("problems") { specs.forEach { (id, s) -> addProblem(id, s.first, s.second) } }
        }
    }

    private suspend fun Env.putKp(readText: String, exampleSolution: String = solutionOf("example")) = ok("course_put_kp") {
        at()
        put("id", "ito-1"); put("title", "Ito for f(W)")
        putJsonArray("steps") {
            addStep("read-1", "read", readText)
            addStep("ex-1", "example", "Find \$d(W^2)\$.", exampleSolution)
            addObject { put("id", "b"); put("kind", "problem") }
            addStep("read-2", "read", "In general.")
        }
    }

    private fun kotlinx.serialization.json.JsonArrayBuilder.addStep(id: String, kind: String, text: String, solution: String? = null) =
        addObject {
            put("id", id); put("kind", kind); put("title", "Title $id"); put("text", text)
            if (solution != null) put("solution", solution)
        }

    private fun kotlinx.serialization.json.JsonArrayBuilder.addProblem(
        id: String, kind: String, use: String, solution: String = solutionOf(id), kpId: String = "ito-1", difficulty: String = "hard",
    ) = addObject {
        put("id", id); put("kp_id", kpId); put("kind", kind); put("use", use); put("difficulty", difficulty)
        put("question", "Question $id"); put("solution", solution)
        putJsonArray("key_points") { add(kotlinx.serialization.json.JsonPrimitive("KEYPOINT-$id")) }
    }

    private suspend fun Env.verifyAll() {
        while (true) {
            val items = ok("course_next_unverified") { at() }.json["items"]!!.jsonArray
            if (items.isEmpty()) return
            for (item in items) {
                val id = item.jsonObject["id"]!!.jsonPrimitive.content
                ok("course_submit_answer") { at(); put("item", id); put("answer", "my answer") }
                ok("course_confirm") { at(); put("item", id); put("agrees", true) }
            }
        }
    }

    @Test
    fun `hosted server lists the course tools and course_guide returns the bundled guide`(@TempDir dir: File) = courseTest(dir) {
        val names = rpc("tools/list", buildJsonObject {})["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(
            setOf(
                "course_guide", "course_create", "course_list", "course_get", "course_put_chapter", "course_put_kp",
                "course_put_step", "course_put_problems", "course_delete_item", "course_validate", "course_next_unverified",
                "course_submit_answer", "course_confirm", "course_publish", "course_get_work", "course_save_check",
                "course_put_figure", "course_get_figure", "course_unpublish", "course_delete_chapter", "course_delete",
            ),
            names.filter { it.startsWith("course_") }.toSet(),
        )
        assertTrue("wb_context" in names)
        assertTrue(ok("course_guide").text.isNotBlank())
    }

    @Test
    fun `verification hides solutions until an answer is submitted`(@TempDir dir: File) = courseTest(dir) {
        writeChapter()
        val next = ok("course_next_unverified") { at(); put("limit", 20) }
        assertEquals(10, next.json["items"]!!.jsonArray.size)
        assertFalse("SECRET" in next.text)
        assertFalse("KEYPOINT" in next.text)
        assertEquals(setOf("id", "kind", "question"), next.json["items"]!!.jsonArray.first().jsonObject.keys)
        assertEquals(4, ok("course_next_unverified") { at() }.json["items"]!!.jsonArray.size)

        assertTrue(call("course_confirm") { at(); put("item", "a"); put("agrees", true) }.isError)
        val shown = ok("course_submit_answer") { at(); put("item", "a"); put("answer", "mine") }
        assertEquals(solutionOf("a"), shown.str("solution"))
        assertEquals(listOf("KEYPOINT-a"), shown.strings("key_points"))

        // Disagreeing leaves it unverified, and the same answer can't be used to agree afterwards.
        assertFalse(ok("course_confirm") { at(); put("item", "a"); put("agrees", false) }.bool("verified"))
        assertTrue(call("course_confirm") { at(); put("item", "a"); put("agrees", true) }.isError)
        ok("course_submit_answer") { at(); put("item", "a"); put("answer", "mine again") }
        assertEquals(9, ok("course_confirm") { at(); put("item", "a"); put("agrees", true) }.int("remaining"))
    }

    @Test
    fun `only a changed question, solution or key point clears the verification`(@TempDir dir: File) = courseTest(dir) {
        writeChapter()
        verifyAll()
        suspend fun unverified() = ok("course_validate") { at() }.strings("unverified")
        assertEquals(emptyList(), unverified())

        putKp("A new explanation.")
        ok("course_put_problems") { at(); putJsonArray("problems") { addProblem("a", "do", "kp", difficulty = "easy") } }
        ok("course_put_chapter") { put("course", "sde"); put("id", "ito"); put("title", "Renamed"); put("order", 2) }
        assertEquals(emptyList(), unverified())

        ok("course_put_problems") { at(); putJsonArray("problems") { addProblem("a", "do", "kp", solution = "other") } }
        putKp("A new explanation.", exampleSolution = "other")
        assertEquals(listOf("example:ex-1", "a"), unverified())

        // Putting the old text back doesn't bring the old verification back.
        ok("course_put_problems") { at(); putJsonArray("problems") { addProblem("a", "do", "kp") } }
        assertTrue("a" in unverified())
    }

    @Test
    fun `publish is refused until valid and verified, then replaces the old version`(@TempDir dir: File) = courseTest(dir) {
        writeChapter()
        ok("course_delete_item") { at(); put("problem", "q1") }
        val invalid = call("course_publish") { at() }
        assertTrue(invalid.isError)
        assertTrue(invalid.strings("errors").any { "quiz" in it })
        assertEquals(9, invalid.strings("unverified").size)
        ok("course_put_problems") { at(); putJsonArray("problems") { addProblem("q1", "do", "quiz") } }

        val unverified = call("course_publish") { at() }
        assertTrue(unverified.isError)
        assertEquals(emptyList(), unverified.strings("errors"))
        assertTrue("example:ex-1" in unverified.strings("unverified"))
        assertTrue(manifest.notebooks.single().sources.isEmpty())

        verifyAll()
        assertTrue(ok("course_publish") { at() }.bool("changed"))
        val seq = service.projector.getMirrorMeta(VAULT).sourceSeq
        assertFalse(ok("course_publish") { at() }.bool("changed"))
        assertEquals(seq, service.projector.getMirrorMeta(VAULT).sourceSeq, "unchanged content must not add an op")

        val first = manifest.notebooks.single().sources.single()
        assertEquals(KIND_COURSE_CHAPTER, first.kind)
        assertEquals("course/sde/ito", first.externalSourceId)
        assertEquals("Ito calculus", CourseChapter.fromJson(blob(first)).title)
        assertEquals("", manifest.notebooks.single().activeSourceSha256)
        assertEquals("application/json", service.store.getBlobMeta(config.defaultTenantId, first.sha256)!!.contentType)

        ok("course_put_chapter") { put("course", "sde"); put("id", "ito"); put("title", "Second"); put("order", 0) }
        fun statusOf(reply: ToolReply) = reply.json["chapters"]!!.jsonArray.single().jsonObject["status"]!!.jsonPrimitive.content
        assertEquals("changed", statusOf(ok("course_get") { put("course", "sde") }))
        ok("course_publish") { at() }
        assertEquals("published", statusOf(ok("course_get") { put("course", "sde") }))
        val second = manifest.notebooks.single().sources.single()
        assertEquals("Second", second.name)

        // Back to the first content: its tombstoned row comes alive again.
        ok("course_put_chapter") { put("course", "sde"); put("id", "ito"); put("title", "Ito calculus"); put("order", 0) }
        ok("course_publish") { at() }
        assertEquals(first.sha256, manifest.notebooks.single().sources.single().sha256)
    }

    @Test
    fun `writes can be repeated, bad ids and bad problems save nothing`(@TempDir dir: File) = courseTest(dir) {
        writeChapter()
        writeChapter()
        assertEquals(1, manifest.notebooks.size, "creating the same course twice must not add a notebook")
        val problems = { r: ToolReply -> r.json["chapter"]!!.jsonObject["problems"]!!.jsonArray.size }
        assertEquals(9, problems(ok("course_get") { at() }))

        for (bad in listOf("../evil", "..", "a/b", "/etc/passwd", "A b", "x\u0000", "a".repeat(81))) {
            assertTrue(call("course_get") { at(course = bad) }.isError, bad)
            assertTrue(call("course_get") { at(chapter = bad) }.isError, bad)
            assertTrue(call("course_put_chapter") { put("course", "sde"); put("id", bad); put("title", "t"); put("order", 0) }.isError, bad)
            assertTrue(call("course_create") { put("title", "t"); put("level", "phd"); put("id", bad) }.isError, bad)
        }
        assertEquals(listOf("sde"), File(config.coursesDir, VAULT).list()!!.toList())
        assertFalse(File(config.dataDir, "evil").exists())

        val mixed = call("course_put_problems") {
            at()
            putJsonArray("problems") { addProblem("new-1", "do", "kp"); addProblem("new-2", "do", "kp", kpId = "nope") }
        }
        assertTrue(mixed.isError)
        assertTrue("problems[1]" in mixed.text)
        assertTrue(call("course_put_problems") { at(); putJsonArray("problems") { addProblem("x", "guess", "kp") } }.isError)
        assertTrue(
            call("course_put_problems") { at(); putJsonArray("problems") { addProblem("x", "do", "kp", solution = "y".repeat(500_001)) } }.isError,
        )
        assertEquals(9, problems(ok("course_get") { at() }))

        assertTrue(call("course_delete_item") { at() }.isError)
        assertTrue(call("course_delete_item") { at(); put("kp", "ito-1"); put("problem", "a") }.isError)
        assertEquals(9, ok("course_delete_item") { at(); put("kp", "ito-1") }.int("deleted_problems"))
    }

    @Test
    fun `steps are written page by page and can be moved and deleted`(@TempDir dir: File) = courseTest(dir) {
        writeChapter()
        verifyAll()
        suspend fun step(id: String, kind: String, after: String? = null, text: String? = null, solution: String? = null) =
            call("course_put_step") {
                at(); put("kp", "ito-1"); put("id", id); put("kind", kind)
                text?.let { put("text", it) }; solution?.let { put("solution", it) }; after?.let { put("after", it) }
            }
        suspend fun chapter() = CourseChapter.fromJson(ok("course_get") { at() }.json["chapter"]!!.toString())
        suspend fun unverified() = ok("course_validate") { at() }.strings("unverified")

        assertEquals(listOf("read-1", "ex-1", "b", "read-2", "read-3"), step("read-3", "read", text = "x").strings("steps"))
        assertEquals(listOf("read-1", "read-3", "ex-1", "b", "read-2"), step("read-3", "read", after = "read-1").strings("steps"))
        assertEquals("x", chapter().kps.single().steps[1].text, "a field that is left out keeps its value")
        assertEquals("read-2", step("read-2", "read", after = "start").strings("steps").first())
        assertTrue(step("read-2", "read", after = "read-2").isError)
        assertTrue(step("read-2", "read", after = "nope").isError)
        assertTrue(step("../x", "read", text = "x").isError)
        assertTrue(step("read-1", "read", solution = "s").isError)
        assertTrue(step("a", "problem", text = "s").isError)
        assertEquals(emptyList(), unverified(), "read steps and order don't clear any verification")

        // The verifier meets the items in the order of the pages.
        step("ex-1", "example", text = "Other question")
        step("ex-2", "example", after = "b", text = "Q2", solution = "S2")
        assertEquals(listOf("example:ex-1", "example:ex-2"), unverified())

        // A problem step may come before its problem, but it blocks publishing.
        assertFalse(step("later", "problem").isError)
        assertTrue(ok("course_validate") { at() }.strings("errors").any { "step later" in it })
        assertEquals(1, ok("course_delete_item") { at(); put("step", "later") }.int("deleted_steps"))

        val gone = ok("course_delete_item") { at(); put("problem", "b") }
        assertEquals(1 to 1, gone.int("deleted_steps") to gone.int("deleted_problems"))
        assertFalse(chapter().kps.single().steps.any { it.id == "b" })
        assertTrue(call("course_delete_item") { at(); put("step", "ex-1"); put("kp", "ito-1") }.isError)

        assertTrue(call("course_put_kp") { at(); put("id", "new"); put("title", "New") }.isError)
        ok("course_put_kp") { at(); put("id", "new"); put("title", "New"); putJsonArray("steps") {} }
        val twice = call("course_put_kp") {
            at(); put("id", "new"); put("title", "New")
            putJsonArray("steps") { addStep("s", "read", "1"); addStep("s", "read", "2") }
        }
        assertTrue(twice.isError)
    }

    @Test
    fun `draft and verification survive a restart`(@TempDir dir: File) {
        courseTest(dir) { writeChapter(); verifyAll() }
        courseTest(dir) {
            assertEquals(1, ok("course_list").json["courses"]!!.jsonArray.size)
            assertEquals(emptyList(), ok("course_validate") { at() }.strings("unverified"))
        }
    }

    private fun stroke(id: String) = WbStroke(
        id = id, color = "#1a1a2e", size = 6f, tool = WbTool.PEN,
        points = listOf(WbPoint(100f, 100f, 0.5f, 0L), WbPoint(300f, 260f, 0.6f, 16L), WbPoint(420f, 180f, 0.6f, 32L)),
    )

    private fun Env.openNote(id: String, tag: String, pages: List<Triple<String, Int, Boolean>>) {
        val notebookId = manifest.notebooks.single().id
        apply(WbOpPayload.UpsertSection(id, notebookId, "Note $id", updatedAt = 5L, tag = tag, courseRef = "course/sde/ito"))
        pages.forEachIndexed { i, (problem, scratch, inked) ->
            apply(WbOpPayload.UpsertPage(id, i, "$id-p$i", problemId = problem, scratch = scratch))
            if (inked) apply(WbOpPayload.AddStrokes(id, "$id-p$i", listOf(stroke("$id-s$i"))))
        }
    }

    @Test
    fun `get_work returns every scratch and save_check publishes the result`(@TempDir dir: File) = courseTest(dir) {
        writeChapter()
        verifyAll()
        ok("course_publish") { at() }
        openNote(
            "note", NoteTag.CHAPTER,
            listOf(
                Triple("", 0, true), Triple("a", 1, true), Triple("b", 1, true), Triple("a", 2, true), Triple("a", 2, true),
                Triple("c", 1, false), Triple("example:ex-1", 1, true),
            ),
        )
        // The draft changes after publishing: the check must use what the student saw.
        ok("course_put_problems") { at(); putJsonArray("problems") { addProblem("a", "do", "kp", solution = "DRAFT") } }

        val work = ok("course_get_work") { put("section", "note") }
        assertFalse("DRAFT" in work.text)
        assertEquals("ito-1", work.str("scope"))
        val kp = work.json["kp"]!!.jsonObject
        assertEquals(listOf("read-1", "ex-1", "read-2"), kp["steps"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertNull(work.json["pages_of_removed_problems"])
        val problems = work.json["problems"]!!.jsonArray.map { it.jsonObject }.associateBy { it["id"]!!.jsonPrimitive.content }
        assertEquals(setOf("a", "b", "c", "d"), problems.keys)
        assertEquals(solutionOf("a"), problems["a"]!!["solution"]!!.jsonPrimitive.content)
        assertEquals(
            listOf(1 to listOf(2), 2 to listOf(4, 5)),
            problems["a"]!!["scratches"]!!.jsonArray.map { s ->
                s.jsonObject["scratch"]!!.jsonPrimitive.int to s.jsonObject["pages"]!!.jsonArray.map { it.jsonPrimitive.int }
            },
        )
        assertEquals(
            listOf(true, true, false, false),
            listOf("a", "b", "c", "d").map { problems[it]!!["attempted"]!!.jsonPrimitive.booleanOrNull },
        )
        assertEquals(4, work.images)
        val labels = work.content.drop(1).filter { it["type"]!!.jsonPrimitive.content == "text" }.map { it["text"]!!.jsonPrimitive.content }
        assertEquals("Problem a, scratch 1, page 2:", labels.first())
        assertEquals("Problem b, scratch 1, page 3:", labels.last())
        assertEquals(1, ok("course_get_work") { put("section", "note"); put("problem", "b") }.images)
        assertTrue(call("course_get_work") { put("section", "sec-${manifest.notebooks.single().id}") }.isError)

        fun JsonObjectBuilder.results(vararg solved: Pair<String, Boolean>) {
            putJsonArray("results") {
                solved.forEach { (id, ok) -> addObject { put("problem_id", id); put("solved", ok); put("feedback", "f $id") } }
            }
        }
        val partial = call("course_save_check") { put("section", "note"); put("scope", "ito-1"); results("a" to true) }
        assertTrue(partial.isError)
        assertTrue("b, c, d" in partial.text)

        val failed = ok("course_save_check") {
            put("section", "Note note"); put("scope", "ito-1"); results("a" to true, "b" to false, "c" to false, "d" to false)
        }
        assertFalse(failed.bool("passed"))
        assertEquals(1, failed.int("solved"))
        val argued = ok("course_save_check") {
            put("section", "note"); put("scope", "ito-1"); put("summary", "You were right about b")
            results("a" to true, "b" to true, "c" to false, "d" to false)
        }
        assertTrue(argued.bool("passed"))
        val checks = manifest.notebooks.single().sources.filter { it.kind == KIND_COURSE_CHECK }
        assertEquals("check/note/ito-1", checks.single().externalSourceId)
        val saved = CourseCheck.fromJson(blob(checks.single()))
        assertEquals("course/sde/ito", saved.chapterSourceId)
        assertTrue(saved.passed)

        val again = ok("course_get_work") { put("section", "note") }
        assertEquals("You were right about b", again.json["previous_check"]!!.jsonObject["summary"]!!.jsonPrimitive.content)
    }

    @Test
    fun `quiz work is capped and continues with a cursor`(@TempDir dir: File) = courseTest(dir) {
        writeChapter()
        verifyAll()
        ok("course_publish") { at() }
        openNote("quiz-note", NoteTag.QUIZ, (1..14).map { Triple("q1", it, true) })
        apply(WbOpPayload.SetActiveState(activeSectionId = "quiz-note"))

        val first = ok("course_get_work")
        assertEquals("quiz", first.str("scope"))
        assertEquals(12, first.images)
        val images = first.json["images"]!!.jsonObject
        assertEquals(2, images["missing"]!!.jsonArray.size)
        val rest = ok("course_get_work") { put("cursor", images["next_cursor"]!!.jsonPrimitive.content) }
        assertEquals(2, rest.images)
        assertEquals(0, rest.json["images"]!!.jsonObject["missing"]!!.jsonArray.size)
        assertTrue(call("course_save_check") {
            put("section", "quiz-note"); put("scope", "ito-1")
            putJsonArray("results") { addObject { put("problem_id", "q1"); put("solved", true); put("feedback", "") } }
        }.isError)
    }

    @Test
    fun `PDF sources stay as they were and course sources stay out of the wb tools`(@TempDir dir: File) = courseTest(dir) {
        writeChapter()
        verifyAll()
        ok("course_publish") { at() }
        val pdf = onePagePdf()
        val b64 = kotlin.io.encoding.Base64.encode(pdf)
        ok("wb_add_source") { put("notebook", "SDE"); put("filename", "book.pdf"); put("base64_pdf", b64) }

        val notebook = manifest.notebooks.single()
        assertEquals(sha256Hex(pdf), notebook.activeSourceSha256, "a PDF added after a chapter becomes active")
        assertEquals(1, ok("wb_list_sources").json["sources"]!!.jsonArray.size)
        assertFalse(KIND_COURSE_CHAPTER in ok("wb_context").text)
        assertFalse(KIND_COURSE_CHAPTER in ok("wb_get_notebook").text)
        assertEquals("book.pdf", ok("wb_get_source").str("name"))
        assertTrue(call("wb_read_source_pages") { put("source", "Ito calculus") }.isError)

        ok("course_create") { put("title", "SDE"); put("level", "graduate") }
        val course = ok("course_get") { put("course", "sde") }.json["course"]!!.jsonObject
        assertEquals(sha256Hex(pdf), course["book_sha256"]!!.jsonPrimitive.content)
        assertEquals("Learn this book", course["goal"]!!.jsonPrimitive.content)

        // Two PDFs with the same external id are not course content, so neither replaces the other.
        val projector = service.projector
        projector.appendAttachSourceOp(VAULT, notebook.id, "a".repeat(64), "x.pdf", 1, externalSourceId = "nlm")
        projector.appendAttachSourceOp(VAULT, notebook.id, "b".repeat(64), "y.pdf", 1, externalSourceId = "nlm")
        assertEquals(3, manifest.notebooks.single().pdfSources.size)
        assertEquals(sha256Hex(pdf), manifest.notebooks.single().activeSourceSha256)
    }

    @Test
    fun `a stale course source or active source from the writer is ignored`(@TempDir dir: File) = courseTest(dir) {
        writeChapter()
        verifyAll()
        ok("course_publish") { at() }
        val v1 = manifest.notebooks.single().sources.single()
        ok("course_put_chapter") { put("course", "sde"); put("id", "ito"); put("title", "v2"); put("order", 0) }
        ok("course_publish") { at() }
        val nb = manifest.notebooks.single()
        apply(WbOpPayload.UpsertSource(nb.id, v1), WbOpPayload.SetActiveSource(nb.id, nb.sources.single().sha256, 9L))
        assertEquals("v2", manifest.notebooks.single().sources.single().name)
        assertEquals("", manifest.notebooks.single().activeSourceSha256)
    }

    @Test
    fun `old mirrors and old baselines are migrated and course fields round trip`(@TempDir dir: File) = courseTest(dir) {
        fun oldDb(file: File) {
            file.parentFile.mkdirs()
            DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { c ->
                c.createStatement().use { st ->
                    WhiteboardSchema.ALL_DDL.forEach(st::execute)
                    st.execute("ALTER TABLE sections DROP COLUMN tag")
                    st.execute("ALTER TABLE sections DROP COLUMN course_ref")
                    st.execute("ALTER TABLE pages DROP COLUMN problem_id")
                    st.execute("ALTER TABLE pages DROP COLUMN scratch")
                    st.execute("INSERT INTO notebooks(id, name, color, updated_at) VALUES ('nb', 'Old', '#000000', 1)")
                    st.execute("INSERT INTO sections(id, notebook_id, name, updated_at) VALUES ('sec', 'nb', 'S', 1)")
                    st.execute("INSERT INTO pages(section_id, page_index, id) VALUES ('sec', 0, 'p0')")
                }
            }
        }
        val epoch = service.projector.getMirrorMeta(VAULT).writerEpoch
        // Left on disk by an older server.
        oldDb(File(config.vaultsDir, "$VAULT/epoch-$epoch.sqlite"))
        assertEquals("", manifest.notebooks.single().sections.single().tag)
        apply(
            WbOpPayload.UpsertSection("sec", "nb", "S", updatedAt = 2L, tag = NoteTag.CHAPTER, courseRef = "course/sde/ito"),
            WbOpPayload.UpsertPage("sec", 1, "p1", problemId = "a", scratch = 2),
        )
        val section = manifest.notebooks.single().sections.single()
        assertEquals(NoteTag.CHAPTER to "course/sde/ito", section.tag to section.courseRef)
        val pages = service.projector.readDocument(VAULT, "sec").pages
        assertEquals(listOf("" to 0, "a" to 2), pages.map { it.problemId to it.scratch })

        // Uploaded by an older tablet.
        val baseline = File(dir, "old-baseline.sqlite").also(::oldDb)
        service.projector.publishBaseline(VAULT, epoch, baseline)
        assertEquals("", manifest.notebooks.single().sections.single().courseRef)
        assertNull(service.projector.readDocument(VAULT, "sec").pages.firstOrNull { it.problemId.isNotBlank() })
        assertNotNull(service.projector.mirrorDbFile(VAULT))
    }

    private fun svg(fill: String = "var(--accent)") =
        """<svg viewBox="0 0 700 300"><rect x="10" y="10" width="300" height="200" fill="$fill"/><text x="20" y="250" fill="var(--fg)">ΔW² ≤ √h</text></svg>"""

    private suspend fun Env.putFigure(id: String, code: String = svg(), caption: String = "Notice \$x\$", extra: JsonObjectBuilder.() -> Unit = {}) =
        call("course_put_figure") { at(); put("id", id); put("caption", caption); put("code", code); extra() }

    private suspend fun Env.askWithFigure(id: String, question: String, solution: String = solutionOf(id)) = ok("course_put_problems") {
        at()
        putJsonArray("problems") {
            addObject {
                put("id", id); put("kp_id", "ito-1"); put("kind", "do"); put("use", "kp"); put("difficulty", "hard")
                put("question", question); put("solution", solution); putJsonArray("key_points") {}
            }
        }
    }

    private fun ToolReply.items() = json["items"]!!.jsonArray.map { it.jsonObject }
    private fun JsonObject.str(key: String) = get(key)?.jsonPrimitive?.contentOrNull
    private fun ToolReply.figureImages() = json["images"]!!.jsonArray.map { it.jsonObject.str("figure") to it.jsonObject.str("theme") }

    @Test
    fun `figures are saved, checked by looking at them and published`(@TempDir dir: File) = courseTest(dir) {
        writeChapter()
        verifyAll()
        suspend fun unverified() = ok("course_validate") { at() }.strings("unverified")

        val refused = putFigure("sets", "<svg><script/></svg>") { put("height", 9000) }
        assertTrue(refused.isError)
        assertTrue(refused.strings("problems").size >= 3, refused.text)
        assertTrue(putFigure("../x").isError)
        assertTrue(putFigure("sets", svg("url(https://evil.example/x)")).isError)
        assertEquals(emptyList(), unverified(), "nothing was saved")

        val saved = putFigure("sets")
        assertFalse(saved.isError, saved.text)
        assertEquals("![[sets]]", saved.str("show_with"))
        assertNull(saved.json["not_drawn"])
        putFigure("answer")
        val slider = "<input type='range'><script>let hiddenCode = 1</script>"
        assertFalse(putFigure("slider", slider) { put("kind", "interactive") }.isError)
        putKp("Before SEEN.\n\n![[sets]]\n\nAfter.\n\n![[slider]]")
        askWithFigure("a", "Look:\n\n![[sets]]\n\nWhat is it?", "SECRET-a\n\n![[answer]]")
        ok("course_put_chapter") { put("course", "sde"); put("id", "ito"); put("title", "Ito calculus"); put("order", 0) }
        assertEquals(listOf("figure:sets", "figure:slider", "a", "figure:answer"), unverified())
        assertTrue(call("course_publish") { at() }.isError)

        val next = ok("course_next_unverified") { at() }
        val (sets, interactive, a, answer) = next.items()
        assertEquals("Notice \$x\$", sets.str("caption"))
        assertTrue("SEEN" in sets["shown_in"].toString())
        assertNull(sets["code"])
        assertEquals(slider, interactive.str("code"))
        assertTrue("nobody has seen it" in interactive.str("note")!!)
        assertEquals(listOf("sets"), a["figures"]!!.jsonArray.map { it.jsonObject.str("id") })
        assertEquals("solution of problem a", answer["shown_in"]!!.jsonArray.single().jsonObject.str("place"))
        assertFalse("SECRET" in next.text)
        assertEquals(
            listOf("sets" to "light", "sets" to "dark", "sets" to "light", "answer" to "light", "answer" to "dark"), next.figureImages(),
        )
        assertEquals(5, next.images)

        // An answer about a figure shows nothing new, and needs a confirmation as usual.
        assertTrue(call("course_confirm") { at(); put("item", "figure:slider"); put("agrees", true) }.isError)
        val answered = ok("course_submit_answer") { at(); put("item", "figure:slider"); put("answer", "I read the code") }
        assertFalse("hiddenCode" in answered.text || answered.json.containsKey("solution"))
        val no = ok("course_confirm") { at(); put("item", "figure:slider"); put("agrees", false) }
        assertTrue("course_put_figure" in no.str("next")!!)
        verifyAll()
        ok("course_submit_answer") { at(); put("item", "figure:slider"); put("answer", "I read the code") }
        ok("course_confirm") { at(); put("item", "figure:slider"); put("agrees", true); put("note", "Never seen running") }

        val published = ok("course_publish") { at() }
        val unseen = published.json["unseen_figures"]!!.jsonArray.single().jsonObject
        assertEquals("slider" to "Never seen running", unseen.str("id") to unseen.str("note"))
        assertEquals(3, CourseChapter.fromJson(blob(manifest.notebooks.single().sources.single())).figures.size)

        // Each part of a figure was judged, so each change needs a new look. The other fields stay.
        putFigure("sets", caption = "Other caption")
        assertEquals(listOf("figure:sets"), unverified())
        verifyAll()
        putFigure("sets", caption = "Other caption") { put("height", 400) }
        assertEquals(listOf("figure:sets"), unverified())
        putFigure("sets", caption = "Other caption")
        val got = ok("course_get_figure") { at(); put("figure", "sets") }
        assertEquals(400 to 2, got.int("height") to got.images)
        assertEquals(0, ok("course_get_figure") { at(); put("figure", "slider") }.images)
        assertTrue(call("course_get_figure") { at(); put("figure", "nope") }.isError)

        val outline = ok("course_get") { put("course", "sde") }
        assertTrue("slider" in outline.text)
        assertFalse("<svg" in outline.text || "hiddenCode" in outline.text)
        assertTrue("hiddenCode" in ok("course_get") { at() }.text)

        val deleted = ok("course_delete_item") { at(); put("figure", "answer") }
        assertEquals(1, deleted.int("deleted_figures"))
        assertEquals(listOf("solution of problem a"), deleted.strings("still_shown_in"))
        assertTrue(ok("course_validate") { at() }.strings("errors").any { "answer" in it })
    }

    @Test
    fun `a figure the server can't draw is reported and comes as code`(@TempDir dir: File) = courseTest(dir) {
        writeChapter()
        verifyAll()
        val odd = """<svg viewBox="0 0 700 300"><text x="9" y="50">x<tspan baseline-shift="super">2</tspan></text></svg>"""
        assertTrue("baseline-shift" in putFigure("odd", odd).strings("not_drawn").single())
        putFigure("broken", "<svg viewBox='0 0 7 3'><g></svg>")
        putKp("![[odd]]\n\n![[broken]]")
        val (first, second) = ok("course_next_unverified") { at() }.items()
        assertTrue("baseline-shift" in first["not_drawn"].toString())
        assertTrue("well-formed" in second["not_drawn"].toString())
        assertTrue("<g>" in second.str("code")!!)
        verifyAll()
        assertEquals(2, ok("course_publish") { at() }.json["unseen_figures"]!!.jsonArray.size)
    }

    @Test
    fun `many figures come in several answers`(@TempDir dir: File) = courseTest(dir) {
        writeChapter()
        verifyAll()
        repeat(8) { putFigure("f$it") }
        putKp((0..7).joinToString("\n\n") { "![[f$it]]" })
        val next = ok("course_next_unverified") { at(); put("limit", 20) }
        assertEquals(6 to 12, next.items().size to next.images)
        assertEquals(8, next.int("remaining"))
    }

    @Test
    fun `get_work adds the figures of the questions after the scratches`(@TempDir dir: File) = courseTest(dir) {
        writeChapter()
        putFigure("sets")
        putFigure("answer")
        askWithFigure("a", "Look:\n\n![[sets]]", "S\n\n![[answer]]")
        verifyAll()
        ok("course_publish") { at() }
        openNote("note", NoteTag.CHAPTER, (1..12).map { Triple("a", it, true) })

        val first = ok("course_get_work") { put("section", "note") }
        assertEquals(listOf("sets"), first.json["figures"]!!.jsonArray.map { it.jsonObject.str("id") })
        val images = first.json["images"]!!.jsonObject
        assertEquals(12 to 13, first.images to images["total"]!!.jsonPrimitive.int)
        assertEquals("figure:sets", images.str("next_cursor"))
        val rest = ok("course_get_work") { put("section", "note"); put("cursor", "figure:sets") }
        assertEquals("Figure sets, light:", rest.content[1].str("text"))
        assertEquals(1, rest.images)
        assertNull(rest.json["images"]!!.jsonObject["next_cursor"])
        assertEquals(0, ok("course_get_work") { put("section", "note"); put("problem", "b") }.images)
    }

    @Test
    fun `a draft from before figures loads and keeps its verification`(@TempDir dir: File) {
        courseTest(dir) { writeChapter(); verifyAll(); ok("course_publish") { at() } }
        var hashes = ""
        val state = dir.walkTopDown().single { it.path.endsWith("sde/state/ito.json") }.also { hashes = it.readText() }
        val chapter = dir.walkTopDown().single { it.path.endsWith("sde/chapters/ito.json") }
        val raw = Json.parseToJsonElement(chapter.readText()).jsonObject
        assertTrue("figures" in raw)
        chapter.writeText(JsonObject(raw - "figures").toString())
        courseTest(dir) {
            assertEquals(emptyList(), ok("course_validate") { at() }.strings("unverified"))
            assertFalse(ok("course_publish") { at() }.bool("changed"), "the tablet's version stays the same")
            putFigure("sets")
            putKp("![[sets]]")
            assertEquals(listOf("figure:sets"), ok("course_validate") { at() }.strings("unverified"))
        }
        // The hash of an item made before figures existed must stay valid.
        assertTrue(sha256Hex("10:Question a8:SECRET-a10:KEYPOINT-a") in hashes)
        assertTrue(state.isFile)
    }

    @Test
    fun `unpublish takes the chapter away and keeps the student's work`(@TempDir dir: File) = courseTest(dir) {
        writeChapter()
        verifyAll()
        assertFalse(ok("course_unpublish") { at() }.bool("unpublished"))
        ok("course_publish") { at() }
        val published = manifest.notebooks.single().sources.single()
        openNote("note", NoteTag.CHAPTER, listOf(Triple("a", 1, true)))
        ok("course_save_check") {
            put("section", "note"); put("scope", "ito-1")
            putJsonArray("results") {
                listOf("a", "b", "c", "d").forEach { addObject { put("problem_id", it); put("solved", true); put("feedback", "") } }
            }
        }

        val refused = call("course_delete_chapter") { at() }
        assertTrue(refused.isError && "course_unpublish" in refused.text)
        assertTrue(call("course_delete") { put("course", "sde") }.isError)
        assertTrue(ok("course_unpublish") { at() }.bool("unpublished"))
        assertFalse(ok("course_unpublish") { at() }.bool("unpublished"))

        val sources = manifest.notebooks.single().sources
        assertTrue(sources.none { it.kind == KIND_COURSE_CHAPTER })
        assertTrue(sources.any { it.externalSourceId == "check/note/ito-1" }, "the result stays")
        // Old tablets must read what takes the chapter's place, and must not count it as a passed check.
        val stand = CourseCheck.fromJson(blob(sources.single { it.externalSourceId == "course/sde/ito" }))
        assertFalse(stand.passed)
        assertEquals(1, service.projector.readDocument(VAULT, "note").pages.single { it.problemId == "a" }.strokes.size)
        assertTrue(call("course_get_work") { put("section", "note") }.isError)
        // The tablet may still send the chapter that it had.
        apply(WbOpPayload.UpsertSource(manifest.notebooks.single().id, published))
        assertTrue(manifest.notebooks.single().sources.none { it.kind == KIND_COURSE_CHAPTER })

        // Publishing the same content again brings it back, with the work.
        assertEquals(emptyList(), ok("course_validate") { at() }.strings("unverified"))
        assertTrue(ok("course_publish") { at() }.bool("changed"))
        assertEquals(published.sha256, manifest.notebooks.single().sources.single { it.externalSourceId == "course/sde/ito" }.sha256)
        assertEquals(1, ok("course_get_work") { put("section", "note") }.images)

        ok("course_unpublish") { at() }
        ok("course_put_chapter") { put("course", "sde"); put("id", "next"); put("title", "N"); put("order", 1) }
        ok("course_put_kp") {
            put("course", "sde"); put("chapter", "next"); put("id", "k"); put("title", "K"); putJsonArray("steps") {}
            putJsonArray("needs") { add(kotlinx.serialization.json.JsonPrimitive("ito-1")) }
        }
        assertEquals(listOf("k"), ok("course_delete_chapter") { at() }.strings("kps_that_needed_it"))
        assertFalse(ok("course_delete_chapter") { at() }.bool("deleted"))
        assertTrue(call("course_get") { at() }.isError)
        assertTrue(call("course_delete") { put("course", "../sde") }.isError)
        assertEquals(1, ok("course_delete") { put("course", "sde") }.int("deleted_chapters"))
        assertEquals(0, ok("course_list").json["courses"]!!.jsonArray.size)
        assertEquals(listOf<String>(), File(config.coursesDir, VAULT).list()!!.toList())
        assertEquals(1, service.projector.readDocument(VAULT, "note").pages.single { it.problemId == "a" }.strokes.size)
    }
}
