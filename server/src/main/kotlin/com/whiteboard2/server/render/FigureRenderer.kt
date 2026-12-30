package com.whiteboard2.server.render

import com.github.weisj.jsvg.parser.DocumentLimits
import com.github.weisj.jsvg.parser.LoaderContext
import com.github.weisj.jsvg.parser.SVGLoader
import com.github.weisj.jsvg.parser.resources.ResourcePolicy
import com.github.weisj.jsvg.renderer.PlatformSupport
import com.github.weisj.jsvg.view.ViewBox
import com.whiteboard2.course.CourseFigure
import com.whiteboard2.course.FigureKind
import com.whiteboard2.course.FigurePage
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.awt.image.ImageObserver
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.util.IdentityHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.imageio.ImageIO
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import kotlin.math.abs

/** [light] and [dark] are PNGs, or null when there is no picture. */
class FigurePicture(
    val light: ByteArray?,
    val dark: ByteArray?,
    /** What the picture doesn't show the way a browser would. Empty when it can be trusted. */
    val problems: List<String>,
)

/**
 * Draws a `drawn` figure the way the tablet shows it, without a browser. The code is untrusted:
 * nothing outside it is loaded, the size is fixed and a picture that takes too long is given up.
 */
object FigureRenderer {
    /** Width of a page on the tablet, in CSS pixels. */
    private const val PAGE_WIDTH = 720
    private const val SCALE = 1.5
    private const val TIME_LIMIT_SECONDS = 10L
    private const val MAX_ELEMENTS = 5_000

    /** Drawing can't be stopped from outside, so one that hangs keeps its thread. Two are enough to go on. */
    private val pool = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, LinkedBlockingQueue(32)) { task ->
        Thread(task, "wb2-figure").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }.apply { allowCoreThreadTimeOut(true) }

    fun draw(figure: CourseFigure): FigurePicture {
        if (figure.kind != FigureKind.DRAWN) return failed("the server can't run an interactive figure")
        val task = try {
            pool.submit<FigurePicture> { drawBoth(figure) }
        } catch (_: RejectedExecutionException) {
            return failed("the server is busy drawing other figures, try again")
        }
        return try {
            task.get(TIME_LIMIT_SECONDS, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            task.cancel(true)
            failed("drawing took more than $TIME_LIMIT_SECONDS seconds")
        } catch (e: ExecutionException) {
            failed("the server can't draw it: ${e.cause?.message?.lineSequence()?.first()?.take(200) ?: e.cause?.javaClass?.simpleName}")
        }
    }

    private fun failed(reason: String) = FigurePicture(null, null, listOf(reason))

    private fun drawBoth(figure: CourseFigure): FigurePicture {
        val document = try {
            parse(figure.code)
        } catch (e: SAXException) {
            return failed("the code isn't well-formed XML: ${e.message}")
        }
        val root = document.documentElement
        val problems = SvgSupport.problems(root).toMutableList()
        SvgSupport.tooSlow(root)?.let { return failed(it) }
        if (SvgSupport.drawnElements(root) > MAX_ELEMENTS) {
            return failed("it draws more than $MAX_ELEMENTS elements, or an element that shows itself")
        }
        val font = FigureFonts.choose(root.textContent)
        if (font.missing.isNotEmpty()) problems += "the server has no font for: ${font.missing}"
        prepare(root, font.family)
        val code = serialize(document)
        return FigurePicture(paint(code, figure.height, FigurePage.LIGHT), paint(code, figure.height, FigurePage.DARK), problems)
    }

    private fun parse(code: String): Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isExpandEntityReferences = false
        }
        val builder = factory.newDocumentBuilder().apply { setErrorHandler(null) }
        return builder.parse(InputSource(StringReader(code.trim())))
    }

    /** Applies what the page around the figure does: full width, its text color and its font. */
    private fun prepare(root: Element, family: String) {
        root.removeAttribute("width")
        root.removeAttribute("height")
        root.setAttribute("xmlns", "http://www.w3.org/2000/svg")
        root.setAttribute("xmlns:xlink", "http://www.w3.org/1999/xlink")
        if (!root.hasAttribute("color")) root.setAttribute("color", "var(--fg)")
        if (!root.hasAttribute("font-size")) root.setAttribute("font-size", "16")
        if (family == FigureFonts.BUNDLED) {
            for (element in root.elements()) {
                element.removeAttribute("font-family")
                val style = element.getAttribute("style")
                if ("font-family" in style) {
                    element.setAttribute("style", SvgSupport.styleOf(style).filterKeys { it != "font-family" }.entries.joinToString(";") { "${it.key}:${it.value}" })
                }
            }
        }
        if (!root.hasAttribute("font-family")) root.setAttribute("font-family", family)
    }

    private fun serialize(document: Document): String {
        val out = java.io.StringWriter()
        TransformerFactory.newInstance().newTransformer()
            .apply { setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes") }
            .transform(DOMSource(document), StreamResult(out))
        return out.toString()
    }

    private fun paint(code: String, height: Int, colors: Map<String, String>): ByteArray {
        val context = LoaderContext.builder().externalResourcePolicy(ResourcePolicy.DENY_ALL)
            .documentLimits(DocumentLimits(DocumentLimits.DEFAULT_MAX_NESTING_DEPTH, DocumentLimits.DEFAULT_MAX_USE_NESTING_DEPTH, MAX_ELEMENTS))
            .build()
        val svg = SVGLoader().load(ByteArrayInputStream(FigurePage.withColors(code, colors).toByteArray()), null, context)
            ?: throw IllegalStateException("the code isn't a valid SVG")
        val image = BufferedImage((PAGE_WIDTH * SCALE).toInt(), (height * SCALE).toInt(), BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.color = Color.decode(colors.getValue("bg"))
            graphics.fillRect(0, 0, image.width, image.height)
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            graphics.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            graphics.scale(SCALE, SCALE)
            svg.renderWithPlatform(FigureFonts, graphics, ViewBox(0f, 0f, PAGE_WIDTH.toFloat(), height.toFloat()))
        } finally {
            graphics.dispose()
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }
}

/** The system's sans-serif font, or a bundled one on a server whose own fonts lack a character. */
private object FigureFonts : PlatformSupport {
    const val BUNDLED = "wb2-figure-font"

    private val system by lazy { Font(Font.SANS_SERIF, Font.PLAIN, 16) }
    private val bundled: Font by lazy {
        val stream = FigureRenderer::class.java.getResourceAsStream("/fonts/DejaVuSans.ttf")
            ?: throw IllegalStateException("The figure font is missing from this server")
        stream.use { Font.createFont(Font.TRUETYPE_FONT, it) }
    }

    class Choice(val family: String, val missing: String)

    fun choose(text: String): Choice {
        val lackedBySystem = missing(system, text)
        if (lackedBySystem.isEmpty()) return Choice("sans-serif", "")
        val lackedByBundled = missing(bundled, text)
        return if (lackedByBundled.length <= lackedBySystem.length) Choice(BUNDLED, lackedByBundled) else Choice("sans-serif", lackedBySystem)
    }

    private fun missing(font: Font, text: String): String = text.codePoints().toArray().distinct()
        .filter { !Character.isWhitespace(it) && !Character.isISOControl(it) && !font.canDisplay(it) }
        .joinToString("") { String(Character.toChars(it)) }

    override fun customFont(family: String): Font? = if (family == BUNDLED) bundled else null

    override fun fontFamily(): String = Font.SANS_SERIF

    override fun imageObserver(): ImageObserver? = null

    @Deprecated("Not used by the library any more")
    override fun targetSurface(): PlatformSupport.TargetSurface? = null
}

/** What the SVG library draws. Everything else must be reported, because it is skipped without a word. */
private object SvgSupport {
    private val ELEMENTS = (
        "svg g defs desc title metadata symbol use view path line rect circle ellipse polyline polygon " +
            "text tspan textpath marker lineargradient radialgradient stop pattern clippath mask filter " +
            "feblend fecolormatrix fecomponenttransfer fecomposite fediffuselighting fedisplacementmap fedistantlight " +
            "fedropshadow feflood fefunca fefuncb fefuncg fefuncr fegaussianblur femerge femergenode feoffset " +
            "fepointlight fespotlight feturbulence"
        ).split(" ").toSet()

    /** Drawn, or without effect on the picture. */
    private val ATTRIBUTES = (
        "alignment-baseline amplitude azimuth baseFrequency class clip-path clipPathUnits color color-interpolation-filters " +
            "cx cy d diffuseConstant display dominant-baseline dx dy edgeMode elevation exponent fill fill-opacity fill-rule " +
            "filter filterUnits flood-color flood-opacity font-family font-size font-size-adjust font-stretch font-style " +
            "font-weight fr fx fy gradientTransform gradientUnits height href id in in2 intercept k1 k2 k3 k4 " +
            "kernelUnitLength lengthAdjust letter-spacing lighting-color limitingConeAngle marker marker-end marker-mid " +
            "marker-start markerHeight markerUnits markerWidth mask mask-type maskContentUnits maskUnits method mode " +
            "numOctaves offset opacity operator orient overflow paint-order path pathLength patternContentUnits " +
            "patternTransform patternUnits points pointsAtX pointsAtY pointsAtZ preserveAspectRatio primitiveUnits r refX " +
            "refY result rotate rx ry scale seed side slope spacing specularExponent spreadMethod startOffset stdDeviation " +
            "stop-color stop-opacity stroke stroke-dasharray stroke-dashoffset stroke-linecap stroke-linejoin " +
            "stroke-miterlimit stroke-opacity stroke-width style surfaceScale tableValues text-anchor textLength transform " +
            "transform-box transform-origin type values vector-effect viewBox visibility width x x1 x2 xChannelSelector " +
            "xlink:href y y1 y2 yChannelSelector z " +
            "version role focusable tabindex lang xml:lang cursor pointer-events user-select shape-rendering " +
            "text-rendering image-rendering color-rendering color-interpolation"
        ).split(" ").map { it.lowercase() }.toSet()

    /** `url(...)` other than the id of an element, `calc()` and variables are read as no value. */
    private val FUNCTION = Regex("(?i)\\b(calc|min|max|clamp|circle|ellipse|inset|polygon)\\s*\\(")
    private val REFERENCE = Regex("url\\(\\s*[\"']?#([^\"')]+)[\"']?\\s*\\)")
    private const val MAX_OCTAVES = 8
    private const val MAX_NUMBER = 100_000.0
    /** Of the width of the viewBox. */
    private const val MIN_DASH = 0.0005
    private val GEOMETRY = (
        "viewBox d points x y x1 y1 x2 y2 cx cy r rx ry dx dy width height transform patternTransform gradientTransform " +
            "stroke-width stroke-dashoffset stdDeviation markerWidth markerHeight font-size"
        ).split(" ")
    private val SIGNED_NUMBER = Regex("(?i)[-+]?(\\d+\\.?\\d*|\\.\\d+)(e[-+]?\\d+)?")
    private val NUMBER = Regex("[0-9.]+")
    private val VARIABLE = Regex("var\\(\\s*--([^,)\\s]+)")

    fun problems(root: Element): List<String> {
        val elements = HashSet<String>()
        val attributes = HashSet<String>()
        val other = LinkedHashSet<String>()
        val all = root.elements()
        val ids = all.map { it.getAttribute("id") }.toSet()

        fun check(name: String, value: String) {
            val ignored = name == "xmlns" || name.startsWith("xmlns:") || name.startsWith("aria-") || name.startsWith("data-")
            if (ignored) return
            if (name.lowercase() !in ATTRIBUTES) attributes += name
            FUNCTION.find(value)?.let { other += "the server can't draw ${it.groupValues[1]}() in $name" }
            REFERENCE.findAll(value).map { it.groupValues[1] }.filter { it !in ids }.forEach { other += "$name points to '#$it', which doesn't exist" }
            VARIABLE.findAll(value).map { it.groupValues[1] }.filter { it !in FigurePage.LIGHT }.forEach { other += "the server doesn't know var(--$it)" }
            if (name == "href" || name == "xlink:href") {
                if (!value.startsWith("#") || value.drop(1) !in ids) other += "$name points to '${value.take(60)}', which isn't in the figure"
            }
        }
        for (element in all) {
            if (element.tagName.lowercase() !in ELEMENTS) elements += element.tagName
            for (i in 0 until element.attributes.length) {
                val attribute = element.attributes.item(i)
                if (attribute.nodeName == "style") styleOf(attribute.nodeValue).forEach { (name, value) -> if (!name.startsWith("--")) check(name, value) }
                else check(attribute.nodeName, attribute.nodeValue)
            }
        }
        return elements.sorted().map { "the server can't draw <$it>" } +
            attributes.sorted().map { "the server ignores the attribute '$it'" } + other
    }

    /** Sizes that would keep the drawing library busy for ever, such as a line of endless tiny dashes. */
    fun tooSlow(root: Element): String? {
        val width = SIGNED_NUMBER.findAll(root.getAttribute("viewBox")).elementAtOrNull(2)?.value?.toDoubleOrNull() ?: 0.0
        for (element in root.elements()) {
            val values = HashMap<String, String>()
            for (i in 0 until element.attributes.length) element.attributes.item(i).let { values[it.nodeName] = it.nodeValue }
            values += styleOf(element.getAttribute("style"))
            fun numbers(name: String) = SIGNED_NUMBER.findAll(values[name].orEmpty()).mapNotNull { it.value.toDoubleOrNull() }.map(::abs)
            val large = GEOMETRY.firstOrNull { name -> numbers(name).any { it > MAX_NUMBER } }
            if (large != null) return "$large has a number above ${MAX_NUMBER.toInt()}"
            if (numbers("numOctaves").any { it > MAX_OCTAVES }) return "numOctaves is more than $MAX_OCTAVES"
            val dashes = numbers("stroke-dasharray").sum()
            if (dashes > 0 && dashes < width * MIN_DASH) return "stroke-dasharray is too short to be seen"
        }
        return null
    }

    /**
     * How many elements get drawn when every `<use>`, marker, pattern, mask and clip path is followed.
     * A few lines can ask for billions, and drawing can't be stopped. [Long.MAX_VALUE] for a loop.
     */
    fun drawnElements(root: Element): Long {
        val byId = root.elements().filter { it.hasAttribute("id") }.associateBy { it.getAttribute("id") }
        val counts = IdentityHashMap<Element, Long>()

        fun count(element: Element): Long {
            counts[element]?.let { return it }
            counts[element] = Long.MAX_VALUE // Seen again before it is known: a loop.
            var sum = 1L
            fun add(times: Long, target: Element) {
                val inside = count(target)
                sum = if (inside >= (Long.MAX_VALUE - sum) / times) Long.MAX_VALUE else sum + times * inside
            }
            for (i in 0 until element.childNodes.length) (element.childNodes.item(i) as? Element)?.let { add(1, it) }
            for (i in 0 until element.attributes.length) {
                val name = element.attributes.item(i).nodeName
                val value = element.attributes.item(i).nodeValue
                val isMarker = name.startsWith("marker") || (name == "style" && "marker" in value)
                val times = if (isMarker) 1L + NUMBER.findAll(element.getAttribute("d") + " " + element.getAttribute("points")).count() else 1L
                val ids = REFERENCE.findAll(value).map { it.groupValues[1] } +
                    if (name == "href" || name == "xlink:href") sequenceOf(value.removePrefix("#")) else emptySequence()
                ids.mapNotNull(byId::get).forEach { add(times, it) }
            }
            counts[element] = sum
            return sum
        }
        return count(root)
    }

    fun styleOf(style: String): Map<String, String> = style.split(';').filter { ':' in it }
        .associate { it.substringBefore(':').trim() to it.substringAfter(':').trim() }
}

private fun Element.elements(): List<Element> {
    val inside = getElementsByTagName("*")
    return listOf(this) + (0 until inside.length).map { inside.item(it) as Element }
}
