package com.efira.app.ui.settings

import android.content.Intent
import android.net.Uri
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.EfiraApp
import com.efira.app.R
import com.efira.app.modem.SimControl
import com.efira.app.modem.shizuku.ShizukuAccess
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.modem.DebugArchiveButton
import com.efira.app.ui.modem.SourceChecks
import com.efira.app.ui.modem.checksFail
import com.efira.app.ui.splash.EfiraLogo
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/** Settings footer, [below] it the room for the floating bar. Its requirements check and debug archive come from ui/modem/ModemChecks.kt. */
@Composable
internal fun SettingsFooter(services: EfiraApp.Services, below: Dp) {
    val colors = appColors
    val context = LocalContext.current
    val access by services.modem.rootAccess.collectAsStateWithLifecycle()
    val problem by services.modem.rootProblem.collectAsStateWithLifecycle()
    // Its phase changes as Shizuku starts, stops or lets the app in.
    val shizuku by services.modem.shizuku.status.collectAsStateWithLifecycle()
    val lent = remember(shizuku.phase, access) { ShizukuAccess.allowed() }
    var checks by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        EfiraLockup(Modifier.width(112.dp))
        // Gaps next to the links include their 10 × 6 dp padding.
        Spacer(Modifier.height(8.dp))
        FooterLink(stringResource(R.string.set_site)) {
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://efira.app/")).addCategory(Intent.CATEGORY_BROWSABLE))
            }
        }
        Column(
            Modifier.widthIn(max = 320.dp).fillMaxWidth().padding(top = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            DebugArchiveButton(services, below) { text, making, onClick ->
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    FooterLink(
                        stringResource(R.string.modem_checks), R.drawable.ic_alert_circle,
                        iconTint = if (checksFail(access, problem, services.modem.heldByRoot, lent)) colors.amber else colors.mutedForeground,
                    ) { checks = true }
                    FooterLink(text, R.drawable.ic_bug, busy = making, onClick = onClick)
                }
            }
        }
    }
    if (checks) RequirementsDialog(services) { checks = false }
}

/** Checks for the data SIM, or for the first SIM in the reading if that one is missing (as the modem page does). */
@Composable
private fun RequirementsDialog(services: EfiraApp.Services, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val state = services.modem.state.collectAsStateWithLifecycle()
    val dataSlot = remember(context) { SimControl.dataSlot(context) }
    // Only the source, so the dialog doesn't recompose on every reading.
    val source by remember { derivedStateOf { state.value.source } }
    val slot by remember(dataSlot) {
        derivedStateOf {
            val slots = state.value.sims.map { it.sim.slot }
            dataSlot?.takeIf { it in slots } ?: slots.firstOrNull()
        }
    }
    SourceChecks(services, source, slot, onDismiss)
}

/**
 * The logo as the launch animation ends (ui/splash), in the app theme's colours rather than the launch screen's, so it
 * follows the theme picked in the app, not only the phone's.
 */
@Composable
private fun EfiraLockup(modifier: Modifier = Modifier) {
    val colors = appColors
    val tilde = remember { PathParser().parsePathString(EfiraLogo.TILDE).toPath() }
    val letters = remember { EfiraLogo.LETTERS.map { PathParser().parsePathString(it).toPath() } }
    val width = EfiraLogo.RIGHT - EfiraLogo.LEFT
    val height = EfiraLogo.BOTTOM - EfiraLogo.TOP
    Canvas(modifier.aspectRatio(width / height).semantics { contentDescription = "Efira" }) {
        val unit = size.width / width
        scale(unit, unit, Offset.Zero) {
            translate(-EfiraLogo.LEFT, -EfiraLogo.TOP) {
                translate(EfiraLogo.TILDE_X, EfiraLogo.TILDE_Y) {
                    scale(EfiraLogo.TILDE_SCALE, EfiraLogo.TILDE_SCALE, Offset.Zero) { drawPath(tilde, colors.primary) }
                }
                for (letter in letters) drawPath(letter, colors.foreground)
            }
        }
    }
}

/** A footer action with an optional [icon]; shrinks slightly while pressed. */
@Composable
private fun FooterLink(
    text: String,
    @DrawableRes icon: Int? = null,
    iconTint: Color = appColors.mutedForeground,
    busy: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = appColors
    Row(
        Modifier.pressable(onClick, enabled = !busy, shape = RoundedCornerShape(8.dp), pressedScale = 0.97f).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (busy) Spinner(colors.mutedForeground, 12.dp)
        else if (icon != null) AppIcon(icon, tint = iconTint, size = 14.dp)
        Text(text, style = AppType.xsMedium, color = colors.mutedForeground)
    }
}
