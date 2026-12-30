package com.whiteboard2.desktop.cli

import com.whiteboard2.model.NoteTag
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import com.whiteboard2.server.configureWb2Server
import com.whiteboard2.server.course.CourseStore
import com.whiteboard2.server.mcp.Wb2McpServer
import com.whiteboard2.server.oauth.OAuth2Server
import com.whiteboard2.server.render.Wb2Renderer
import com.whiteboard2.server.source.SourceInspector
import com.whiteboard2.server.sync.ServerConfig
import com.whiteboard2.server.sync.SyncService
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.synccore.VaultOpRecord
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val TOKEN = "cli-test-token"

class CourseCliTest {
    @TempDir
    lateinit var dir: File
    private lateinit var service: SyncService
    private var url = ""
    private var stop: () -> Unit = {}

    private class Run(val code: Int, val out: String, val err: String)

    @BeforeEach
    fun startServer() {
        System.setProperty("java.awt.headless", "true")
        val dataDir = File(dir, "server").apply { mkdirs() }
        val config = ServerConfig("127.0.0.1", 0, dataDir, "http://127.0.0.1", TOKEN, "pass", "fedcba9876543210fedcba9876543210")
        service = SyncService.open(config)
        val oauth = OAuth2Server(dataDir, config.publicOrigin, "pass", TOKEN, config.hmacSecret)
        val mcp = Wb2McpServer(
            service.mirrorAccess, Wb2Renderer(service.mirrorAccess, config.cacheDir), SourceInspector(config.cacheDir), oauth,
            courseStore = CourseStore(config.coursesDir),
        )
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { configureWb2Server(service, oauth, mcp) }.start()
        url = "http://127.0.0.1:${runBlocking { server.engine.resolvedConnectors().first().port }}"
        stop = {
            server.stop(0, 1000)
            mcp.close()
            oauth.close()
            service.close()
        }
    }

    @AfterEach
    fun stopServer() = stop()

    private fun run(
        vararg args: String,
        stdin: String = "",
        env: Map<String, String> = mapOf("WB2_SERVER_URL" to url, "WB2_MCP_TOKEN" to TOKEN),
    ): Run {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = runCourse(
            args.toList(), env, File(dir, "home").toPath(), stdin.byteInputStream(), PrintStream(out), PrintStream(err),
        )
        return Run(code, out.toString(), err.toString())
    }

    private fun ok(vararg args: String, stdin: String = "") =
        run(*args, stdin = stdin).also { assertEquals(0, it.code, "${args.toList()}: ${it.err}") }

    private fun json(raw: String) = Json.parseToJsonElement(raw.lineSequence().first()).jsonObject

    @Test
    fun `missing or wrong credentials give a clear message and never the token`() {
        val missing = run("list", env = emptyMap())
        assertEquals(1, missing.code)
        assertTrue("WB2_SERVER_URL" in missing.err && "WB2_MCP_TOKEN" in missing.err)
        assertEquals("", missing.out)

        val wrong = run("list", env = mapOf("WB2_SERVER_URL" to url, "WB2_MCP_TOKEN" to "wrong-token"))
        assertEquals(1, wrong.code)
        assertTrue("refused" in wrong.err)
        assertFalse("wrong-token" in wrong.err)

        val offline = run("list", env = mapOf("WB2_SERVER_URL" to "http://127.0.0.1:1", "WB2_MCP_TOKEN" to TOKEN))
        assertEquals(1, offline.code)
        assertTrue("Can't reach" in offline.err)
        assertEquals(1, run("list", env = mapOf("WB2_SERVER_URL" to "file:///etc/passwd", "WB2_MCP_TOKEN" to TOKEN)).code)
    }

    @Test
    fun `help needs no server and bad usage fails`() {
        assertTrue("put-problems" in run("--help", env = emptyMap()).out)
        assertEquals(1, run("nonsense").code)
        assertEquals(1, run("validate", "only-course").code)
        assertEquals(1, run("list", "--token", "x").code)
        assertEquals(1, run("confirm", "a", "b", "c").code)
    }

    @Test
    fun `commands come from the server`() {
        val commands = ok("commands").out
        assertTrue("course_put_problems  ->  wb2 course put-problems" in commands)
        assertTrue("key_points" in commands)
        assertTrue("undergrad|graduate|phd" in commands)
        assertFalse("wb_context" in commands)
        assertFalse("(only through MCP)" in commands, "every course tool needs a command")
        assertTrue(ok("guide").out.isNotBlank())
    }

    @Test
    fun `a chapter goes from draft to a saved check`() {
        ok("create", "--title", "SDE", "--level", "graduate", "--goal", "Learn this book")
        ok("put-chapter", "sde", "ito", "-", stdin = """{"title":"Ito","order":0}""")
        ok(
            "put-kp", "sde", "ito", "--file", "-",
            stdin = """{"id":"k","title":"K","steps":[{"id":"r1","kind":"read","title":"R","text":"E"}]}""",
        )
        ok(
            "put-step", "sde", "ito", "k", "-",
            stdin = """{"id":"e1","kind":"example","title":"X","text":"Q","solution":"S"}""",
        )
        val specs = listOf("a:do:kp", "b:why:kp", "c:break:kp", "q1:do:quiz", "q2:why:quiz", "q3:prove:quiz")
        val problems = File(dir, "problems.json").apply {
            writeText(
                specs.joinToString(",", "[", "]") {
                    val (id, kind, use) = it.split(":")
                    """{"id":"$id","kp_id":"k","kind":"$kind","use":"$use","difficulty":"hard","question":"Q $id","solution":"SECRET $id","key_points":["x"]}"""
                },
            )
        }
        ok("put-problems", "sde", "ito", "--file", problems.path)
        assertEquals(1, run("put-kp", "sde", "other", "-", stdin = """{"chapter":"ito","id":"k"}""").code)

        val refused = run("publish", "sde", "ito")
        assertEquals(1, refused.code)
        assertEquals("", refused.out)
        assertTrue("example:e1" in refused.err)

        val next = ok("next", "sde", "ito", "--limit", "20")
        assertFalse("SECRET" in next.out)
        for (item in json(next.out)["items"]!!.jsonArray) {
            val id = item.jsonObject["id"]!!.jsonPrimitive.content
            assertTrue("solution" in ok("answer", "sde", "ito", id, "-", stdin = "my\nanswer").out)
            ok("confirm", "sde", "ito", id, "--agree")
        }
        assertTrue("\"valid\":true" in ok("validate", "sde", "ito").out)
        ok("publish", "sde", "ito")
        assertTrue("\"published\":1" in ok("list").out)
        assertTrue("SECRET a" in ok("get", "sde", "ito", "k").out)

        val vault = ServerConfig.DEFAULT_VAULT_ID
        val notebook = service.projector.readManifest(vault).notebooks.single().id
        val stroke = WbStroke("s", "#1a1a2e", 6f, WbTool.PEN, listOf(WbPoint(100f, 100f), WbPoint(300f, 260f)))
        service.projector.applyVaultOps(
            vault, service.projector.getMirrorMeta(vault).writerEpoch,
            listOf(
                WbOpPayload.UpsertSection("note", notebook, "Ito", updatedAt = 1L, tag = NoteTag.CHAPTER, courseRef = "course/sde/ito"),
                WbOpPayload.UpsertPage("note", 0, "p0", problemId = "a", scratch = 1),
                WbOpPayload.AddStrokes("note", "p0", listOf(stroke)),
            ).mapIndexed { i, op ->
                VaultOpRecord(vault, i + 1L, "o$i", "t", 1L, "op", InternetSyncJson.encodeToString(WbOpPayload.serializer(), op), 1L)
            },
        )
        val outDir = File(dir, "work")
        val work = ok("work", "note", "k", "--out", outDir.path)
        val image = File(outDir, "a-s1-p1.png")
        assertTrue(image.absolutePath in work.out)
        assertTrue(image.length() > 100)

        assertEquals(1, run("save-check", "note", "k", "-", stdin = """[{"problem_id":"a","solved":true,"feedback":""}]""").code)
        val results = listOf("a" to true, "b" to true, "c" to false)
            .joinToString(",", "[", "]") { (id, solved) -> """{"problem_id":"$id","solved":$solved,"feedback":"f"}""" }
        assertTrue("\"passed\":true" in ok("save-check", "note", "k", "-", stdin = results).out)
        assertEquals("1", json(ok("delete", "sde", "ito", "--problem", "q1").out)["deleted_problems"]!!.jsonPrimitive.content)
    }

    private fun files(root: File) = root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to it.readText() }

    private fun makeTrickyChapter() {
        ok("create", "--title", "SDE", "--level", "graduate")
        ok("put-chapter", "sde", "ito", "-", stdin = """{"title":"Itô: \"calculus\"","order":3,"book_pages":"55-80"}""")
        val steps = """[
            {"id":"r1","kind":"read","title":"Why: \"x\" \\alpha","text":"\n---\n# A\n\n## Solution\n${'$'}\\frac{1}{2}${'$'}\n\n"},
            {"id":"e1","kind":"example","title":"T","text":"Q\n## Solution\n\\## Solution\n","solution":"\nS\n\n## Key points\n"},
            {"id":"b","kind":"problem"},
            {"id":"r2","kind":"read","title":"T2","text":"x"}]"""
        ok("put-kp", "sde", "ito", "-", stdin = """{"id":"k2","title":"K2","needs":["k1"],"steps":$steps}""")
        ok("put-kp", "sde", "ito", "-", stdin = """{"id":"k1","title":"K1","order":0,"steps":[]}""")
        ok(
            "put-problems", "sde", "ito", "-",
            stdin = """[
            {"id":"z","kp_id":"k2","kind":"do","use":"quiz","difficulty":"easy","question":"Q","solution":"S","key_points":[]},
            {"id":"b","kp_id":"k2","kind":"why","use":"kp","difficulty":"hard","question":"Q\n\n## Key points\n- no","solution":"S\n",
             "key_points":["one\n\ntwo\n","- ${'$'}\\beta${'$'}",""],"origin":"Ex. 4.2, p. 61"}]""",
        )
    }

    @Test
    fun `pull then push changes nothing, and an edited page is sent`() {
        makeTrickyChapter()
        val before = ok("get", "sde", "ito").out
        val out = File(dir, "pulled")
        ok("pull", "sde", "--out", out.path)
        assertEquals(
            setOf(
                "ito/chapter.json", "ito/01-k1/kp.json", "ito/02-k2/kp.json", "ito/02-k2/r1.md", "ito/02-k2/e1.md",
                "ito/02-k2/r2.md", "ito/problems/z.md", "ito/problems/b.md",
            ),
            files(out).keys,
        )
        assertEquals("ito: no changes\n", ok("push", out.path).out)
        assertEquals(before, ok("get", "sde", "ito").out)
        assertEquals(1, run("pull", "sde", "--out", out.path).code, "a pull never overwrites files")

        // Edit a page, add one, and swap the two kps.
        File(out, "ito/02-k2/r2.md").writeText("---\nkind: read\ntitle: Plain title\n---\nNew text\n")
        File(out, "ito/02-k2/e2.md").writeText("---\nkind: example\ntitle: E2\n---\n\nTry it\n## Solution\nDone\n")
        File(out, "ito/02-k2/kp.json").apply { writeText(readText().replace("\"r2\"", "\"r2\", \"e2\"")) }
        File(out, "ito/02-k2").renameTo(File(out, "ito/00-k2"))
        val pushed = ok("push", File(out, "ito").path).out
        assertTrue("updated kp k2" in pushed, pushed)
        assertFalse("problem" in pushed, pushed)
        assertEquals("ito: no changes\n", ok("push", out.path).out)
        val again = File(dir, "again")
        ok("pull", "sde", "ito", "--out", again.path)
        val pulled = files(again)
        assertTrue("title: \"Plain title\"\n---\n\nNew text\n" in pulled.getValue("ito/01-k2/r2.md"))
        assertTrue(pulled.getValue("ito/01-k2/e2.md").endsWith("Try it\n\n## Solution\n\nDone\n"))
        assertTrue("ito/02-k1/kp.json" in pulled)
    }

    @Test
    fun `push creates a chapter from files and deletes only when told`() {
        makeTrickyChapter()
        val out = File(dir, "pulled")
        ok("pull", "sde", "--out", out.path)
        val original = ok("get", "sde", "ito").out

        // The same files under a new course make the same chapter.
        ok("create", "--title", "Copy", "--level", "graduate")
        val chapterFile = File(out, "ito/chapter.json")
        val chapterText = chapterFile.readText()
        chapterFile.writeText(chapterText.replace("\"sde\"", "\"copy\""))
        assertTrue("created the chapter" in ok("push", out.path).out)
        fun chapterOf(raw: String) = json(raw)["chapter"]!!.toString()
        assertEquals(chapterOf(original).replace("\"sde\"", "\"copy\""), chapterOf(ok("get", "copy", "ito").out))
        chapterFile.writeText(chapterText)

        File(out, "ito/problems/z.md").delete()
        File(out, "ito/02-k2/r2.md").delete()
        File(out, "ito/02-k2/kp.json").apply { writeText(readText().replace(Regex(",\\s*\"r2\""), "")) }
        File(out, "ito/01-k1").deleteRecursively()
        val refused = run("push", out.path)
        assertEquals(1, refused.code)
        assertTrue(listOf("kp k1", "step r2", "problem z").all { it in refused.err }, refused.err)
        assertEquals(original, ok("get", "sde", "ito").out, "nothing may be sent")
        val deleted = ok("push", out.path, "--delete").out
        assertTrue(listOf("deleted kp k1", "deleted step r2", "deleted problem z").all { it in deleted }, deleted)
        assertEquals("ito: no changes\n", ok("push", out.path).out)
    }

    private fun figureJson(id: String, code: String, extra: String = "") =
        """{"id":"$id","caption":"\\n---\\nNotice ${'$'}\\\\alpha${'$'}\\n## Solution","code":${kotlinx.serialization.json.JsonPrimitive(code)}$extra}"""

    @Test
    fun `figures can be written, looked at, pulled and pushed`() {
        makeTrickyChapter()
        val svg = "<svg viewBox=\"0 0 700 300\">\r\n  <text x=\"9\" y=\"50\" fill=\"var(--fg)\">ΔW² &lt; √h</text>\n</svg>"
        val html = "<p>\n</p><script>let x = 1</script>"
        ok("put-figure", "sde", "ito", "-", stdin = figureJson("zeta", svg, ""","height":400"""))
        ok("put-figure", "sde", "ito", "-", stdin = figureJson("alpha", html, ""","kind":"interactive""""))
        assertTrue("viewBox" in run("put-figure", "sde", "ito", "-", stdin = figureJson("bad", "<svg></svg>")).err)

        val look = File(dir, "look")
        val shown = ok("figure", "sde", "ito", "zeta", "--out", look.path).out
        assertEquals(setOf("zeta-light.png", "zeta-dark.png", "zeta-light.html", "zeta-dark.html"), files(look).keys)
        assertTrue(look.listFiles()!!.all { it.absolutePath in shown })
        assertTrue("ΔW²" in File(look, "zeta-dark.html").readText() && "#17181c" in File(look, "zeta-dark.html").readText())
        ok("figure", "sde", "ito", "alpha", "--out", look.path)
        assertFalse(File(look, "alpha-light.png").exists())
        assertTrue(File(look, "alpha-light.html").isFile)
        assertEquals(1, run("figure", "sde", "ito", "../x", "--out", look.path).code)
        val next = File(dir, "next")
        ok("next", "sde", "ito", "--limit", "20", "--out", next.path)
        assertEquals(setOf("zeta-light.png", "zeta-dark.png"), files(next).keys)

        val before = ok("get", "sde", "ito").out
        val out = File(dir, "pulled")
        ok("pull", "sde", "--out", out.path)
        assertEquals(
            setOf("alpha.html", "alpha.md", "zeta.svg", "zeta.md"), File(out, "ito/figures").list()!!.toSet(),
        )
        assertEquals(svg + "\n", File(out, "ito/figures/zeta.svg").readText())
        assertEquals("ito: no changes\n", ok("push", out.path).out)

        // The same files make the same chapter elsewhere.
        ok("create", "--title", "Copy", "--level", "graduate")
        val chapterFile = File(out, "ito/chapter.json")
        val chapterText = chapterFile.readText()
        chapterFile.writeText(chapterText.replace("\"sde\"", "\"copy\""))
        ok("push", out.path)
        assertEquals(
            json(before)["chapter"].toString().replace("\"sde\"", "\"copy\""), json(ok("get", "copy", "ito").out)["chapter"].toString(),
        )
        chapterFile.writeText(chapterText.replace("\"order\": 3", "\"order\": 4"))

        // Changing only the chapter's own fields keeps the figures. Then a changed, a new and a deleted one.
        assertEquals("ito: updated the chapter", ok("push", out.path).out.lines().first())
        assertTrue("zeta" in ok("get", "sde", "ito").out)
        File(out, "ito/figures/zeta.md").apply { writeText(readText().replace("400", "500")) }
        File(out, "ito/figures/new.svg").writeText("<svg viewBox='0 0 7 3'></svg>")
        assertTrue("new.md" in run("push", out.path).err)
        File(out, "ito/figures/new.md").writeText("---\n---\nNew one\n")
        File(out, "ito/figures/alpha.html").delete()
        assertTrue("alpha.md" in run("push", out.path).err)
        File(out, "ito/figures/alpha.md").delete()
        assertTrue("figure alpha" in run("push", out.path).err)
        val pushed = ok("push", out.path, "--delete").out
        assertTrue(listOf("updated figure zeta", "created figure new", "deleted figure alpha").all { it in pushed }, pushed)
        assertEquals("ito: no changes\n", ok("push", out.path).out)
        assertEquals("1", json(ok("delete", "sde", "ito", "--figure", "new").out)["deleted_figures"]!!.jsonPrimitive.content)
    }

    @Test
    fun `whole drafts can be deleted`() {
        makeTrickyChapter()
        assertEquals("false", json(ok("unpublish", "sde", "ito").out)["unpublished"]!!.jsonPrimitive.content)
        assertEquals("true", json(ok("delete-chapter", "sde", "ito").out)["deleted"]!!.jsonPrimitive.content)
        assertEquals(1, run("get", "sde", "ito").code)
        ok("delete-course", "sde")
        assertEquals(1, run("get", "sde").code)
    }

    @Test
    fun `bad ids and broken files are refused before anything happens`() {
        makeTrickyChapter()
        val out = File(dir, "pulled")
        assertEquals(1, run("pull", "sde", "../evil", "--out", out.path).code)
        assertFalse(out.exists())

        // A server that sends a bad id must not get a file outside the folder.
        val evil = """{"course_id":"sde","id":"ito","title":"T","level":"phd","kps":[{"id":"k","title":"K","steps":[{"id":"../../x","kind":"read"}]}]}"""
        val sync = CourseFolderSync(
            call = { _, args ->
                Json.parseToJsonElement(if ("chapter" in args) """{"chapter":$evil}""" else """{"chapters":[{"id":"ito"}]}""").jsonObject
            },
            out = System.out,
        )
        assertTrue(runCatching { sync.pull("sde", null, out) }.isFailure)
        assertFalse(out.exists())

        ok("pull", "sde", "--out", out.path)
        val before = ok("get", "sde", "ito").out
        val stray = File(out, "ito/02-k2/stray.md").apply { writeText("---\nkind: read\n---\n") }
        assertTrue("stray.md" in run("push", out.path).err)
        stray.delete()
        val page = File(out, "ito/02-k2/r2.md")
        page.writeText("no front matter")
        assertTrue("r2.md" in run("push", out.path).err)
        page.delete()
        assertTrue("r2.md" in run("push", out.path).err)
        assertEquals(before, ok("get", "sde", "ito").out)
    }

    @Test
    fun `skill install writes both skills under the given home`(@TempDir home: Path) {
        val files = installSkills(home.toFile())
        assertEquals(
            listOf("whiteboard2", "whiteboard2-course"),
            files.map { it.parentFile.name },
        )
        assertTrue(files.all { it.startsWith(home.toFile()) && it.readText().startsWith("---\nname: ${it.parentFile.name}\n") })
    }
}
