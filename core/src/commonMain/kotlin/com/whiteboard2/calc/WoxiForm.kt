package com.whiteboard2.calc

/** One argument of a function. A range such as `{x, xmin, xmax}` or a rule such as `x -> a` has several [names]. */
data class WoxiParam(val names: List<String>, val open: String = "", val separator: String = "", val close: String = "") {
    fun write(value: (String) -> String): String = names.joinToString(separator, open, close) { value(it) }

    /** Where the value of each name is in the argument [arg], or null if the argument has another shape. */
    fun valuesIn(text: String, arg: TextSpan): List<TextSpan>? {
        if (separator.isEmpty()) return listOf(arg)
        if (open.isNotEmpty() && (arg.end - arg.start < 2 || text[arg.start] != '{' || text[arg.end - 1] != '}')) return null
        return splitTopLevel(text, arg.start + open.length, arg.end - close.length, separator.trim())
            .takeIf { it.size == names.size }
    }

    companion object {
        fun parse(text: String): WoxiParam {
            val isList = text.startsWith("{") && text.endsWith("}")
            val rule = splitTopLevel(text, 0, text.length, "->")
            val parts = when {
                isList -> splitTopLevel(text, 1, text.length - 1)
                rule.size == 2 -> rule
                else -> return WoxiParam(listOf(text))
            }
            val names = parts.map { text.substring(it.start, it.end) }.filter { it != "…" }
            return if (isList) WoxiParam(names, "{", ", ", "}") else WoxiParam(names, separator = " -> ")
        }
    }
}

/** A named place in a call, and where its value is. Null if the call does not have that argument yet. */
data class WoxiSlot(val name: String, val value: TextSpan?)

/** One way to call a function, such as `Integrate[f, {x, xmin, xmax}]`. */
data class WoxiForm(val params: List<WoxiParam>) {
    /** For the button that chooses this form. */
    val label: String get() = params.joinToString(", ") { param -> param.write { it } }

    fun template(name: String): String = if (params.isEmpty()) name else write(name) { EMPTY_BOX.toString() }

    private fun write(name: String, value: (String) -> String): String =
        params.joinToString(", ", "$name[", "]") { it.write(value) }

    fun slots(text: String, call: WoxiCall): List<WoxiSlot> {
        val args = positionalArgs(text, call)
        return params.flatMapIndexed { i, param ->
            val values = args.getOrNull(i)?.let { param.valuesIn(text, it) }
            param.names.mapIndexed { n, name -> WoxiSlot(name, values?.get(n)) }
        }
    }

    /** How well the arguments of [call] match this form, or null if they do not. */
    private fun score(text: String, call: WoxiCall): Int? {
        val args = positionalArgs(text, call)
        if (args.size > params.size) return null
        var score = -(params.size - args.size)
        args.forEachIndexed { i, arg ->
            val param = params[i]
            if (param.valuesIn(text, arg) == null) return null
            val looksLikeAnotherShape = param.separator.isEmpty() && !arg.isEmpty && text[arg.start] == '{'
            score += if (looksLikeAnotherShape) 1 else 2
        }
        return score
    }

    private fun positionalArgs(text: String, call: WoxiCall): List<TextSpan> =
        call.args.filterIndexed { i, arg -> params.getOrNull(i)?.separator == " -> " || optionName(text, arg) == null }

    /** Rewrites [call] from this form to [other]. Values keep their names, new ones get a box. */
    fun switchTo(other: WoxiForm, edit: WoxiEdit, call: WoxiCall): WoxiEdit {
        val text = edit.text
        val values = slots(text, call).mapNotNull { slot ->
            slot.value?.takeIf { !it.isEmpty }?.let { slot.name to text.substring(it.start, it.end) }
        }.toMap()
        val options = (call.args - positionalArgs(text, call).toSet()).map { text.substring(it.start, it.end) }
        val args = other.params.map { param -> param.write { values[it] ?: EMPTY_BOX.toString() } } + options
        val new = args.joinToString(", ")
        val replaced = WoxiEdit(text.replaceRange(call.open + 1, call.close, new), call.open + 1 + new.length)
        val box = new.indexOf(EMPTY_BOX)
        return if (box < 0) replaced else replaced.moveTo(call.open + 1 + box)
    }

    companion object {
        /** From a label of the language server, such as `Plot[f, {x, xmin, xmax}, options…]`. */
        fun parse(label: String): WoxiForm {
            val from = label.indexOf('[') + 1
            val args = splitTopLevel(label, from, label.lastIndexOf(']')).map { label.substring(it.start, it.end) }
            return WoxiForm(args.filter { it.isNotEmpty() && it != "…" && it != "options…" }.map(WoxiParam::parse))
        }

        fun bestFor(text: String, call: WoxiCall, forms: List<WoxiForm>): WoxiForm? =
            forms.mapNotNull { form -> form.score(text, call)?.let { form to it } }.maxByOrNull { it.second }?.first
    }
}

data class WoxiOption(val name: String, val default: String)

/** What the language server knows about a function. */
data class WoxiFunctionHelp(val forms: List<WoxiForm>, val options: List<WoxiOption>)

private val OPTION = Regex("""([A-Z]\w*)\s*(?:->|:>)""")

private fun optionName(text: String, arg: TextSpan): String? =
    OPTION.matchAt(text, arg.start)?.takeIf { it.range.last < arg.end }?.groupValues?.get(1)

/** Selects the value of [option] in [call], and adds the option first if it is not there. */
fun WoxiEdit.setOption(call: WoxiCall, option: WoxiOption): WoxiEdit {
    call.args.firstOrNull { optionName(text, it) == option.name }?.let { arg ->
        val from = OPTION.matchAt(text, arg.start)!!.range.last + 1
        return select(splitTopLevel(text, from, arg.end, ",").first())
    }
    val prefix = ", ${option.name} -> "
    val valueStart = call.close + prefix.length
    return WoxiEdit(text.replaceRange(call.close, call.close, prefix + option.default))
        .select(TextSpan(valueStart, valueStart + option.default.length))
}

/** Puts the functions that a calculator needs most before the many others that also start with [word]. */
fun rankSuggestions(word: String, names: List<String>, ownNames: Collection<String>): List<String> {
    val own = ownNames.filter { it.startsWith(word, ignoreCase = true) && it != word }
    val order = COMMON_FUNCTIONS.withIndex().associate { it.value to it.index }
    val known = names.filter { it.startsWith(word, ignoreCase = true) }
        .sortedWith(compareBy({ !it.equals(word, ignoreCase = true) }, { order[it] ?: Int.MAX_VALUE }, { it.length }, { it }))
    return (own + known).distinct()
}

private val COMMON_FUNCTIONS = listOf(
    "Integrate", "Solve", "Limit", "Sum", "Simplify", "Expand", "Factor", "DSolve", "Plot", "Table", "Series",
    "Sin", "Cos", "Tan", "Sqrt", "Log", "Exp", "Abs", "Pi", "Infinity", "NSolve", "NIntegrate", "FullSimplify",
    "Det", "Inverse", "Transpose", "Eigenvalues", "Eigenvectors", "MatrixForm", "IdentityMatrix", "Product",
    "ArcSin", "ArcCos", "ArcTan", "Sinh", "Cosh", "Tanh", "Floor", "Ceiling", "Round", "Mod", "GCD", "LCM", "Prime",
    "PrimeQ", "FactorInteger", "Binomial", "Factorial", "Max", "Min", "Mean", "Median", "Total", "Apart", "Together",
    "Collect", "Coefficient", "Reduce", "FindRoot", "Minimize", "Maximize", "NDSolve", "Range", "Length", "Dot", "Cross",
)
