package com.efira.app.ui.components

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.efira.app.speedtest.LocalNetwork

/** Runtime state and launcher for Android 17's ACCESS_LOCAL_NETWORK permission (always allowed before API 37). */
internal class LocalNetworkPermission(
    val allowed: Boolean,
    val permanentlyDenied: Boolean,
    private val launch: (() -> Unit) -> Unit,
    private val openSettings: () -> Unit,
) {
    /** Requests the permission on Android 17+ when missing, then runs [after] regardless of the answer. */
    fun request(after: () -> Unit = {}) {
        if (allowed || permanentlyDenied) after() else launch(after)
    }

    /** Prompts for the permission, or opens app settings once Android stops showing the dialog. */
    fun allowOrOpenSettings() {
        if (allowed) return
        if (permanentlyDenied) openSettings() else launch {}
    }
}

@Composable
internal fun rememberLocalNetworkPermission(): LocalNetworkPermission {
    val context = LocalContext.current
    val activity = LocalActivity.current
    var reads by remember { mutableIntStateOf(0) }
    var deniedWithoutRationale by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { reads++ }

    val allowed = remember(reads) { LocalNetwork.allowed(context) }
    if (allowed && deniedWithoutRationale) deniedWithoutRationale = false

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        reads++
        val rationale = Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
            activity?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_LOCAL_NETWORK) == true
        deniedWithoutRationale = !granted && !rationale
        pending?.invoke()
        pending = null
    }

    return remember(allowed, deniedWithoutRationale, context, launcher) {
        LocalNetworkPermission(
            allowed = allowed,
            permanentlyDenied = !allowed && deniedWithoutRationale,
            launch = { after ->
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN) {
                    after()
                } else {
                    pending = after
                    launcher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                }
            },
            openSettings = {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            },
        )
    }
}
