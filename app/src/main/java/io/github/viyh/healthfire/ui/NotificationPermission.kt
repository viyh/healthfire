package io.github.viyh.healthfire.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

/**
 * Returns an action that asks for permission to post notifications, which the
 * backfill progress notification needs. It asks at most once per install and
 * does nothing once permission is granted or [asked] is true.
 */
@Composable
fun rememberNotificationPermissionRequest(asked: Boolean, onAsked: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    return {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted && !asked) {
            onAsked()
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
