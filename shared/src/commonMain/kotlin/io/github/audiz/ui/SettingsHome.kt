package io.github.audiz.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
private fun HomeSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
        )
    }
}

@Composable
private fun HomePinCheckboxRow(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .clickable(enabled = enabled, role = Role.Checkbox) { onCheckedChange(!checked) }
            .pointerHoverIcon(if (enabled) PointerIcon.Hand else PointerIcon.Default)
            .padding(start = 4.dp, end = 4.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun HomeBackgroundsSettings(state: SettingsState, actions: SettingsActions) {
    HomeSwitchRow(
        title = "Фон главной",
        description = "Обложка текущего трека под поиском и заголовком главной",
        checked = state.isHomeHeroBackdropEnabled,
        onCheckedChange = actions.onToggleHomeHeroBackdrop,
    )
    HomePinCheckboxRow(
        title = "Сделать текущий фон основным",
        description = when {
            state.isHomeHeroCoverPinned -> "Обложка закреплена и не меняется при смене треков"
            state.canPinHomeHeroCover -> "Закрепить текущую обложку, чтобы она не менялась"
            else -> "Включите любой трек, чтобы закрепить его обложку"
        },
        checked = state.isHomeHeroCoverPinned,
        enabled = state.isHomeHeroBackdropEnabled && state.canPinHomeHeroCover,
        onCheckedChange = actions.onToggleHomeHeroCoverPinned,
    )
    Spacer(Modifier.height(4.dp))
    HomeSwitchRow(
        title = "Фон быстрого доступа и альбомов",
        description = "Обложки на строках меню быстрого доступа, медиатеки и альбомов",
        checked = state.isHomeRowCoversEnabled,
        onCheckedChange = actions.onToggleHomeRowCovers,
    )
    HomePinCheckboxRow(
        title = "Сделать текущий фон основным",
        description = if (state.isHomeRowCoversPinned) {
            "Для быстрого доступа закреплён фон из «Любимых» сразу на все пункты, для медиатеки — текущий из истории"
        } else {
            "Применить текущую обложку из «Любимых» фоном сразу для всего быстрого доступа и закрепить фон истории"
        },
        checked = state.isHomeRowCoversPinned,
        enabled = state.isHomeRowCoversEnabled,
        onCheckedChange = actions.onToggleHomeRowCoversPinned,
    )
}

@Composable
internal fun HomeSectionsSettings(state: SettingsState, actions: SettingsActions) {
    Text("Блоки на главной", style = MaterialTheme.typography.labelLarge)
    Text(
        "Включайте, отключайте и меняйте порядок блоков стрелками",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(4.dp))
    val layout = state.homeLayout
    layout.entries.forEachIndexed { index, entry ->
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Switch(
                checked = entry.visible,
                onCheckedChange = { actions.onSaveHomeLayout(layout.withVisible(entry.section, it)) },
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            )
            Column(modifier = Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Text(
                    entry.section.title,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    entry.section.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = { actions.onSaveHomeLayout(layout.moved(entry.section, -1)) },
                enabled = index > 0,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            ) { Icon(Icons.Filled.ArrowUpward, contentDescription = "Выше") }
            IconButton(
                onClick = { actions.onSaveHomeLayout(layout.moved(entry.section, 1)) },
                enabled = index < layout.entries.lastIndex,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            ) { Icon(Icons.Filled.ArrowDownward, contentDescription = "Ниже") }
        }
    }
}

@Composable
internal fun HomeFreshSourceSettings(state: SettingsState, actions: SettingsActions) {
    var picking by remember { mutableStateOf(false) }
    val selected = state.homeFreshSources.firstOrNull { it.key == state.homeFreshSourceKey }
    Text("Свежие треки", style = MaterialTheme.typography.labelLarge)
    Text(
        "Плейлист из подборок и чартов, из которого на главной берутся первые три трека",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(role = Role.Button) { picking = true }
            .pointerHoverIcon(PointerIcon.Hand),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = selected?.title ?: state.homeFreshSourceKey?.let { "Недоступен" } ?: "Не выбран",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }

    if (picking) {
        AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text("Источник свежих треков") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    FreshSourceOption("Не выбран", state.homeFreshSourceKey == null) {
                        actions.onSaveHomeFreshSource(null)
                        picking = false
                    }
                    if (state.homeFreshSources.isEmpty()) {
                        Text(
                            "Список плейлистов ещё загружается или нужна авторизация",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                    state.homeFreshSources.groupBy { it.group }.forEach { (group, items) ->
                        Text(
                            group,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 10.dp, bottom = 2.dp),
                        )
                        items.forEach { source ->
                            FreshSourceOption(source.title, source.key == state.homeFreshSourceKey) {
                                actions.onSaveHomeFreshSource(source.key)
                                picking = false
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { picking = false }) { Text("Закрыть") } },
        )
    }
}

@Composable
private fun FreshSourceOption(title: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .pointerHoverIcon(PointerIcon.Hand),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
    }
}
