// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.idroid.panel.ui.theme.IdroidAccent
import dev.idroid.panel.ui.theme.IdroidCardElevated
import dev.idroid.panel.ui.theme.IdroidTextPrimary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Translates Android IME input and hardware KeyEvents into USB HID keyboard usage codes
 * over PanelLink for macOS, alongside a Compose floating toggle and Mac modifier bar.
 */
class MacControlBridge(
    private val context: Context,
    private val linkSupplier: () -> PanelLink?
) {
    private val _keyboardOpen = MutableStateFlow(false)
    val keyboardOpen: StateFlow<Boolean> = _keyboardOpen

    private val _ctrlLatched = MutableStateFlow(false)
    val ctrlLatched: StateFlow<Boolean> = _ctrlLatched

    private val _altLatched = MutableStateFlow(false)
    val altLatched: StateFlow<Boolean> = _altLatched

    private val _cmdLatched = MutableStateFlow(false)
    val cmdLatched: StateFlow<Boolean> = _cmdLatched

    val inputSink = InputSink(context)

    fun isKeyboardOpen(): Boolean = _keyboardOpen.value

    @Suppress("DEPRECATION")
    fun setKeyboardOpen(open: Boolean) {
        _keyboardOpen.value = open
        val imm = context.getSystemService(InputMethodManager::class.java)
        if (open) {
            inputSink.requestFocus()
            imm?.showSoftInput(inputSink, InputMethodManager.SHOW_IMPLICIT)
        } else {
            releaseLatchedModifiers()
            imm?.hideSoftInputFromWindow(inputSink.windowToken, 0)
            inputSink.clearFocus()
        }
    }

    fun handleKeyEvent(e: KeyEvent): Boolean {
        val code = e.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN ||
            code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_HOME
        ) {
            return false
        }
        val action = e.action
        if (action == KeyEvent.ACTION_MULTIPLE) {
            @Suppress("DEPRECATION")
            val chars = e.characters
            if (chars != null) {
                typeText(chars)
                return true
            }
            return false
        }
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false
        val down = action == KeyEvent.ACTION_DOWN
        val usage = androidKeyToHid(code)
        if (usage != 0) {
            if (down && e.repeatCount > 0 && isModifier(usage)) return true
            sendHid(usage, down)
            if (!down && !isModifier(usage)) releaseLatchedModifiers()
            return true
        }
        if (down) {
            val ch = e.unicodeChar
            if (ch in 0x20..0x7E) {
                typeChar(ch.toChar())
                return true
            }
        }
        return false
    }

    fun toggleModifier(usage: Int) {
        when (usage) {
            HID_LCTRL -> {
                val next = !_ctrlLatched.value
                _ctrlLatched.value = next
                sendHid(HID_LCTRL, next)
            }
            HID_LALT -> {
                val next = !_altLatched.value
                _altLatched.value = next
                sendHid(HID_LALT, next)
            }
            HID_LGUI -> {
                val next = !_cmdLatched.value
                _cmdLatched.value = next
                sendHid(HID_LGUI, next)
            }
        }
    }

    private fun releaseLatchedModifiers() {
        if (_ctrlLatched.value) {
            _ctrlLatched.value = false
            sendHid(HID_LCTRL, false)
        }
        if (_altLatched.value) {
            _altLatched.value = false
            sendHid(HID_LALT, false)
        }
        if (_cmdLatched.value) {
            _cmdLatched.value = false
            sendHid(HID_LGUI, false)
        }
    }

    fun sendSpotlight() {
        sendHid(HID_LGUI, true)
        tapHid(HID_SPACE, false)
        sendHid(HID_LGUI, false)
    }

    fun sendHid(usage: Int, down: Boolean) {
        val link = linkSupplier()
        if (link != null && usage != 0) link.hidKey(PanelLink.PAGE_KEYBOARD, usage, down)
    }

    fun tapHid(usage: Int, shift: Boolean = false) {
        if (shift) sendHid(HID_LSHIFT, true)
        sendHid(usage, true)
        sendHid(usage, false)
        if (shift) sendHid(HID_LSHIFT, false)
        if (!isModifier(usage)) releaseLatchedModifiers()
    }

    private fun typeText(text: CharSequence) {
        for (i in 0 until text.length) typeChar(text[i])
    }

    private fun typeChar(c: Char) {
        when {
            c == '\n' || c == '\r' -> tapHid(HID_RETURN)
            c == '\t' -> tapHid(HID_TAB)
            c == ' ' -> tapHid(HID_SPACE)
            c in 'a'..'z' -> tapHid(0x04 + (c - 'a'))
            c in 'A'..'Z' -> tapHid(0x04 + (c - 'A'), true)
            c in '1'..'9' -> tapHid(0x1E + (c - '1'))
            c == '0' -> tapHid(0x27)
            else -> when (c) {
                '!' -> tapHid(0x1E, true)
                '@' -> tapHid(0x1F, true)
                '#' -> tapHid(0x20, true)
                '$' -> tapHid(0x21, true)
                '%' -> tapHid(0x22, true)
                '^' -> tapHid(0x23, true)
                '&' -> tapHid(0x24, true)
                '*' -> tapHid(0x25, true)
                '(' -> tapHid(0x26, true)
                ')' -> tapHid(0x27, true)
                '-' -> tapHid(0x2D)
                '_' -> tapHid(0x2D, true)
                '=' -> tapHid(0x2E)
                '+' -> tapHid(0x2E, true)
                '[' -> tapHid(0x2F)
                '{' -> tapHid(0x2F, true)
                ']' -> tapHid(0x30)
                '}' -> tapHid(0x30, true)
                '\\' -> tapHid(0x31)
                '|' -> tapHid(0x31, true)
                ';' -> tapHid(0x33)
                ':' -> tapHid(0x33, true)
                '\'' -> tapHid(0x34)
                '"' -> tapHid(0x34, true)
                '`' -> tapHid(0x35)
                '~' -> tapHid(0x35, true)
                ',' -> tapHid(0x36)
                '<' -> tapHid(0x36, true)
                '.' -> tapHid(0x37)
                '>' -> tapHid(0x37, true)
                '/' -> tapHid(0x38)
                '?' -> tapHid(0x38, true)
            }
        }
    }

    inner class InputSink(context: Context) : View(context) {
        init {
            isFocusable = true
            isFocusableInTouchMode = true
        }

        override fun onCheckIsTextEditor(): Boolean = true

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                EditorInfo.IME_ACTION_NONE
            return object : BaseInputConnection(this, false) {
                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    if (!text.isNullOrEmpty()) typeText(text)
                    return true
                }

                override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                    repeat(beforeLength) { tapHid(HID_BACKSPACE) }
                    repeat(afterLength) { tapHid(HID_DELETE) }
                    return true
                }

                override fun sendKeyEvent(event: KeyEvent): Boolean =
                    handleKeyEvent(event) || super.sendKeyEvent(event)
            }
        }
    }

    companion object {
        const val HID_RETURN = 0x28
        const val HID_ESCAPE = 0x29
        const val HID_BACKSPACE = 0x2A
        const val HID_TAB = 0x2B
        const val HID_SPACE = 0x2C
        const val HID_DELETE = 0x4C
        const val HID_RIGHT = 0x4F
        const val HID_LEFT = 0x50
        const val HID_DOWN = 0x51
        const val HID_UP = 0x52
        const val HID_HOME = 0x4A
        const val HID_PGUP = 0x4B
        const val HID_END = 0x4D
        const val HID_PGDN = 0x4E
        const val HID_LCTRL = 0xE0
        const val HID_LSHIFT = 0xE1
        const val HID_LALT = 0xE2
        const val HID_LGUI = 0xE3

        private fun isModifier(usage: Int): Boolean = usage in 0xE0..0xE7

        private fun androidKeyToHid(code: Int): Int {
            if (code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) return 0x04 + (code - KeyEvent.KEYCODE_A)
            if (code in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9) return 0x1E + (code - KeyEvent.KEYCODE_1)
            if (code in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12) return 0x3A + (code - KeyEvent.KEYCODE_F1)
            return when (code) {
                KeyEvent.KEYCODE_0 -> 0x27
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> HID_RETURN
                KeyEvent.KEYCODE_ESCAPE -> HID_ESCAPE
                KeyEvent.KEYCODE_DEL -> HID_BACKSPACE
                KeyEvent.KEYCODE_FORWARD_DEL -> HID_DELETE
                KeyEvent.KEYCODE_TAB -> HID_TAB
                KeyEvent.KEYCODE_SPACE -> HID_SPACE
                KeyEvent.KEYCODE_MINUS -> 0x2D
                KeyEvent.KEYCODE_EQUALS -> 0x2E
                KeyEvent.KEYCODE_LEFT_BRACKET -> 0x2F
                KeyEvent.KEYCODE_RIGHT_BRACKET -> 0x30
                KeyEvent.KEYCODE_BACKSLASH -> 0x31
                KeyEvent.KEYCODE_SEMICOLON -> 0x33
                KeyEvent.KEYCODE_APOSTROPHE -> 0x34
                KeyEvent.KEYCODE_GRAVE -> 0x35
                KeyEvent.KEYCODE_COMMA -> 0x36
                KeyEvent.KEYCODE_PERIOD -> 0x37
                KeyEvent.KEYCODE_SLASH -> 0x38
                KeyEvent.KEYCODE_CAPS_LOCK -> 0x39
                KeyEvent.KEYCODE_DPAD_RIGHT -> HID_RIGHT
                KeyEvent.KEYCODE_DPAD_LEFT -> HID_LEFT
                KeyEvent.KEYCODE_DPAD_DOWN -> HID_DOWN
                KeyEvent.KEYCODE_DPAD_UP -> HID_UP
                KeyEvent.KEYCODE_MOVE_HOME -> HID_HOME
                KeyEvent.KEYCODE_PAGE_UP -> HID_PGUP
                KeyEvent.KEYCODE_MOVE_END -> HID_END
                KeyEvent.KEYCODE_PAGE_DOWN -> HID_PGDN
                KeyEvent.KEYCODE_CTRL_LEFT -> HID_LCTRL
                KeyEvent.KEYCODE_SHIFT_LEFT -> HID_LSHIFT
                KeyEvent.KEYCODE_ALT_LEFT -> HID_LALT
                KeyEvent.KEYCODE_META_LEFT -> HID_LGUI
                KeyEvent.KEYCODE_CTRL_RIGHT -> 0xE4
                KeyEvent.KEYCODE_SHIFT_RIGHT -> 0xE5
                KeyEvent.KEYCODE_ALT_RIGHT -> 0xE6
                KeyEvent.KEYCODE_META_RIGHT -> 0xE7
                else -> 0
            }
        }
    }
}

@Composable
fun MacControlsOverlay(bridge: MacControlBridge) {
    val keyboardOpen by bridge.keyboardOpen.collectAsState()
    val ctrlLatched by bridge.ctrlLatched.collectAsState()
    val altLatched by bridge.altLatched.collectAsState()
    val cmdLatched by bridge.cmdLatched.collectAsState()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
    ) {
        if (keyboardOpen) {
            Surface(
                color = Color(0xCC1C1C1E),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 8.dp, start = 12.dp, end = 12.dp)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    MacKeyChip("Esc", testTag = "mac_key_esc") { bridge.tapHid(MacControlBridge.HID_ESCAPE) }
                    MacKeyChip("Tab", testTag = "mac_key_tab") { bridge.tapHid(MacControlBridge.HID_TAB) }
                    MacKeyChip("⌃", active = ctrlLatched, testTag = "mac_key_ctrl") {
                        bridge.toggleModifier(MacControlBridge.HID_LCTRL)
                    }
                    MacKeyChip("⌥", active = altLatched, testTag = "mac_key_alt") {
                        bridge.toggleModifier(MacControlBridge.HID_LALT)
                    }
                    MacKeyChip("⌘", active = cmdLatched, testTag = "mac_key_cmd") {
                        bridge.toggleModifier(MacControlBridge.HID_LGUI)
                    }
                    MacKeyChip("←", testTag = "mac_key_left") { bridge.tapHid(MacControlBridge.HID_LEFT) }
                    MacKeyChip("↑", testTag = "mac_key_up") { bridge.tapHid(MacControlBridge.HID_UP) }
                    MacKeyChip("↓", testTag = "mac_key_down") { bridge.tapHid(MacControlBridge.HID_DOWN) }
                    MacKeyChip("→", testTag = "mac_key_right") { bridge.tapHid(MacControlBridge.HID_RIGHT) }
                    MacKeyChip("⌘Space", testTag = "mac_key_spotlight") { bridge.sendSpotlight() }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(IdroidCardElevated)
                            .clickable { bridge.setKeyboardOpen(false) }
                            .testTag("mac_key_close")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Hide keyboard",
                            tint = IdroidTextPrimary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        } else {
            FilledTonalIconButton(
                onClick = { bridge.setKeyboardOpen(true) },
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = Color(0x991C1C1E),
                    contentColor = IdroidTextPrimary
                ),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(14.dp)
                    .size(48.dp)
                    .clip(CircleShape)
                    .testTag("mac_keyboard_toggle")
            ) {
                Icon(
                    imageVector = Icons.Filled.Keyboard,
                    contentDescription = "Keyboard"
                )
            }
        }
    }
}

@Composable
private fun MacKeyChip(
    label: String,
    active: Boolean = false,
    testTag: String,
    onClick: () -> Unit
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) IdroidAccent else IdroidCardElevated)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag(testTag)
    ) {
        Text(
            text = label,
            color = if (active) Color.Black else IdroidTextPrimary,
            fontSize = 13.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            style = MaterialTheme.typography.labelLarge
        )
    }
}
