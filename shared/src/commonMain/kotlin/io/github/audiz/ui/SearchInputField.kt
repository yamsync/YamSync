package io.github.audiz.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import io.github.audiz.getPlatform
import io.github.audiz.search.SearchSuggestion
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

@Composable
fun SearchInputField(
    query: String,
    onQueryChange: (String) -> Unit,
    onSearchClick: () -> Unit,
    isLoading: Boolean,
    onClear: (() -> Unit)? = null,
    onSettingsClick: (() -> Unit)? = null,
    frostedBackdrop: Boolean = false,
    modifier: Modifier = Modifier,
    loadSuggestions: (String) -> Flow<List<SearchSuggestion>> = { emptyFlow() },
    onSuggestionClick: (SearchSuggestion) -> Unit = {}
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val parsedTrackId = remember(query) { io.github.audiz.DeepLinkHandler.extractTrackId(query) }
    val isLink = parsedTrackId != null
    val isMobile = remember { getPlatform().isMobile }
    var suggestions by remember(query, isFocused, isLink) {
        mutableStateOf<List<SearchSuggestion>>(emptyList())
    }
    var suggestionsDismissed by remember(query, isFocused) { mutableStateOf(false) }
    var selectedSuggestion by remember(query, suggestions) { mutableStateOf(-1) }
    val suggestionsExpanded = isFocused && !isLink && !suggestionsDismissed && suggestions.isNotEmpty()

    LaunchedEffect(query, isFocused, isLink, suggestionsDismissed) {
        suggestions = emptyList()
        if (isFocused && query.isNotBlank() && !isLink && !suggestionsDismissed) {
            loadSuggestions(query).collect { suggestions = it }
        }
    }

    val selectSuggestion: (SearchSuggestion) -> Unit = { suggestion ->
        suggestionsDismissed = true
        keyboardController?.hide()
        focusManager.clearFocus()
        onSuggestionClick(suggestion)
    }

    val handleSearch = {
        suggestionsDismissed = true
        keyboardController?.hide()
        focusManager.clearFocus()
        if (query.isNotBlank() && !isLoading) {
            onSearchClick()
        }
    }

    var isCompactState by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val isDarkTheme = colors.surface.luminance() < 0.5f
    val frostedFill = if (frostedBackdrop) {
        if (isDarkTheme) colors.surfaceContainerLow.copy(alpha = 0.52f)
        else colors.surface.copy(alpha = 0.84f)
    } else {
        androidx.compose.ui.graphics.Color.Transparent
    }
    val idleBorderColor = if (frostedBackdrop) {
        colors.onSurface.copy(alpha = if (isDarkTheme) 0.22f else 0.14f)
    } else {
        colors.outlineVariant
    }

    val inputField: @Composable RowScope.() -> Unit = {
        Row(
            modifier = Modifier
                .weight(1f)
                .height(42.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(frostedFill)
                .border(
                    width = if (isFocused || isLink) 1.5.dp else 1.dp,
                    color = if (isLink) colors.primary else if (isFocused) colors.primary else idleBorderColor,
                    shape = RoundedCornerShape(12.dp)
                )
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (isLink) Icons.Filled.Link else Icons.Filled.Search,
                contentDescription = if (isLink) "Ссылка на трек" else "Поиск",
                tint = if (isLink || isFocused) colors.primary else colors.onSurfaceVariant.copy(alpha = if (frostedBackdrop) 0.85f else 0.7f),
                modifier = Modifier.size(18.dp)
            )

            Spacer(modifier = Modifier.width(8.dp))

            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .focusOnlyOnTap()
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown || !suggestionsExpanded) {
                            false
                        } else when (event.key) {
                            Key.DirectionDown -> {
                                selectedSuggestion = (selectedSuggestion + 1) % suggestions.size
                                true
                            }
                            Key.DirectionUp -> {
                                selectedSuggestion = if (selectedSuggestion <= 0) suggestions.lastIndex else selectedSuggestion - 1
                                true
                            }
                            Key.Enter, Key.NumPadEnter -> {
                                suggestions.getOrNull(selectedSuggestion)?.let(selectSuggestion) ?: handleSearch()
                                true
                            }
                            Key.Escape -> {
                                suggestionsDismissed = true
                                true
                            }
                            else -> false
                        }
                    },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                interactionSource = interactionSource,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = {
                        if (suggestionsExpanded && selectedSuggestion >= 0) {
                            suggestions.getOrNull(selectedSuggestion)?.let(selectSuggestion)
                        } else handleSearch()
                    }
                ),
                decorationBox = { innerTextField ->
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (query.isEmpty()) {
                            Text(
                                text = "Поиск музыки",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                softWrap = false,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant.copy(alpha = if (frostedBackdrop) 0.85f else 0.7f)
                            )
                        }
                        innerTextField()
                    }
                }
            )

            if (query.isEmpty()) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                clipboardManager.getText()?.text?.let { text ->
                                    if (text.isNotBlank()) {
                                        onQueryChange(text)
                                    }
                                }
                            }
                        )
                        .pointerHoverIcon(PointerIcon.Hand),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.ContentPaste,
                        contentDescription = "Вставить из буфера",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(16.dp)
                    )
                }
            } else if (onClear != null) {
                Spacer(modifier = Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                onClear()
                                if (isCompactState) focusManager.clearFocus()
                            }
                        )
                        .pointerHoverIcon(PointerIcon.Hand),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "Очистить поиск",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }

    val searchButton: @Composable (Modifier) -> Unit = { buttonModifier ->
        run {
            Button(
                onClick = handleSearch,
                enabled = query.isNotBlank() && !isLoading,
                modifier = buttonModifier
                    .height(42.dp)
                    .pointerHoverIcon(PointerIcon.Hand),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = if (isLink) Icons.Filled.PlayArrow else Icons.Filled.Search,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = when {
                            isLoading -> "Загрузка..."
                            isLink -> "Включить"
                            else -> "Найти"
                        },
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }

    }

    val trailingButton: @Composable () -> Unit = {
        if (isFocused) {
            IconButton(
                onClick = {
                    keyboardController?.hide()
                    focusManager.clearFocus()
                },
                modifier = Modifier
                    .size(42.dp)
                    .background(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = CircleShape
                    )
                    .pointerHoverIcon(PointerIcon.Hand)
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Скрыть клавиатуру",
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp)
                )
            }
        } else if (onSettingsClick != null) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(frostedFill)
                    .border(1.dp, idleBorderColor, RoundedCornerShape(12.dp))
                    .clickable(role = Role.Button) {
                        keyboardController?.hide()
                        focusManager.clearFocus()
                        onSettingsClick()
                    }
                    .pointerHoverIcon(PointerIcon.Hand),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.Settings,
                    contentDescription = "Настройки",
                    tint = if (frostedBackdrop) colors.onSurface.copy(alpha = 0.9f) else colors.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val isCompact = maxWidth < 480.dp
        isCompactState = isCompact
        // Одна и та же иерархия при любом состоянии, иначе поле теряет фокус при вводе первого символа
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            inputField()
            if (!isCompact) {
                if (!isMobile || !isFocused || query.isNotBlank()) searchButton(Modifier)
                trailingButton()
            } else if (query.isNotBlank()) {
                FilledIconButton(
                    onClick = handleSearch,
                    enabled = !isLoading,
                    modifier = Modifier
                        .size(42.dp)
                        .pointerHoverIcon(PointerIcon.Hand)
                ) {
                    Icon(
                        imageVector = if (isLink) Icons.Filled.PlayArrow else Icons.Filled.Search,
                        contentDescription = if (isLink) "Включить" else "Найти",
                        modifier = Modifier.size(20.dp)
                    )
                }
            } else {
                trailingButton()
            }
        }
        SearchSuggestionsMenu(
            expanded = suggestionsExpanded,
            suggestions = suggestions,
            query = query,
            selectedIndex = selectedSuggestion,
            width = maxWidth,
            onDismiss = { suggestionsDismissed = true },
            onSelect = selectSuggestion
        )
    }
}
