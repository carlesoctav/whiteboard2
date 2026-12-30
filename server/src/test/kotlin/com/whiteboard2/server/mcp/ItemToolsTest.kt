package com.whiteboard2.server.mcp

import com.whiteboard2.model.NoteType
import com.whiteboard2.model.Source
import com.whiteboard2.model.firstPageId
import com.whiteboard2.server.TestVault
import com.whiteboard2.server.configureWb2Server
import com.whiteboard2.server.lineStroke
import com.whiteboard2.server.oauth.OAuth2Server
import com.whiteboard2.server.render.Wb2Renderer
import com.whiteboard2.server.source.SourceInspector
import com.whiteboard2.server.sync.SyncService
import com.whiteboard2.server.testConfig
import com.whiteboard2.server.typst.PageMaker
import com.whiteboard2.server.typst.TypstChecker
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.WbOpPayload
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SECRET = "TheSecretAnswer"

class ItemToolsTest {
    @TempDir
    lateinit var dir: File

    private class Answer(val isError: Boolean, val content: JsonArray) {
        val texts = content.map { it.jsonObject }.filter { it.text("type") == "text" }.map { it.text("text") }
        val images = content.count { it.jsonObject.text("type") == "image" }
        val all = texts.joinToString("\n")
        val json: JsonObject by lazy { Json.parseToJsonElement(texts.first { it.startsWith("{") }).jsonObject }
        val id: String get() = json.text("id")
    }

    private inner class Tools(private val app: ApplicationTestBuilder, val vault: TestVault, private val oauth: OAuth2Server) {
        suspend fun rpc(method: String, params: JsonObject, token: String = "test-pat"): JsonObject {
            val response = app.client.post("/mcp") {
                header(HttpHeaders.Authorization, "Bearer $token")
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                contentType(ContentType.Application.Json)
                setBody(
                    buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("id", 1)
                        put("method", method)
                        put("params", params)
                    }.toString(),
                )
            }
            return Json.parseToJsonElement(response.bodyAsText()).jsonObject
        }

        suspend fun call(name: String, vararg args: Pair<String, Any>, token: String = "test-pat"): Answer {
            val arguments = JsonObject(args.associate { (k, v) -> k to if (v is Number) JsonPrimitive(v) else JsonPrimitive("$v") })
            val answer = rpc("tools/call", buildJsonObject { put("name", name); put("arguments", arguments) }, token)
            val result = checkNotNull(answer["result"]) { "$answer" }.jsonObject
            return Answer(result["isError"]?.jsonPrimitive?.content == "true", result["content"]!!.jsonArray)
        }

        suspend fun ok(name: String, vararg args: Pair<String, Any>): Answer =
            call(name, *args).also { assertFalse(it.isError, "$name: ${it.all}") }

        suspend fun fails(name: String, vararg args: Pair<String, Any>): String =
            call(name, *args).also { assertTrue(it.isError, "$name should fail: ${it.all}") }.all

        fun readToken(): String = oauth.mintAccessToken("c", scope = "wb:read")

        suspend fun addToNotebook(notebook: String, title: String, vararg more: Pair<String, Any>) =
            ok("wb_problem_add", "notebook" to notebook, "title" to title, "body" to "Show \$x = x\$.", "solution" to "By *$SECRET*.", *more)

        /** Makes a problem and puts it into a note. */
        suspend fun addProblem(note: String, title: String, position: Int? = null, vararg more: Pair<String, Any>): Answer {
            val notebook = vault.read { it.manifest() }.notebooks.single { nb -> nb.notes.any { it.id == note } }
            return addToNotebook(notebook.id, title, *more).also {
                ok("wb_item_place", *listOfNotNull("item" to it.id, "note" to note, position?.let { "position" to it }).toTypedArray())
            }
        }

        fun write(problem: String, stroke: String = "ink-$problem") =
            vault.push(WbOpPayload.AddStrokes(firstPageId(problem), listOf(lineStroke(stroke))), WbOpPayload.SetActiveState(docId = problem, workedAt = System.currentTimeMillis()))

        /** What the tablet would get from the server. */
        fun sent(): List<SourceOpEnvelope> = vault.service.store.pullSourceOps(vault.vaultId, 0, 100).ops
            .map { InternetSyncJson.decodeFromString(SourceOpEnvelope.serializer(), it.payloadJson) }
    }

    /** Two notebooks: Analysis with a PDF of 30 pages and a note, and Algebra with a note of the same name. */
    private fun tools(typst: TypstChecker = TypstChecker(), test: suspend Tools.() -> Unit) = testApplication {
        val service = SyncService.open(testConfig(dir))
        val config = service.config
        val oauth = OAuth2Server(
            config.dataDir, config.publicOrigin, config.adminPassword, config.mcpPat, config.hmacSecret, config.defaultTenantId, config.defaultVaultId,
        )
        val server = Wb2McpServer(service.projector, Wb2Renderer(service.projector, config.cacheDir), SourceInspector(config.cacheDir), oauth, typst = typst)
        application { configureWb2Server(service, oauth, server) }
        val vault = TestVault(service)
        vault.push(
            WbOpPayload.UpsertNotebook("nb", "Analysis", activeSourceSha256 = "a".repeat(64), updatedAt = 1),
            WbOpPayload.UpsertSource("nb", Source("a".repeat(64), "abbott.pdf", pageCount = 30)),
            WbOpPayload.UpsertNote("n1", "nb", "Chapter 1", updatedAt = 1),
            WbOpPayload.UpsertNotebook("nb2", "Algebra", sortOrder = 1, updatedAt = 1),
            WbOpPayload.UpsertNote("n2", "nb2", "Chapter 1", updatedAt = 1),
        )
        try {
            Tools(this, vault, oauth).test()
        } finally {
            server.close()
            oauth.close()
            service.close()
        }
    }

    @Test
    fun `a quiz from an empty note to an unlocked solution`() = tools {
        val none = ok("wb_quiz_context")
        assertContains(none.all, "wb_create_note")
        assertContains(none.all, "abbott.pdf")

        val added = addToNotebook("analysis", "Exercise 1.2.3", "reference" to "Abbott, Exercise 1.2.3", "source_page" to 12)
        assertEquals(2, added.images)
        assertNull(added.json["typst_warnings"])
        assertEquals("""["body","solution"]""", added.json["previews"].toString())
        assertEquals("abbott.pdf", added.json.text("source"), "the open PDF is the default")
        assertEquals("12", added.json.text("source_page"))
        assertEquals("new", added.json.text("status"))
        assertNull(added.json["note_id"], "it is in no note yet")
        val problem = added.id
        val second = addToNotebook("nb", "Second").id
        val made = ok("wb_create_note", "notebook" to "analysis", "name" to "Quiz 1", "type" to "quiz", "items" to "$problem, $second").json
        assertEquals("2", made.text("item_count"))
        val quiz = made.text("note_id")
        assertEquals(listOf(problem, second), vault.read { r -> r.itemsOf(quiz).map { it.id } })
        assertContains(fails("wb_create_note", "notebook" to "nb", "name" to "quiz 1"), quiz)
        assertContains(fails("wb_create_note", "notebook" to "nb2", "name" to "Quiz", "items" to problem), "No problem or explanation")
        assertFalse(SECRET in ok("wb_problem_list", "note" to quiz).all, "problem list never leaks locked solution")
        assertEquals(listOf(NoteType.QUIZ), sent().mapNotNull { (it.change as? WbOpPayload.UpsertNote)?.type })
        assertEquals(2, sent().count { it.change is WbOpPayload.PutItem })

        assertContains(fails("wb_problem_mark", "problem" to problem, "verdict" to "wrong", "feedback" to "x"), "hasn't written")
        assertContains(fails("wb_problem_unlock", "problem" to problem), "hasn't written")
        assertContains(fails("wb_problem_render", "problem" to problem), "hasn't written")
        assertContains(fails("wb_quiz_render"), "hasn't written")

        write(problem)
        val context = ok("wb_quiz_context")
        assertContains(context.texts.first(), "To mark in the quiz 'Quiz 1': 'Exercise 1.2.3'.")
        val first = context.json["problems"]!!.jsonArray[0].jsonObject
        assertEquals(listOf("started", "true", "[1]", "false"), listOf("status", "needs_mark").map(first::text) + first["written_pages"].toString() + first.text("solution_unlocked"))
        assertContains(first.text("solution"), SECRET)
        assertEquals("Abbott, Exercise 1.2.3", first.text("reference"))
        assertContains(context.json["sources"].toString(), "abbott.pdf")

        val work = ok("wb_quiz_render")
        assertEquals(1, work.images)
        assertContains(work.all, "Problem 'Exercise 1.2.3'")
        assertEquals(1, ok("wb_problem_render", "problem" to "exercise 1.2.3").images)
        assertEquals(1, ok("wb_render_page", "problem" to problem).images)

        val mark = ok("wb_problem_mark", "problem" to problem, "verdict" to "partial", "feedback" to "Line 2: why is \$x = x\$?")
        assertEquals("try_again", mark.json.text("status"))
        assertEquals("false", mark.json.text("needs_mark"))
        assertFalse(SECRET in mark.all, "a mark never shows the solution")
        assertContains(fails("wb_problem_mark", "problem" to problem, "verdict" to "great", "feedback" to "x"), "correct, partial, wrong")
        assertContains(fails("wb_problem_mark", "problem" to problem, "verdict" to "wrong", "feedback" to "\$x"), "Line 1")
        assertContains(ok("wb_quiz_context").texts.first(), "Nothing in the quiz")

        val unlocked = ok("wb_problem_unlock", "problem" to problem)
        assertEquals("true", unlocked.json.text("solution_unlocked"))
        assertFalse(SECRET in unlocked.all)
        val before = sent().size
        ok("wb_problem_unlock", "problem" to problem)
        assertEquals(before, sent().size, "unlocking again sends nothing")

        val full = ok("wb_problem_get", "problem" to problem)
        assertContains(full.all, SECRET)
        assertEquals("partial", full.json["marks"]!!.jsonArray.single().jsonObject.text("verdict"))
        assertEquals(2, full.images)
    }

    @Test
    fun `reviews are apart from quizzes and the one with work comes first`() = tools {
        val old = ok("wb_create_note", "notebook" to "nb", "name" to "Review 1", "type" to "review").json.text("note_id")
        val problem = addProblem(old, "Old").id
        Thread.sleep(5)
        ok("wb_create_note", "notebook" to "nb2", "name" to "Review 2", "type" to "review")
        assertContains(ok("wb_quiz_context").all, "There is no quiz yet")
        assertEquals("Review 2", ok("wb_review_context").json["review"]!!.jsonObject.text("name"))
        write(problem)
        val context = ok("wb_review_context")
        assertEquals("Review 1", context.json["review"]!!.jsonObject.text("name"))
        assertContains(context.json["others"].toString(), "Review 2")
        assertEquals(1, ok("wb_review_render", "review" to "review 1", "problem" to "old").images)
        assertContains(fails("wb_quiz_context", "quiz" to "Review 1"), "No quiz is called")
    }

    @Test
    fun `problems can be listed, moved, edited and deleted until there is ink`() = tools {
        val (a, b, c) = listOf("A", "B", "C").map { addProblem("n1", it).id }
        suspend fun titles() = ok("wb_problem_list", "note" to "n1").json["problems"]!!.jsonArray.map { it.jsonObject.text("title") }
        assertEquals(listOf("A", "B", "C"), titles())
        addProblem("n1", "First", 1)
        val before = sent().size
        ok("wb_item_place", "item" to a, "note" to "n1", "position" to 4)
        assertEquals(1, sent().size - before, "only the one that moves is sent")
        assertEquals(listOf("First", "B", "C", "A"), titles())
        assertEquals("2", ok("wb_item_place", "item" to "c", "note" to "n1", "position" to 2).json.text("position"))
        assertEquals(listOf("First", "C", "B", "A"), titles())
        ok("wb_item_place", "item" to "C", "note" to "n1", "position" to 3)
        assertEquals(listOf("First", "B", "C", "A"), titles())

        ok("wb_problem_edit", "problem" to b, "title" to "New name", "reference" to "Ex 1", "source_page" to 3)
        val edited = ok("wb_problem_get", "problem" to b).json
        assertEquals(listOf("New name", "Ex 1", "3", "Show \$x = x\$."), listOf("title", "reference", "source_page", "body").map(edited::text))
        ok("wb_problem_edit", "problem" to b, "reference" to "")
        assertNull(ok("wb_problem_get", "problem" to b).json["reference"])
        assertContains(fails("wb_problem_edit", "problem" to b, "source_page" to 31), "between 1 and 30")
        assertContains(fails("wb_problem_edit", "problem" to b, "body" to "\$oops"), "Line 1")
        assertEquals("Show \$x = x\$.", ok("wb_problem_get", "problem" to b).json.text("body"))

        ok("wb_problem_delete", "problem" to c)
        assertEquals(listOf("First", "New name", "A"), titles())
        addProblem("n1", "Third", 3)
        assertEquals(listOf("First", "New name", "Third", "A"), titles(), "the deleted one isn't counted")
        write(b)
        assertContains(fails("wb_problem_delete", "problem" to b), "has written on")
        ok("wb_problem_edit", "problem" to b, "body" to "Better.")
        assertEquals(1, vault.read { it.document(b)!!.pages.single().strokes.size }, "an edit keeps the ink")
        assertEquals(listOf("New name"), ok("wb_problem_list", "status" to "started").json["problems"]!!.jsonArray.map { it.jsonObject.text("title") })
    }

    @Test
    fun `one problem in two notes`() = tools {
        vault.push(WbOpPayload.UpsertNote("n3", "nb", "Quiz", NoteType.QUIZ, updatedAt = 1))
        val problem = addProblem("n1", "Shared").id
        addProblem("n3", "Other")
        assertContains(fails("wb_item_place", "item" to problem, "note" to "n2"), "belongs to the notebook 'Analysis'")
        val placed = ok("wb_item_place", "item" to problem, "note" to "n3", "position" to 1).json
        assertEquals("n3" to "1", placed.text("note_id") to placed.text("position"))
        assertContains(placed["also_in"].toString(), "\"n1\"")
        assertEquals(2, ok("wb_problem_list").json["problems"]!!.jsonArray.size, "listed once")
        write(problem)
        assertEquals("started", ok("wb_problem_get", "problem" to "shared").json.text("status"))
        assertContains(fails("wb_problem_delete", "problem" to problem), "has written on")

        ok("wb_item_remove", "item" to problem, "note" to "n1")
        assertContains(fails("wb_item_remove", "item" to problem, "note" to "n1"), "doesn't have it")
        assertEquals(listOf("Shared", "Other"), vault.read { r -> r.itemsOf("n3").map { it.title } })
        assertNull(ok("wb_item_remove", "item" to problem, "note" to "n3").json["note_id"])

        vault.push(WbOpPayload.DeleteNote("n3", System.currentTimeMillis()))
        val left = ok("wb_problem_list", "notebook" to "nb").json["problems"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("Shared" to false, "Other" to false), left.map { it.text("title") to ("note_id" in it) }, "both stay in the notebook")
        assertContains(ok("wb_context").json["recent_pages"].toString(), problem)
        assertContains(ok("wb_get_notebook", "notebook" to "nb").json["notebook"]!!.jsonObject["items_in_no_note"].toString(), problem)
        assertEquals(1, ok("wb_problem_render", "problem" to problem).images)
        ok("wb_item_place", "item" to "shared", "note" to "n1")
        assertEquals(1, ok("wb_problem_render", "problem" to problem).images, "with its handwriting")
    }

    @Test
    fun `the page goes to the tablet with the text`() = tools {
        val problem = addProblem("n1", "One").id
        val item = sent().firstNotNullOf { (it.change as? WbOpPayload.PutItem)?.item }
        assertContains(item.bodyHtml, "<math>")
        assertContains(item.solutionHtml, "<strong>$SECRET</strong>")
        ok("wb_problem_edit", "problem" to problem, "body" to "Better.")
        val edited = vault.read { it.item(problem) }!!
        assertContains(edited.bodyHtml, "Better.")
        assertEquals(item.solutionHtml, edited.solutionHtml)
        write(problem)
        ok("wb_problem_mark", "problem" to problem, "verdict" to "wrong", "feedback" to "Line \$2\$.")
        assertContains(vault.read { it.item(problem) }!!.marks.single().feedbackHtml, "<math>")
        assertFalse("<math>" in ok("wb_problem_get", "problem" to problem).all, "the AI only needs the Typst")
    }

    @Test
    fun `items of version 2 get their pages once`() = tools {
        fun old(id: String, body: String) = """{"op":"upsert_item","item":{"id":"$id","note_id":"n1","type":"problem","title":"$id","body":"$body","solution":"S","position":0,"created_at":5,"updated_at":5}}"""
        vault.pushJson(old("good", "Show."), old("broken", "\$"), """{"op":"add_mark","mark":{"id":"m","problem_id":"good","verdict":"wrong","feedback":"Line 1","created_at":6}}""")
        val maker = PageMaker(vault.mirror, TypstChecker())
        assertEquals(2, maker.makeMissing(vault.vaultId))
        val good = vault.read { it.item("good") }!!
        assertContains(good.bodyHtml, "Show.")
        assertContains(good.marks.single().feedbackHtml, "Line 1")
        assertEquals("" to true, vault.read { it.item("broken") }!!.let { it.bodyHtml to it.solutionHtml.isNotEmpty() })
        assertEquals(0, maker.makeMissing(vault.vaultId))
        assertEquals(0, PageMaker(vault.mirror, TypstChecker("/no/such/typst")).makeMissing(vault.vaultId))
        assertEquals(good, vault.read { it.item("good") })
    }

    @Test
    fun `explanations`() = tools {
        val id = ok("wb_explanation_add", "notebook" to "nb", "title" to "Eigenvalues", "body" to "Recall \$A v = lambda v\$.", "source" to "abbott", "source_page" to 2).id
        ok("wb_explanation_edit", "explanation" to id, "body" to "Recall *it*.")
        val got = ok("wb_explanation_get", "explanation" to "eigenvalues")
        assertEquals("Recall *it*.", got.json.text("body"))
        assertEquals(1, got.images)
        assertNull(got.json["typst_warnings"])
        assertContains(ok("wb_get_notebook", "notebook" to "nb").all, id)
        ok("wb_explanation_delete", "explanation" to id)
        assertContains(fails("wb_explanation_get", "explanation" to id), "There are no explanations")
    }

    @Test
    fun `interactive HTML explanations come with a picture and without boilerplate warnings`() = tools {
        val widget = """
            #html.elem("style", ".btn{background:var(--accent);color:var(--bg);border:0;padding:6px 12px}")
            Explore ${'$'}f(x) = x^2${'$'}:
            #html.elem("button", attrs: (id: "step", class: "btn"))[Step]
            #html.elem("canvas", attrs: (id: "plot", width: "320", height: "180"))[]
            #html.frame(circle(radius: 12pt, stroke: rgb(accent)))
            #html.elem("script", ```js
            let n = 0;
            document.getElementById("step").onclick = () => { n += 1; };
            ```.text)
        """.trimIndent()
        val added = ok("wb_explanation_add", "notebook" to "nb", "title" to "Parabola Explorer", "body" to widget)
        assertEquals(1, added.images)
        assertNull(added.json["typst_warnings"])

        val fetched = ok("wb_explanation_get", "explanation" to added.id)
        assertEquals(widget, fetched.json.text("body"))
        assertEquals(1, fetched.images)
        assertNull(fetched.json["typst_warnings"])

        // Invalid edit is rejected with line number and leaves the saved widget intact.
        val err = fails("wb_explanation_edit", "explanation" to added.id, "body" to "ok\n#html.elem(\"div\", attrs: (id: oops))[]")
        assertContains(err, "Line 2")
        assertEquals(widget, ok("wb_explanation_get", "explanation" to added.id).json.text("body"))

        // Large (~45 KB) interactive explanation is accepted within MAX_LENGTH.
        val largeScript = (1..800).joinToString("\n") { "  moves.push($it); // nim heap transition $it" }
        val largeWidget = "#html.elem(\"div\")[Arena \$G\$]\n#html.elem(\"script\", ```js\nconst moves = [];\n$largeScript\n```.text)"
        assertTrue(largeWidget.length > 35_000)
        val big = ok("wb_explanation_add", "notebook" to "nb", "title" to "Game Arena", "body" to largeWidget)
        assertNull(big.json["typst_warnings"])
    }

    @Test
    fun `a name that fits several is an error that lists them`() = tools {
        val message = fails("wb_item_place", "item" to addToNotebook("nb", "t").id, "note" to "chapter 1")
        for (part in listOf("n1", "n2", "Analysis", "Algebra")) assertContains(message, part)
        val one = addProblem("n1", "Same").id
        val two = addProblem("n2", "Same").id
        val problems = fails("wb_problem_get", "problem" to "same")
        assertContains(problems, one)
        assertContains(problems, two)
        assertContains(fails("wb_render_page", "note" to "Chapter 9"), "There are:")

        vault.push(WbOpPayload.UpsertSource("nb", Source("b".repeat(64), "abbott-solutions.pdf", pageCount = 3)))
        assertContains(fails("wb_get_source", "source" to "abbott"), "abbott-solutions.pdf")
        assertEquals("a".repeat(64), ok("wb_get_source", "source" to "abbott.pdf").json.text("sha256"))
        assertEquals("b".repeat(64), ok("wb_get_source", "source" to "b".repeat(12)).json.text("sha256"))
    }

    @Test
    fun `a text with an error is not saved`() = tools {
        val message = fails("wb_problem_add", "notebook" to "nb", "title" to "t", "body" to "fine", "solution" to "one\n\$nope\$")
        assertContains(message, "The solution doesn't compile")
        assertContains(message, "Line 2")
        assertEquals(0, sent().size)
        assertEquals(0, ok("wb_problem_list").json["problems"]!!.jsonArray.size)
    }

    @Test
    fun `without typst nothing is saved and it says so`() = tools(TypstChecker("/no/such/typst")) {
        assertContains(fails("wb_problem_add", "notebook" to "nb", "title" to "T", "body" to "B", "solution" to "S"), "no Typst")
        assertEquals(0, sent().size)
    }

    @Test
    fun `at most six pages in one answer, and it says which are left`() = tools {
        val problem = addProblem("n1", "Long").id
        write(problem)
        for (i in 1..7) {
            vault.push(WbOpPayload.UpsertPage("p$i", i, problemId = problem), WbOpPayload.AddStrokes("p$i", listOf(lineStroke("s$i"))))
        }
        vault.push(WbOpPayload.UpsertPage("empty", 8, problemId = problem))
        val work = ok("wb_problem_render", "problem" to problem)
        assertEquals(6, work.images)
        assertEquals("7,8", work.json["not_shown"]!!.jsonArray.single().jsonObject.text("pages"))
        assertEquals(2, ok("wb_problem_render", "problem" to problem, "page" to "7-8").images)
    }

    @Test
    fun `a client that may only read can't write`() = tools {
        val problem = addProblem("n1", "One").id
        write(problem)
        val token = readToken()
        val names = rpc("tools/list", JsonObject(emptyMap()), token)["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject.text("name") }
        assertEquals(READ_TOOLS, names.toSet())
        val before = sent().size
        for ((toolName, args) in listOf(
            "wb_problem_unlock" to buildJsonObject { put("problem", problem) },
            "wb_problem_mark" to buildJsonObject { put("problem", problem); put("verdict", "correct"); put("feedback", "ok") },
            "wb_problem_add" to buildJsonObject { put("notebook", "nb"); put("title", "T"); put("body", "B"); put("solution", "S") },
            "wb_create_note" to buildJsonObject { put("notebook", "nb"); put("name", "N") },
            "wb_create_notebook" to buildJsonObject { put("name", "NB") },
        )) {
            val answer = rpc(
                "tools/call",
                buildJsonObject {
                    put("name", toolName)
                    put("arguments", args)
                },
                token,
            )
            assertTrue("error" in answer || answer["result"]!!.jsonObject.text("isError") == "true", "$toolName: $answer")
        }
        assertEquals(before, sent().size)
        assertFalse(vault.read { it.manifest() }.notebooks.flatMap { it.problems }.single().solutionUnlocked)
        assertContains(call("wb_quiz_context", token = token).all, "can only read")
    }

    /** Set WB_TOOLS_FILE to write the table of all tools there. */
    @Test
    fun `every tool and parameter has a description`() = tools {
        val list = rpc("tools/list", JsonObject(emptyMap()))["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject }
        assertEquals(ALL_TOOLS, list.map { it.text("name") }.toSet())
        val instructions = mcpInstructions(canWrite = true)
        for (part in listOf("--features html", "#html.elem", "#html.frame", "var(--bg)", "wb_item_place")) {
            assertContains(instructions, part)
        }
        val table = StringBuilder("| Tool | Scope | Parameters (`*` = required) | What it does |\n|---|---|---|---|\n")
        for (tool in list) {
            val schema = tool["inputSchema"]!!.jsonObject
            val required = schema["required"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
            val parameters = schema["properties"]?.jsonObject.orEmpty().map { (name, value) ->
                val about = value.jsonObject
                assertTrue(about.text("description").length > 5, "${tool.text("name")}.$name")
                "`$name`${if (name in required) "*" else ""} ${about.text("type")}: ${about.text("description")}" +
                    about["enum"]?.jsonArray?.joinToString(prefix = " [", postfix = "]") { it.jsonPrimitive.content }.orEmpty()
            }
            assertTrue(tool.text("description").length in 20..900, tool.text("name"))
            fun cell(text: String) = text.replace("|", "\\|").replace("\n", " ")
            val scope = if (tool.text("name") in READ_TOOLS) "wb:read" else "wb:sources"
            table.append("| `${tool.text("name")}` | $scope | ${parameters.joinToString("<br>", transform = ::cell).ifEmpty { "none" }} | ${cell(tool.text("description"))} |\n")
        }
        System.getenv("WB_TOOLS_FILE")?.let { File(it).writeText(table.toString()) }
    }
}

private fun JsonObject.text(key: String): String = this[key]?.jsonPrimitive?.content ?: "(no $key)"
