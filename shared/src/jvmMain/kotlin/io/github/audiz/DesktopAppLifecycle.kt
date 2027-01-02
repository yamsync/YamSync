package io.github.audiz

import kotlin.system.exitProcess

object DesktopAppLifecycle {
    @Volatile
    var exitHandler: (() -> Unit)? = null

    fun requestExit() {
        val handler = exitHandler
        if (handler != null) {
            handler()
        } else {
            exitProcess(0)
        }
    }

    fun scheduleExit(delayMs: Long = 250L) {
        val thread = Thread({
            try {
                if (delayMs > 0L) Thread.sleep(delayMs)
            } catch (_: InterruptedException) {
            }
            requestExit()
        }, "yamsync-update-exit")
        thread.isDaemon = true
        thread.start()
    }
}
