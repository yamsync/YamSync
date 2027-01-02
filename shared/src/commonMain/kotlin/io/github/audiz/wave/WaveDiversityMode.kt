package io.github.audiz.wave

enum class WaveDiversityMode(
    val key: String,
    val title: String,
    val description: String,
) {
    FOCUSED(
        key = "focused",
        title = "Точнее",
        description = "Плотный фокус на проверенных и близких исполнителях текущего вайба.",
    ),
    AUTO(
        key = "auto",
        title = "Авто",
        description = "Подстраивается под жанр и ваши реакции: держит фокус в узких сценах и расширяет богатые.",
    ),
    WIDE(
        key = "wide",
        title = "Шире",
        description = "Больше разных исполнителей и меньше повторов одной группы при сохранении вашего вкуса.",
    );

    companion object {
        fun fromKey(raw: String?): WaveDiversityMode = when (raw?.trim()?.lowercase()) {
            FOCUSED.key -> FOCUSED
            WIDE.key -> WIDE
            else -> AUTO
        }
    }
}
