package io.github.audiz.update

import io.github.audiz.network.ProxySettings

actual fun createPlatformAppUpdater(
    proxyProvider: () -> ProxySettings?,
): PlatformAppUpdater = DesktopAppUpdater(proxyProvider = proxyProvider)
