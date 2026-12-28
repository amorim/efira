package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.efira.app.EfiraApp
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.shizuku.NoRootWay
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.delay

/** Under Shizuku's line on the page of permissions: the modem read without root by [way], switched on there. */
@Composable
internal fun NoRootWayRow(services: EfiraApp.Services, way: NoRootWay) = when (way) {
    NoRootWay.MEDIATEK_LOG -> MediatekLogAccess(services.modem, services.settings)
    NoRootWay.SAMSUNG_LOG -> SamsungLogAccess(services.modem, services.settings)
    NoRootWay.SERVICE_MODE -> ServiceModeAccess(services.modem)
    NoRootWay.UNISOC_LOG -> UnisocLogAccess(services.modem)
    NoRootWay.MOTO_LOG -> MediatekLogAccess(services.modem, services.settings)
}

/**
 * A way without root for a line of the checks: whether it is switched on, how it goes in [words] (null while off), and what
 * is left for the person to do in [steps], empty when there is nothing.
 */
internal class NoRootNow(val on: Boolean, val words: String?, val turnOn: () -> Unit, val steps: @Composable (Modifier) -> Unit)

@Composable
internal fun noRootNow(services: EfiraApp.Services, way: NoRootWay): NoRootNow = when (way) {
    NoRootWay.SAMSUNG_LOG -> samsungLogNow(services.modem, services.settings)
    NoRootWay.MEDIATEK_LOG, NoRootWay.MOTO_LOG -> mediatekLogNow(services.modem, services.settings)
    NoRootWay.SERVICE_MODE -> serviceModeNow(services.modem)
    NoRootWay.UNISOC_LOG -> {
        val now = unisocLogNow(services.modem)
        NoRootNow(
            on = true,
            words = when {
                now.reads -> stringResource(R.string.mtk_log_reading)
                now.problem != null -> stringResource(R.string.mtk_log_problem, now.problem)
                else -> stringResource(R.string.mtk_log_starting)
            },
            turnOn = {},
        ) {}
    }
}

/** How following UNISOC's logger goes; [problem] in the reader's words. */
private data class UnisocLogNow(val reads: Boolean, val problem: String?)

@Composable
private fun unisocLogNow(modem: ModemMonitor): UnisocLogNow {
    fun now() = UnisocLogNow(modem.shellSignalling, modem.unisocLogStatus?.removePrefix("UNISOC log: ").takeUnless { modem.shellSignalling })
    return produceState(now(), modem) {
        while (true) {
            value = now()
            delay(1_000)
        }
    }.value
}

/** UNISOC's logger is followed without a switch: only how that goes. */
@Composable
private fun UnisocLogAccess(modem: ModemMonitor) {
    val state = unisocLogNow(modem)
    AccessLine(
        R.drawable.ic_wave_square, stringResource(R.string.mtk_log_title), stringResource(R.string.modem_access_unisoc_log), lit = state.reads, onClick = null,
        below = {
            AnimatedContent(
                state, Modifier.padding(top = 4.dp),
                transitionSpec = { (fadeIn(tween(ANIM_MS)) togetherWith fadeOut(tween(ANIM_MS))).using(SizeTransform { _, _ -> tween(ANIM_MS) }) }, label = "unisoc-log",
            ) { (reads, problem) ->
                val colors = appColors
                when {
                    reads -> Text(stringResource(R.string.mtk_log_reading), style = AppType.xs, color = colors.emerald)
                    problem != null -> Text(stringResource(R.string.mtk_log_problem, problem), style = AppType.xs, color = colors.amber)
                    else -> Text(stringResource(R.string.mtk_log_starting), style = AppType.xs, color = colors.mutedForeground)
                }
            }
        },
    ) {
        AnimatedContent(state.reads, transitionSpec = { fadeIn(tween(ANIM_MS)) togetherWith fadeOut(tween(ANIM_MS)) }, label = "unisoc-mark") { reads ->
            if (reads) AppIcon(R.drawable.ic_check_circle, tint = appColors.emerald, size = 22.dp)
            else AppIcon(R.drawable.ic_dashed_circle, tint = appColors.mutedForeground.copy(alpha = 0.6f), size = 22.dp)
        }
    }
}

private const val ANIM_MS = 220
