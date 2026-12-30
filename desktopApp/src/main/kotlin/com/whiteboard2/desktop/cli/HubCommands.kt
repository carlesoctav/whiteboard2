package com.whiteboard2.desktop.cli

import com.whiteboard2.desktop.data.DesktopWhiteboardStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.InputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.encoding.Base64

/** Commands of the CLI itself. A hub tool with such a name can't be called from here. */
internal val LOCAL_COMMANDS = setOf("ls", "context", "render", "mcp", "sync", "skill", "help")

private class HubTool(json: JsonObject) {
    val name: String = json["name"]!!.jsonPrimitive.content

    /** `wb_problem_add` is `wb problem add`. */
    val words: List<String> = name.removePrefix("wb_").split("_")
    val command: String get() = "wb ${words.joinToString(" ")}"
    val description: String = json["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
    private val schema = json["inputSchema"] as? JsonObject
    val fields: Map<String, JsonObject> = (schema?.get("properties") as? JsonObject).orEmpty().mapValues { it.value.jsonObject }
    val required: List<String> = (schema?.get("required") as? JsonArray).orEmpty().map { it.jsonPrimitive.content }

    /** The argument that can be given without its name. */
    val mainField: String? get() = required.firstOrNull() ?: fields.keys.firstOrNull()
}

/**
 * Runs `wb <group> <verb> [text] --name value` as the tool `wb_<group>_<verb>` of the server, so the server
 * holds the only copy of the rules. Returns the exit code.
 */
internal fun runHubCommand(
    args: List<String>,
    env: Map<String, String> = System.getenv(),
    rootDir: Path = DesktopWhiteboardStore.DEFAULT_ROOT,
    stdin: InputStream = System.`in`,
    out: PrintStream = System.out,
    err: PrintStream = System.err,
): Int = try {
    val hub = HubClient.fromSettings(env, rootDir)
    val tools = hub.listTools().map(::HubTool).filter { it.words.first() !in LOCAL_COMMANDS }
    if (args.firstOrNull() == "help") {
        help(tools, args.drop(1), out)
    } else {
        val (tool, rest) = findTool(tools, args)
        if (rest.any { it == "-h" || it == "--help" }) describe(tool, out) else call(hub, tool, rest, stdin, out)
    }
    0
} catch (e: CliException) {
    err.println(e.message)
    1
}

/** The tool whose name is the longest start of [args], and the arguments after it. */
private fun findTool(tools: List<HubTool>, args: List<String>): Pair<HubTool, List<String>> {
    val tool = tools.filter { args.take(it.words.size) == it.words }.maxByOrNull { it.words.size }
    if (tool != null) return tool to args.drop(tool.words.size)
    val similar = tools.filter { it.words.first() == args.first() }
    fail(
        "Unknown command: wb ${args.takeWhile { !it.startsWith("-") }.take(3).joinToString(" ")}\n" +
            if (similar.isEmpty()) "See 'wb help'." else similar.joinToString("\n") { "  ${it.command}" },
    )
}

private fun help(tools: List<HubTool>, words: List<String>, out: PrintStream) {
    if (words.isNotEmpty()) {
        val matching = tools.filter { it.words.take(words.size) == words }
        if (matching.isEmpty()) fail("Unknown command: wb ${words.joinToString(" ")}")
        matching.forEach { describe(it, out) }
        return
    }
    out.println("On the server ('wb help <command>' shows the arguments):")
    val width = tools.maxOfOrNull { it.command.length } ?: 0
    for (tool in tools) {
        out.println("  ${tool.command.padEnd(width)}  ${tool.description.lineSequence().first().substringBefore(". ").trimEnd('.')}")
    }
}

private fun describe(tool: HubTool, out: PrintStream) {
    out.println(tool.command + tool.mainField?.let { " [$it]" }.orEmpty())
    out.println("  " + tool.description.replace("\n", "\n  "))
    for ((name, spec) in tool.fields) {
        val type = (spec["enum"] as? JsonArray)?.joinToString("|") { it.jsonPrimitive.content } ?: typeOf(spec)
        val need = if (name in tool.required) "" else ", optional"
        out.println("  --$name ($type$need): ${spec["description"]?.jsonPrimitive?.contentOrNull.orEmpty()}")
    }
    out.println()
}

private fun call(hub: HubClient, tool: HubTool, args: List<String>, stdin: InputStream, out: PrintStream) {
    var imageDir: File? = null
    val arguments = LinkedHashMap<String, JsonElement>()
    fun set(name: String, value: JsonElement) {
        if (arguments.put(name, value) != null) fail("--$name is given twice")
    }

    var i = 0
    while (i < args.size) {
        val arg = args[i++]
        if (!arg.startsWith("--")) {
            val field = tool.mainField ?: fail("${tool.command} has no arguments")
            set(field, parse(field, tool.fields.getValue(field), arg, stdin))
            continue
        }
        val name = arg.removePrefix("--").substringBefore("=").replace('-', '_')
        val inline = if ("=" in arg) arg.substringAfter("=") else null
        if (name == "out" && name !in tool.fields) {
            imageDir = File(inline ?: args.getOrNull(i++) ?: fail("Missing value for --out"))
            continue
        }
        val spec = tool.fields[name]
            ?: fail("${tool.command} has no --$name. It has: ${tool.fields.keys.joinToString(" ") { "--$it" }.ifEmpty { "no arguments" }}")
        val isSwitch = typeOf(spec) == "boolean" && inline == null && args.getOrNull(i)?.toBooleanStrictOrNull() == null
        val value = if (isSwitch) "true" else inline ?: args.getOrNull(i++) ?: fail("Missing value for --$name")
        set(name, parse(name, spec, value, stdin))
    }

    val result = hub.callTool(tool.name, JsonObject(arguments))
    if (result["isError"]?.jsonPrimitive?.booleanOrNull == true) fail(texts(result).ifBlank { "The server refused ${tool.command}" })
    printResult(tool, result, imageDir, out)
}

private fun typeOf(spec: JsonObject): String = (spec["type"] as? JsonPrimitive)?.contentOrNull ?: "string"

private fun parse(name: String, spec: JsonObject, raw: String, stdin: InputStream): JsonElement {
    val text = when {
        raw == "-" -> stdin.readBytes().decodeToString()
        raw.startsWith("@@") -> raw.drop(1)
        raw.startsWith("@") -> File(raw.drop(1)).let { if (it.isFile) it.readText() else fail("File not found: ${it.path}") }
        else -> raw
    }
    return when (val type = typeOf(spec)) {
        "string" -> JsonPrimitive(text)
        "integer" -> JsonPrimitive(text.trim().toLongOrNull() ?: fail("--$name must be a whole number, not '$text'"))
        "number" -> JsonPrimitive(text.trim().toDoubleOrNull()?.takeIf { it.isFinite() } ?: fail("--$name must be a number, not '$text'"))
        "boolean" -> JsonPrimitive(text.trim().toBooleanStrictOrNull() ?: fail("--$name must be true or false, not '$text'"))
        else -> try {
            Json.parseToJsonElement(text)
        } catch (e: IllegalArgumentException) {
            fail("--$name must be JSON ($type): ${e.message}")
        }
    }
}

private fun contentOf(result: JsonObject): List<JsonObject> = result["content"]?.jsonArray.orEmpty().map { it.jsonObject }

private fun texts(result: JsonObject): String =
    contentOf(result).mapNotNull { it["text"]?.jsonPrimitive?.contentOrNull }.joinToString("\n")

/** Prints the texts, and in place of each picture the path of the file that it is saved in. */
private fun printResult(tool: HubTool, result: JsonObject, imageDir: File?, out: PrintStream) {
    val dir by lazy { imageDir?.apply { mkdirs() } ?: Files.createTempDirectory("wb-${tool.words.joinToString("-")}-").toFile() }
    var count = 0
    for (block in contentOf(result)) {
        val data = block["data"]?.jsonPrimitive?.contentOrNull
        if (data == null) {
            block["text"]?.jsonPrimitive?.contentOrNull?.let(out::println)
            continue
        }
        val extension = when (block["mimeType"]?.jsonPrimitive?.contentOrNull) {
            "image/jpeg" -> "jpg"
            "image/webp" -> "webp"
            else -> "png"
        }
        val file = File(dir, "${tool.words.joinToString("-")}-${++count}.$extension")
        file.writeBytes(Base64.decode(data))
        out.println(file.absolutePath)
    }
}
