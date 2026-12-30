package io.github.audiz.update

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import io.github.audiz.AppContextHolder

@Composable
internal actual fun rememberInstallPermissionRequester(
    onResult: () -> Unit,
    onUnavailable: () -> Unit,
): () -> Unit {
    val currentOnResult by rememberUpdatedState(onResult)
    val currentOnUnavailable by rememberUpdatedState(onUnavailable)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        currentOnResult()
    }
    return {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            currentOnResult()
        } else {
            val context = runCatching { AppContextHolder.appContext }.getOrNull()
            if (context == null) {
                currentOnUnavailable()
            } else {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}"),
                )
                try {
                    launcher.launch(intent)
                } catch (_: ActivityNotFoundException) {
                    currentOnUnavailable()
                } catch (_: SecurityException) {
                    currentOnUnavailable()
                }
            }
        }
    }
}
