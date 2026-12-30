package io.github.audiz.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipboardManager
import io.github.audiz.getPlatform

private class TapFocusGuardState {
    var allowFocus by mutableStateOf(false)
    var isFocused by mutableStateOf(false)
}

@Composable
internal fun Modifier.focusOnlyOnTap(
    enabled: Boolean = remember { getPlatform().isMobile },
): Modifier {
    if (!enabled) return this
    val state = remember { TapFocusGuardState() }
    return this
        .pointerInput(state) {
            awaitPointerEventScope {
                while (true) {
                    val initialEvent = awaitPointerEvent(PointerEventPass.Initial)
                    if (initialEvent.type == PointerEventType.Press) {
                        state.allowFocus = true
                    }
                    val finalEvent = awaitPointerEvent(PointerEventPass.Final)
                    if (finalEvent.changes.none { it.pressed } && !state.isFocused) {
                        state.allowFocus = false
                    }
                }
            }
        }
        .onFocusChanged { focusState ->
            state.isFocused = focusState.isFocused
            if (!focusState.isFocused) {
                state.allowFocus = false
            }
        }
        .focusProperties {
            // Не даём полям перехватывать начальный фокус в non-touch режиме (магнитолы, кнопки руля).
            canFocus = state.allowFocus
        }
}

internal fun ClipboardManager.readTrimmedText(): String =
    runCatching { getText()?.text }.getOrNull()?.trim().orEmpty()
