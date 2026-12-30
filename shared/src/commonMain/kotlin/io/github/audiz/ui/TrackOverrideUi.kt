@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.audiz.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.audiz.addons.TrackOverridePreset
import io.github.audiz.addons.TrackOverrideUiState
import io.github.audiz.external.censor.TrackOverrideCatalog

internal val LocalTrackOverrideCatalog = compositionLocalOf<TrackOverrideCatalog?> { null }

private val OverrideBadgeLight = Color(0xFFFFEBC2) to Color(0xFF7A4A00)
private val OverrideBadgeDark = Color(0xFF4A3410) to Color(0xFFFFDDA0)

@Composable
internal fun TrackOverrideBadge(trackId: String?, modifier: Modifier = Modifier) {
    if (LocalTrackOverrideCatalog.current?.hasOverride(trackId) != true) return
    val (bg, fg) =
        if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) OverrideBadgeDark else OverrideBadgeLight
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(5.dp),
        color = bg,
        contentColor = fg,
    ) {
        Text(
            text = "FckCensor",
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
internal fun TrackOverrideSettings(state: SettingsState, actions: SettingsActions) {
    val overrideState = state.trackOverrideState
    val settings = overrideState.settings
    val clipboardManager = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var customUrlsDraft by remember(settings.customUrlsText) { mutableStateOf(settings.customUrlsText) }
    var showCustomEditor by remember(settings.customUrlsText) { mutableStateOf(settings.customUrlsText.isNotBlank()) }
    var pasteError by remember { mutableStateOf<String?>(null) }
    val hasCustomChanges = customUrlsDraft.trim() != settings.customUrlsText

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(
                    imageVector = Icons.Filled.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp).padding(top = 2.dp),
                )
                Text(
                    text = "Дополнение загружает аудиофайлы и метаданные со сторонних источников по спискам формата FckCensor (list_v2.json). " +
                        "Включая эту функцию, вы самостоятельно выбираете источники и берёте на себя ответственность за их использование. " +
                        "Токены и данные аккаунта Яндекса сторонним серверам не передаются.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Включить FckCensor",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = formatTrackOverrideStatus(overrideState),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (overrideState.lastError != null && overrideState.audioCount == 0) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (overrideState.isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
            }
            Switch(
                checked = settings.enabled,
                onCheckedChange = actions.onToggleTrackOverride,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "Источники списков",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Можно выбрать один или несколько готовых списков. При совпадении ID приоритет у первого.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TrackOverridePreset.entries.forEach { preset ->
                val checked = preset.id in settings.selectedPresetIds
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable(role = Role.Checkbox) {
                            actions.onToggleTrackOverridePreset(preset.id, !checked)
                        }
                        .pointerHoverIcon(PointerIcon.Hand)
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = null,
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            text = preset.title,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = preset.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val pasteCustomUrl: () -> Unit = {
                val clip = clipboardManager.readTrimmedText()
                if (clip.isEmpty()) {
                    pasteError = "Буфер обмена пуст"
                } else {
                    pasteError = null
                    customUrlsDraft = if (customUrlsDraft.isBlank()) clip else "${customUrlsDraft.trimEnd()}\n$clip"
                    showCustomEditor = true
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = pasteCustomUrl,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Вставить свой URL", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                TextButton(
                    onClick = {
                        showCustomEditor = !showCustomEditor
                        if (!showCustomEditor) {
                            focusManager.clearFocus()
                            keyboardController?.hide()
                        }
                    },
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (showCustomEditor) "Скрыть список URL" else "Свой URL вручную",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(
                    onClick = actions.onRefreshTrackOverride,
                    enabled = settings.enabled && !overrideState.isLoading,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (overrideState.isLoading) "Обновление…" else "Обновить список",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (!pasteError.isNullOrBlank()) {
                Text(
                    text = pasteError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (showCustomEditor) {
                OutlinedTextField(
                    value = customUrlsDraft,
                    onValueChange = {
                        customUrlsDraft = it
                        pasteError = null
                    },
                    modifier = Modifier.fillMaxWidth().focusOnlyOnTap(),
                    label = { Text("Свой URL или список (необязательно)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    placeholder = {
                        Text(
                            "https://example.com/list_v2.json\n123456=https://example.com/track.mp3",
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    minLines = 2,
                    maxLines = 5,
                    trailingIcon = {
                        IconButton(
                            onClick = pasteCustomUrl,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Icon(Icons.Filled.ContentPaste, contentDescription = "Вставить из буфера")
                        }
                    },
                    supportingText = {
                        Text("По одному HTTPS-адресу list_v2.json на строку (или правило trackId=https://... ).")
                    },
                )

                if (hasCustomChanges) {
                    Button(
                        onClick = {
                            focusManager.clearFocus()
                            keyboardController?.hide()
                            actions.onSaveTrackOverrideCustomUrls(customUrlsDraft)
                        },
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Icon(Icons.Filled.Save, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Сохранить список", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        Text(
            text = "Загрузка списков и аудио использует прокси из раздела «Внешние источники» (если он включён). " +
                "Если трек уже был скачан на диск ранее, для замены удалите локальный файл.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

internal fun formatTrackOverrideStatus(state: TrackOverrideUiState): String {
    if (!state.settings.enabled) return "Выключено"
    if (state.isLoading && state.audioCount == 0) return "Загружаем список замен…"
    if (state.audioCount == 0 && state.metaCount == 0) {
        return state.lastError ?: "Список не загружен"
    }
    val base = "${state.audioCount} ${pluralReplacements(state.audioCount)}"
    return when {
        state.isLoading -> "$base · обновление…"
        state.lastError != null -> "$base · ${state.lastError}"
        else -> base
    }
}

private fun pluralReplacements(count: Int): String {
    val mod100 = count % 100
    val mod10 = count % 10
    return when {
        mod100 in 11..14 -> "замен"
        mod10 == 1 -> "замена"
        mod10 in 2..4 -> "замены"
        else -> "замен"
    }
}
