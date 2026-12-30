package com.whiteboard2.desktop.cli

import com.whiteboard2.course.CourseFigure
import com.whiteboard2.course.CourseJson
import com.whiteboard2.course.FigurePage
import com.whiteboard2.desktop.data.DesktopWhiteboardStore
import com.whiteboard2.desktop.sync.InternetSyncClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.encoding.Base64

private const val ENV_URL = "WB2_SERVER_URL"
private const val ENV_TOKEN = "WB2_MCP_TOKEN"

internal val COURSE_USAGE = """
Usage: wb2 course <command>

  commands                                      list the course tools on the server, with their fields
  guide                                         print the guide for making and checking courses

  list
  get <course> [chapter] [kp]
  create --title <text> --level undergrad|graduate|phd [--notebook <id|name>] [--goal <text>] [--book <file|sha256>] [--id <id>]
  put-chapter <course> [chapter] --file <json>  {"id", "title", "order", ...}
  put-kp <course> <chapter> --file <json>       {"id", "title", "steps": [{"id", "kind", "title", "text", "solution"}, ...], ...}
  put-step <course> <chapter> <kp> --file <json>  {"id", "kind", "title", "text", "solution", "after"}
  put-problems <course> <chapter> --file <json> [{"id", "kp_id", "kind", ...}, ...]
  put-figure <course> <chapter> --file <json>   {"id", "caption", "code", "kind", "height"}
  figure <course> <chapter> <id> --out <dir>    write a figure as PNG and HTML, light and dark, to look at it
  delete <course> <chapter> --kp <id> | --step <id> | --problem <id> | --figure <id>
  delete-chapter <course> <chapter>             delete a whole draft chapter. Unpublish it first
  delete-course <course>                        delete a whole draft course. Unpublish its chapters first

  pull <course> [chapter] --out <dir>           write the draft as a folder of Markdown files
  push <dir> [--delete]                         send the changed files back. Deletes only with --delete

  validate <course> <chapter>
  next <course> <chapter> [--limit <n>] [--out <dir>]
  answer <course> <chapter> <item> --file <text> | --text <text>
  confirm <course> <chapter> <item> --agree | --disagree [--note <text>]
  publish <course> <chapter>
  unpublish <course> <chapter>                  take it off the tablet. The draft and the student's notes stay

  work [section] [kp] [--problem <id>] [--cursor <cursor>] [--out <dir>]
  save-check <section> <scope> --file <json>    [{"problem_id", "solved", "slip", "feedback"}, ...]

Files of pull and push:
  <chapter>/chapter.json                        title, order, level, ...
  <chapter>/01-<kp>/kp.json                     title, needs, and the steps in order: ["<step id>", {"problem": "<id>"}, ...]
  <chapter>/01-<kp>/<step id>.md                a page to read, or an example with its solution after '## Solution'
  <chapter>/problems/<problem id>.md            question, '## Solution' and '## Key points'
  <chapter>/figures/<figure id>.svg             a drawn figure, or .html for an interactive one
  <chapter>/figures/<figure id>.md              the height and the caption of the figure

'next' and 'work' save their images to --out, or to a new temporary folder, and print where.

--file reads a file, and '--file -' or just '-' reads stdin. 'wb2 course commands' shows every field.
Prints the server's JSON. Errors go to stderr with exit code 1.

Environment:
  WB2_MCP_TOKEN    access token of the server's /mcp endpoint
  WB2_SERVER_URL   server address (default: the server paired with 'wb2 sync join')

Example:
  wb2 course put-problems ito-calculus ito --file problems.json && wb2 course validate ito-calculus ito
""".trimIndent()

private class CourseCliException(message: String) : RuntimeException(message)

internal fun fail(message: String): Nothing = throw CourseCliException(message)

/** Runs `wb2 course ...` against the server's `/mcp` endpoint, so the server holds the only copy of the rules. */
internal fun runCourse(
    args: List<String>,
    env: Map<String, String> = System.getenv(),
    rootDir: Path = DesktopWhiteboardStore.DEFAULT_ROOT,
    stdin: InputStream = System.`in`,
    out: PrintStream = System.out,
    err: PrintStream = System.err,
): Int = try {
    if (args.isEmpty()) fail(COURSE_USAGE)
    if (args.any { it == "-h" || it == "--help" } || args[0] == "help") {
        out.println(COURSE_USAGE)
    } else {
        CourseCli(env, rootDir, stdin, out).run(args[0], args.drop(1))
    }
    0
} catch (e: CourseCliException) {
    err.println(e.message)
    1
} catch (e: IOException) {
    err.println("Can't reach the Whiteboard2 server: ${e.message ?: e.javaClass.simpleName}")
    1
}

private class CourseCli(
    private val env: Map<String, String>,
    private val rootDir: Path,
    private val stdin: InputStream,
    private val out: PrintStream,
) {
    private val client: CourseMcpClient by lazy { CourseMcpClient.fromSettings(env, rootDir) }

    fun run(command: String, raw: List<String>) {
        when (command) {
            "commands" -> { CourseArgs(command, raw, 0..0); printCommands() }
            "guide" -> { CourseArgs(command, raw, 0..0); call("course_guide") {} }
            "list" -> { CourseArgs(command, raw, 0..0); call("course_list") {} }
            "get" -> CourseArgs(command, raw, 1..3).let { a ->
                call("course_get") { text("course", a[0]); text("chapter", a[1]); text("kp", a[2]) }
            }
            "create" -> CourseArgs(command, raw, 0..0, setOf("--title", "--level", "--notebook", "--goal", "--book", "--id")).let { a ->
                call("course_create") {
                    text("title", a.required("--title"))
                    text("level", a.required("--level"))
                    text("notebook", a.option("--notebook"))
                    text("goal", a.option("--goal"))
                    text("book_source", a.option("--book"))
                    text("id", a.option("--id"))
                }
            }
            "put-chapter" -> CourseArgs(command, raw, 1..2, FILE).let { a ->
                val fields = readJson(a) as? JsonObject ?: fail("put-chapter needs a JSON object")
                call("course_put_chapter", fields, mapOf("course" to a[0], "id" to a[1]))
            }
            "put-kp" -> CourseArgs(command, raw, 2..2, FILE).let { a ->
                val fields = readJson(a) as? JsonObject ?: fail("put-kp needs a JSON object")
                call("course_put_kp", fields, mapOf("course" to a[0], "chapter" to a[1]))
            }
            "put-step" -> CourseArgs(command, raw, 3..3, FILE).let { a ->
                val fields = readJson(a) as? JsonObject ?: fail("put-step needs a JSON object")
                call("course_put_step", fields, mapOf("course" to a[0], "chapter" to a[1], "kp" to a[2]))
            }
            "pull" -> CourseArgs(command, raw, 1..2, setOf("--out")).let { a ->
                folderSync().pull(a[0]!!, a[1], File(a.required("--out")))
            }
            "push" -> CourseArgs(command, raw, 1..1, flags = setOf("--delete")).let { a ->
                folderSync().push(File(a[0]!!), a.flag("--delete"))
            }
            "put-problems" -> CourseArgs(command, raw, 2..2, FILE).let { a ->
                call("course_put_problems", listOrObject(readJson(a), "problems"), mapOf("course" to a[0], "chapter" to a[1]))
            }
            "put-figure" -> CourseArgs(command, raw, 2..2, FILE).let { a ->
                val fields = readJson(a) as? JsonObject ?: fail("put-figure needs a JSON object")
                call("course_put_figure", fields, mapOf("course" to a[0], "chapter" to a[1]))
            }
            "figure" -> CourseArgs(command, raw, 3..3, setOf("--out")).let(::figure)
            "delete-chapter" -> CourseArgs(command, raw, 2..2).let { a ->
                call("course_delete_chapter") { text("course", a[0]); text("chapter", a[1]) }
            }
            "delete-course" -> CourseArgs(command, raw, 1..1).let { a -> call("course_delete") { text("course", a[0]) } }
            "delete" -> CourseArgs(command, raw, 2..2, setOf("--kp", "--step", "--problem", "--figure")).let { a ->
                call("course_delete_item") {
                    text("course", a[0]); text("chapter", a[1])
                    text("kp", a.option("--kp")); text("step", a.option("--step")); text("problem", a.option("--problem"))
                    text("figure", a.option("--figure"))
                }
            }
            "validate", "publish", "unpublish" -> CourseArgs(command, raw, 2..2).let { a ->
                call("course_$command") { text("course", a[0]); text("chapter", a[1]) }
            }
            "next" -> CourseArgs(command, raw, 2..2, setOf("--limit", "--out")).let { a ->
                val limit = a.option("--limit")?.let { it.toIntOrNull() ?: fail("--limit must be a number") }
                val result = client.callTool(
                    "course_next_unverified",
                    buildJsonObject {
                        text("course", a[0]); text("chapter", a[1])
                        if (limit != null) put("limit", limit)
                    },
                )
                out.println(textOf(result))
                saveImages(result, outDir(a, "wb2-next-")) { it["images"]!!.jsonArray }
            }
            "answer" -> CourseArgs(command, raw, 3..3, FILE + "--text").let { a ->
                val answer = a.option("--text") ?: readInput(a)
                call("course_submit_answer") {
                    text("course", a[0]); text("chapter", a[1]); text("item", a[2]); text("answer", answer)
                }
            }
            "confirm" -> CourseArgs(command, raw, 3..3, setOf("--note"), setOf("--agree", "--disagree")).let { a ->
                if (a.flag("--agree") == a.flag("--disagree")) fail("Give exactly one of --agree or --disagree")
                call("course_confirm") {
                    text("course", a[0]); text("chapter", a[1]); text("item", a[2])
                    put("agrees", a.flag("--agree"))
                    text("note", a.option("--note"))
                }
            }
            "work" -> CourseArgs(command, raw, 0..2, setOf("--problem", "--cursor", "--out")).let(::work)
            "save-check" -> CourseArgs(command, raw, 2..2, FILE).let { a ->
                call("course_save_check", listOrObject(readJson(a), "results"), mapOf("section" to a[0], "scope" to a[1]))
            }
            else -> fail("Unknown course command: $command\n\n$COURSE_USAGE")
        }
    }

    private fun call(tool: String, build: JsonObjectBuilder.() -> Unit) =
        out.println(textOf(client.callTool(tool, buildJsonObject(build))))

    /** Sends [fields] with the command-line [ids] added. A file made for another item is refused. */
    private fun call(tool: String, fields: JsonObject, ids: Map<String, String?>) {
        for ((key, value) in ids) {
            val inFile = (fields[key] as? JsonPrimitive)?.contentOrNull ?: continue
            if (value != null && inFile != value) fail("The JSON has $key '$inFile', but the command line says '$value'")
        }
        val merged = fields + ids.mapNotNull { (key, value) -> value?.let { key to JsonPrimitive(it) } }
        out.println(textOf(client.callTool(tool, JsonObject(merged))))
    }

    private fun folderSync() = CourseFolderSync(
        call = { tool, args -> CliJson.parseToJsonElement(textOf(client.callTool(tool, args))).jsonObject },
        out = out,
    )

    private fun printCommands() {
        for (tool in client.listTools()) {
            val name = tool["name"]?.jsonPrimitive?.contentOrNull ?: continue
            if (!name.startsWith("course_")) continue
            val schema = tool["inputSchema"]?.jsonObject
            out.println("$name  ->  ${CLI_NAMES[name]?.let { "wb2 course $it" } ?: "(only through MCP)"}")
            out.println("  ${tool["description"]?.jsonPrimitive?.contentOrNull.orEmpty()}")
            printFields(schema, "  ")
            out.println()
        }
    }

    private fun printFields(schema: JsonObject?, indent: String) {
        val required = (schema?.get("required") as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
        for ((field, value) in (schema?.get("properties") as? JsonObject).orEmpty()) {
            val spec = value.jsonObject
            val items = spec["items"] as? JsonObject
            val type = (spec["enum"] as? JsonArray)?.joinToString("|") { it.jsonPrimitive.content }
                ?: (spec["type"]?.jsonPrimitive?.contentOrNull.orEmpty() + if (items == null) "" else " of ${items["type"]?.jsonPrimitive?.contentOrNull}")
            val need = if (field in required) "" else ", optional"
            out.println("$indent$field ($type$need): ${spec["description"]?.jsonPrimitive?.contentOrNull.orEmpty()}")
            if (items?.get("properties") != null) printFields(items, "$indent  ")
        }
    }

    private fun work(a: CourseArgs) {
        val result = client.callTool(
            "course_get_work",
            buildJsonObject {
                text("section", a[0]); text("kp", a[1])
                text("problem", a.option("--problem")); text("cursor", a.option("--cursor"))
            },
        )
        out.println(textOf(result))
        saveImages(result, outDir(a, "wb2-work-")) { payload ->
            val images = payload["images"]!!.jsonObject
            images["returned"]!!.jsonArray + (images["figures"] as? JsonArray).orEmpty()
        }
    }

    /** Writes what is needed to look at a figure: the pictures by the server, and the page that the tablet shows. */
    private fun figure(a: CourseArgs) {
        val id = CourseFolder.checkId(a[2]!!, "figure")
        val dir = File(a.required("--out"))
        val result = client.callTool(
            "course_get_figure",
            buildJsonObject { text("course", a[0]); text("chapter", a[1]); text("figure", id) },
        )
        val payload = CliJson.parseToJsonElement(textOf(result)).jsonObject
        val figure = CourseJson.decodeFromJsonElement(CourseFigure.serializer(), payload)
        out.println(JsonObject(payload - "code")) // It is in the files.
        saveImages(result, lazy { dir }) { it["images"]!!.jsonArray }
        dir.mkdirs()
        for ((theme, colors) in listOf("light" to FigurePage.LIGHT, "dark" to FigurePage.DARK)) {
            val file = File(dir, "$id-$theme.html")
            file.writeText(FigurePage.document(figure, colors))
            out.println("figure $id, $theme page: ${file.absolutePath}")
        }
    }

    private fun outDir(a: CourseArgs, prefix: String): Lazy<File> =
        lazy { a.option("--out")?.let(::File) ?: Files.createTempDirectory(prefix).toFile() }

    /** Saves the images of [result]. [entries] finds what each one is in its JSON, in the same order. */
    private fun saveImages(result: JsonObject, dir: Lazy<File>, entries: (JsonObject) -> List<JsonElement>) {
        val images = result["content"]!!.jsonArray.map { it.jsonObject }.filter { it["type"]?.jsonPrimitive?.contentOrNull == "image" }
        if (images.isEmpty()) return
        val about = entries(CliJson.parseToJsonElement(textOf(result)).jsonObject).map { it.jsonObject }
        images.zip(about).forEach { (image, entry) ->
            fun field(name: String) = entry[name]?.jsonPrimitive?.contentOrNull.orEmpty()
            val (name, label) = if ("figure" in entry) {
                "${field("figure")}-${field("theme")}" to "figure ${field("figure")}, ${field("theme")}"
            } else {
                val place = listOf(field("problem"), field("scratch"), field("page"))
                "${place[0]}-s${place[1]}-p${place[2]}" to "problem ${place[0]}, scratch ${place[1]}, page ${place[2]}"
            }
            val file = File(dir.value.apply { mkdirs() }, name.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".png")
            file.writeBytes(Base64.decode(image["data"]!!.jsonPrimitive.content))
            out.println("$label: ${file.absolutePath}")
        }
    }

    private fun readJson(a: CourseArgs): JsonElement = try {
        CliJson.parseToJsonElement(readInput(a))
    } catch (e: IllegalArgumentException) {
        fail("The input isn't valid JSON: ${e.message}")
    }

    private fun readInput(a: CourseArgs): String {
        val source = a.option("--file") ?: fail("wb2 course ${a.command} needs --file <path>, or '-' for stdin")
        if (source == "-") return stdin.readBytes().decodeToString()
        val file = File(source)
        if (!file.isFile) fail("File not found: $source")
        return file.readText()
    }

    private companion object {
        val FILE = setOf("--file")
        val CLI_NAMES = mapOf(
            "course_guide" to "guide",
            "course_list" to "list",
            "course_get" to "get",
            "course_create" to "create",
            "course_put_chapter" to "put-chapter",
            "course_put_kp" to "put-kp",
            "course_put_step" to "put-step",
            "course_put_problems" to "put-problems",
            "course_put_figure" to "put-figure",
            "course_get_figure" to "figure",
            "course_delete_item" to "delete",
            "course_validate" to "validate",
            "course_next_unverified" to "next",
            "course_submit_answer" to "answer",
            "course_confirm" to "confirm",
            "course_publish" to "publish",
            "course_unpublish" to "unpublish",
            "course_delete_chapter" to "delete-chapter",
            "course_delete" to "delete-course",
            "course_get_work" to "work",
            "course_save_check" to "save-check",
        )
    }
}

/** Lets a file hold only the list, or an object with the list and other fields in it. */
private fun listOrObject(input: JsonElement, key: String): JsonObject = when (input) {
    is JsonObject -> input
    is JsonArray -> JsonObject(mapOf(key to input))
    else -> fail("The JSON must be a list, or an object with '$key'")
}

private fun JsonObjectBuilder.text(key: String, value: String?) {
    if (value != null) put(key, value)
}

private fun textOf(result: JsonObject): String = result["content"]?.jsonArray?.firstOrNull()
    ?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()

/** Positional arguments and options of one command. A lone `-` means `--file -`. */
private class CourseArgs(
    val command: String,
    raw: List<String>,
    count: IntRange,
    valueOptions: Set<String> = emptySet(),
    flags: Set<String> = emptySet(),
) {
    private val positional = ArrayList<String>()
    private val options = HashMap<String, String>()

    init {
        var i = 0
        while (i < raw.size) {
            val arg = raw[i++]
            when {
                arg == "-" && "--file" in valueOptions -> options["--file"] = "-"
                arg in valueOptions -> options[arg] = raw.getOrNull(i++) ?: fail("Missing value for $arg")
                arg in flags -> options[arg] = ""
                arg.startsWith("-") -> fail("Unknown option for 'wb2 course $command': $arg\n\n$COURSE_USAGE")
                else -> positional += arg
            }
        }
        if (positional.size !in count) {
            fail("Wrong number of arguments for 'wb2 course $command'\n\n$COURSE_USAGE")
        }
    }

    operator fun get(index: Int): String? = positional.getOrNull(index)

    fun option(name: String): String? = options[name]

    fun flag(name: String): Boolean = name in options

    fun required(name: String): String = option(name) ?: fail("Missing $name")
}

private val CliJson = Json { ignoreUnknownKeys = true }

/** JSON-RPC over the server's stateless `/mcp` endpoint, which needs no initialize step. */
private class CourseMcpClient(private val endpoint: URI, private val token: String) {
    // Never follows redirects, so the token only goes to the configured address.
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    fun listTools(): List<JsonObject> =
        request("tools/list", JsonObject(emptyMap()))["tools"]!!.jsonArray.map { it.jsonObject }

    fun callTool(name: String, arguments: JsonObject): JsonObject {
        val result = request("tools/call", buildJsonObject { put("name", name); put("arguments", arguments) })
        if (result["isError"]?.jsonPrimitive?.booleanOrNull == true) fail(textOf(result))
        return result
    }

    private fun request(method: String, params: JsonObject): JsonObject {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", method)
            put("params", params)
        }.toString()
        val request = HttpRequest.newBuilder(endpoint)
            .timeout(Duration.ofSeconds(120))
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json, text/event-stream")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        when (response.statusCode()) {
            in 200..299 -> Unit
            401, 403 -> fail("$endpoint refused $ENV_TOKEN. Check that it is the server's current MCP token.")
            else -> fail("$endpoint answered HTTP ${response.statusCode()}: ${response.body().take(300)}")
        }
        val reply = try {
            CliJson.parseToJsonElement(response.body()).jsonObject
        } catch (_: IllegalArgumentException) {
            fail("$endpoint didn't answer like a Whiteboard2 MCP server")
        }
        reply["error"]?.let { error ->
            fail("Server error: ${(error as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull ?: error}")
        }
        return reply["result"]?.jsonObject ?: fail("$endpoint sent an empty answer")
    }

    companion object {
        fun fromSettings(env: Map<String, String>, rootDir: Path): CourseMcpClient {
            val url = env[ENV_URL]?.takeIf { it.isNotBlank() } ?: InternetSyncClient.loadConfig(rootDir)?.serverOrigin
            val token = env[ENV_TOKEN]?.trim()?.takeIf { it.isNotEmpty() }
            if (url == null || token == null) {
                fail(
                    buildString {
                        append("wb2 course needs the Whiteboard2 server. Missing:")
                        if (url == null) append("\n  $ENV_URL    server address, such as https://wb.example.com (or pair with 'wb2 sync join')")
                        if (token == null) {
                            append("\n  $ENV_TOKEN     access token of the server's /mcp endpoint: the value of WB2_MCP_PAT on the server.")
                            append("\n                    The pairing made by 'wb2 sync join' isn't accepted there.")
                        }
                    },
                )
            }
            val uri = runCatching { URI(url.trim().trimEnd('/').removeSuffix("/mcp") + "/mcp") }.getOrNull()
            if (uri == null || uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) {
                fail("$ENV_URL isn't a valid http(s) address: $url")
            }
            if (token.any { it <= ' ' || it > '~' }) fail("$ENV_TOKEN has characters that a token can't have")
            return CourseMcpClient(uri, token)
        }
    }
}
