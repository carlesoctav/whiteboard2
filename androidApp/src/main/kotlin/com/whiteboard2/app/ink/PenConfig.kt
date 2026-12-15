package com.whiteboard2.app.ink

import android.content.Context
import android.view.KeyEvent

enum class PenButtonAction(val key: String, val label: String) {
    NONE("none", "None"),
    UNDO("undo", "Undo"),
    REDO("redo", "Redo"),
    ERASER("eraser", "Eraser");

    companion object {
        fun fromKey(key: String?): PenButtonAction = entries.firstOrNull { it.key == key } ?: NONE
    }
}

data class PenButtonBindings(
    val primaryAction: PenButtonAction = PenButtonAction.UNDO,
    val secondaryAction: PenButtonAction = PenButtonAction.REDO,
    val customKeyBindings: Map<Int, PenButtonAction> = emptyMap(),
)

fun resolvePenButtonActionForKeyCode(
    bindings: PenButtonBindings,
    keyCode: Int,
): PenButtonAction? {
    val action = bindings.customKeyBindings[keyCode] ?: when (keyCode) {
        KeyEvent.KEYCODE_STYLUS_BUTTON_PRIMARY,
        KeyEvent.KEYCODE_PAGE_UP -> bindings.primaryAction
        KeyEvent.KEYCODE_STYLUS_BUTTON_SECONDARY,
        KeyEvent.KEYCODE_PAGE_DOWN -> bindings.secondaryAction
        else -> null
    }
    return action?.takeUnless { it == PenButtonAction.NONE }
}

internal fun encodeCustomKeyBindings(bindings: Map<Int, PenButtonAction>): String =
    bindings.entries
        .sortedBy { it.key }
        .joinToString(",") { (code, action) -> "$code:${action.key}" }

internal fun decodeCustomKeyBindings(raw: String?): Map<Int, PenButtonAction> {
    if (raw.isNullOrBlank()) return emptyMap()
    val result = linkedMapOf<Int, PenButtonAction>()
    for (entry in raw.split(",")) {
        val parts = entry.split(":")
        if (parts.size != 2) continue
        val code = parts[0].toIntOrNull() ?: continue
        result[code] = PenButtonAction.fromKey(parts[1])
    }
    return result
}

class PenConfigStore(context: Context) {

    companion object {
        private const val PREFS_NAME = "yavcc_ink_pen_config"
        private const val KEY_PRIMARY_ACTION = "primary_action"
        private const val KEY_SECONDARY_ACTION = "secondary_action"
        private const val KEY_CUSTOM_BINDINGS = "custom_key_bindings"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): PenButtonBindings {
        val primary = prefs.getString(KEY_PRIMARY_ACTION, null)?.let(PenButtonAction::fromKey)
            ?: PenButtonAction.UNDO
        val secondary = prefs.getString(KEY_SECONDARY_ACTION, null)?.let(PenButtonAction::fromKey)
            ?: PenButtonAction.REDO
        val custom = decodeCustomKeyBindings(prefs.getString(KEY_CUSTOM_BINDINGS, null))
        return PenButtonBindings(
            primaryAction = primary,
            secondaryAction = secondary,
            customKeyBindings = custom,
        )
    }

    fun save(bindings: PenButtonBindings) {
        prefs.edit()
            .putString(KEY_PRIMARY_ACTION, bindings.primaryAction.key)
            .putString(KEY_SECONDARY_ACTION, bindings.secondaryAction.key)
            .putString(KEY_CUSTOM_BINDINGS, encodeCustomKeyBindings(bindings.customKeyBindings))
            .apply()
    }

    fun resolveActionForKeyCode(bindings: PenButtonBindings, keyCode: Int): PenButtonAction? =
        resolvePenButtonActionForKeyCode(bindings, keyCode)

    fun describeKeyCode(keyCode: Int): String = when (keyCode) {
        KeyEvent.KEYCODE_STYLUS_BUTTON_PRIMARY -> "Stylus Primary"
        KeyEvent.KEYCODE_STYLUS_BUTTON_SECONDARY -> "Stylus Secondary"
        KeyEvent.KEYCODE_STYLUS_BUTTON_TERTIARY -> "Stylus Tertiary"
        KeyEvent.KEYCODE_STYLUS_BUTTON_TAIL -> "Stylus Tail"
        KeyEvent.KEYCODE_PAGE_UP -> "Page Up (Pen Primary)"
        KeyEvent.KEYCODE_PAGE_DOWN -> "Page Down (Pen Secondary)"
        else -> KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
    }
}
