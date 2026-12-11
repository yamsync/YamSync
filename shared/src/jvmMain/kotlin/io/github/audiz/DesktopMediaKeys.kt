package io.github.audiz

/**
 * Обработчики мультимедиа-клавиш, когда окно приложения в фокусе.
 * Нужны, потому что на ноутбуках F7/F8/F9 без Fn приходят как обычные функциональные клавиши
 * и не доходят до системных обработчиков (MPRIS / Now Playing / SMTC).
 */
object DesktopMediaKeys {
    @Volatile var onTogglePlayPause: (() -> Unit)? = null
    @Volatile var onNext: (() -> Unit)? = null
    @Volatile var onPrev: (() -> Unit)? = null
}
