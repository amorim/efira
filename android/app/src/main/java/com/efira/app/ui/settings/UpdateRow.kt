package com.efira.app.ui.settings

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.BuildConfig
import com.efira.app.R
import com.efira.app.core.Settings
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import com.efira.app.update.Failure
import com.efira.app.update.UpdateStatus
import com.efira.app.update.Updater
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * The app's version and update rows of Settings; the changelog row is in WhatsNew.kt, the card and the bar over the modem
 * pages in UpdateBar.kt. A tap on the version row does the next step: check, download (on any network), or install now
 * (Android may first ask for permission to install apps). A build that takes no updates only says its version.
 */
@Composable
internal fun UpdateRows(updater: Updater, settings: Settings) {
    if (!updater.enabled) {
        SettingsRow(stringResource(R.string.update_version), trailing = { VersionText(INSTALLED, appColors.mutedForeground) })
        return
    }
    UpdateRow(updater)
    val auto by settings.autoUpdate.state.collectAsStateWithLifecycle()
    SwitchRow(stringResource(R.string.update_auto), stringResource(R.string.update_auto_hint), auto) {
        settings.autoUpdate.set(it)
        updater.autoChanged()
    }
    WhatsNewRow(updater)
}

/** With the build number: builds of the same name differ only by it. */
private const val INSTALLED = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

@Composable
private fun VersionText(text: String, color: Color) {
    Text(text, style = AppType.sm.copy(fontFeatureSettings = "tnum"), color = color, maxLines = 1)
}

@Composable
private fun UpdateRow(updater: Updater) {
    val colors = appColors
    val status by updater.status.collectAsStateWithLifecycle()
    val (text, actionable) = when (val s = status) {
        UpdateStatus.Idle -> INSTALLED to false
        UpdateStatus.Checking -> stringResource(R.string.update_checking) to false
        UpdateStatus.UpToDate -> stringResource(R.string.update_up_to_date, INSTALLED) to false
        is UpdateStatus.Available -> stringResource(R.string.update_available, s.release.label) to true
        is UpdateStatus.Downloading -> stringResource(R.string.update_downloading, (s.fraction * 100).roundToInt().coerceIn(0, 99)) to false
        is UpdateStatus.Ready ->
            if (updater.silentAllowed()) stringResource(R.string.update_next_launch, s.release.label) to false
            else stringResource(R.string.update_install, s.release.label) to true
        is UpdateStatus.Installing -> stringResource(R.string.update_installing) to false
        is UpdateStatus.Failed -> stringResource(
            when (s.what) {
                Failure.CHECK -> R.string.update_failed_check
                Failure.DOWNLOAD -> R.string.update_failed_download
                Failure.DAMAGED -> R.string.update_failed_damaged
                Failure.INSTALL -> R.string.update_failed_install
            },
        ) to true
    }
    // The check icon spins while the updater is busy.
    val busy = status is UpdateStatus.Checking || status is UpdateStatus.Downloading || status is UpdateStatus.Installing
    val download = status is UpdateStatus.Available || status is UpdateStatus.Ready
    val turn = remember { Animatable(0f) }
    LaunchedEffect(busy) {
        if (busy) {
            while (true) turn.animateTo(turn.value + 360f, tween(900, easing = LinearEasing))
        } else {
            // Finishes the turn instead of stopping askew.
            val rest = ceil(turn.value / 360f) * 360f
            if (rest != turn.value) turn.animateTo(rest, tween(300))
        }
    }
    SettingsRow(
        stringResource(R.string.update_version),
        onClick = updater::act,
        trailing = {
            VersionText(text, if (actionable) colors.primary else colors.mutedForeground)
            Box(Modifier.size(30.dp).background(colors.muted, CircleShape), contentAlignment = Alignment.Center) {
                AppIcon(
                    if (download) R.drawable.ic_download else R.drawable.ic_refresh,
                    modifier = Modifier.graphicsLayer { rotationZ = if (download) 0f else turn.value },
                    tint = if (actionable || download) colors.primary else colors.foreground,
                    size = 15.dp,
                    description = stringResource(R.string.update_check),
                )
            }
        },
    )
}
