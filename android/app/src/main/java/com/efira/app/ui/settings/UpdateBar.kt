package com.efira.app.ui.settings

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.BuildConfig
import com.efira.app.EfiraApp
import com.efira.app.R
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.modem.PopupStash
import com.efira.app.ui.modem.StashPlace
import com.efira.app.ui.modem.StashedPopup
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import com.efira.app.update.Release
import com.efira.app.update.UpdateStatus
import com.efira.app.update.Updater
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/*
 * Offers an update in a bar over the modem pages rather than a dialog. Downloading needs a tap when automatic downloads
 * are off or roaming. Updater.restartNow closes the modem log cleanly, continues it in the next one and reopens the app
 * in the new build. Dismissing hides the bar for this run; a downloaded build still installs at the close or the next
 * start. Nothing ever installs under the app in use.
 */

/**
 * The build to offer: downloaded (or installing, or failed to) or waiting for a tap. None while a speed test or script runs:
 * a restart would end them.
 */
@Composable
private fun offer(services: EfiraApp.Services): Release? {
    val updater = services.updater
    if (!updater.enabled) return null
    val status by updater.status.collectAsStateWithLifecycle()
    val restart by updater.restart.collectAsStateWithLifecycle()
    val waiting by updater.waiting.collectAsStateWithLifecycle()
    val busy by remember(services) {
        combine(services.speedTests.state, services.scripts.state) { speed, script -> speed.running || script.running }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(false)
    return offered(status, restart, waiting)?.takeIf { !busy }
}

/** Whether the bar shows: there is a build to offer, not dismissed. */
@Composable
internal fun updateBarShown(services: EfiraApp.Services): Boolean {
    val dismissed by services.updater.dismissed.collectAsStateWithLifecycle()
    val release = offer(services) ?: return false
    return release.code != dismissed
}

/** True while an update waits for an action (downloaded, or to fetch by a tap); drives the dot on the settings gear. */
@Composable
internal fun updateWaits(services: EfiraApp.Services): Boolean {
    val updater = services.updater
    if (!updater.enabled) return false
    val status by updater.status.collectAsStateWithLifecycle()
    val waiting by updater.waiting.collectAsStateWithLifecycle()
    return status is UpdateStatus.Ready || waiting != null
}

/** The build the bar is about: the one being restarted into, else the downloaded one, else the one waiting. */
private fun offered(status: UpdateStatus, restart: Updater.Restart?, waiting: Updater.Waiting?): Release? =
    restart?.release ?: (status as? UpdateStatus.Ready)?.release ?: waiting?.release

/** [shown]: from [updateBarShown]. [compact]: one line, while another bar (replay, speed test, scripts) is up. */
@Composable
internal fun UpdateBar(services: EfiraApp.Services, stash: PopupStash, shown: Boolean, place: StashPlace, compact: Boolean = false) {
    val updater = services.updater
    val status by updater.status.collectAsStateWithLifecycle()
    val restart by updater.restart.collectAsStateWithLifecycle()
    val waiting by updater.waiting.collectAsStateWithLifecycle()
    // Keeps the last release while the bar fades out after it is gone (installed or dismissed).
    val now = offered(status, restart, waiting)
    val last = remember { arrayOfNulls<Release>(1) }
    if (now != null) last[0] = now
    AnimatedVisibility(shown, com.efira.app.ui.shot.shotPopup(com.efira.app.ui.shot.ShotPopup.NEVER), enter = POPUP_ENTER, exit = POPUP_EXIT) {
        StashedPopup(
            stash, shown, place, stringResource(R.string.popup_back, stringResource(R.string.update_title)), R.drawable.ic_download,
        ) {
            (now ?: last[0])?.let { release -> UpdateBarContent(services, release, phaseOf(release, status, restart, waiting), compact) }
        }
    }
}

/** The bar's offer as a card of Settings, where a dismissed bar leaves it. [modifier] comes and goes with the card. */
@Composable
internal fun UpdateCard(services: EfiraApp.Services, modifier: Modifier = Modifier) {
    val updater = services.updater
    val status by updater.status.collectAsStateWithLifecycle()
    val restart by updater.restart.collectAsStateWithLifecycle()
    val waiting by updater.waiting.collectAsStateWithLifecycle()
    val now = offer(services)
    // Kept while the card goes.
    val last = remember { arrayOfNulls<Release>(1) }
    if (now != null) last[0] = now
    AnimatedVisibility(
        now != null,
        enter = expandVertically(tween(CARD_MS, easing = FastOutSlowInEasing)) + fadeIn(tween(CARD_MS)),
        exit = shrinkVertically(tween(CARD_MS, easing = FastOutSlowInEasing)) + fadeOut(tween(CARD_MS - 60)),
    ) {
        (now ?: last[0])?.let { release ->
            Box(modifier.border(1.dp, appColors.primary.copy(alpha = 0.35f), RoundedCornerShape(18.dp))) {
                Card(18.dp) { UpdateBarContent(services, release, phaseOf(release, status, restart, waiting), compact = false, card = true) }
            }
        }
    }
}

private const val CARD_MS = 240

/** State of the offered build. */
private sealed interface Phase {
    /** Needs a tap to download; [failed]: the last download failed. */
    data class Available(val roaming: Boolean, val failed: Boolean) : Phase
    data class Downloading(val fraction: Float) : Phase
    data object Ready : Phase
    data object Going : Phase
    data object Failed : Phase
}

private fun phaseOf(release: Release, status: UpdateStatus, restart: Updater.Restart?, waiting: Updater.Waiting?): Phase {
    restart?.takeIf { it.release.code == release.code }?.let { return if (it.failed) Phase.Failed else Phase.Going }
    return when {
        status is UpdateStatus.Ready && status.release.code == release.code -> Phase.Ready
        status is UpdateStatus.Downloading && status.release.code == release.code -> Phase.Downloading(status.fraction)
        status is UpdateStatus.Installing -> Phase.Going
        else -> Phase.Available(
            roaming = waiting?.roaming == true,
            failed = status is UpdateStatus.Failed && (status.what == com.efira.app.update.Failure.DOWNLOAD || status.what == com.efira.app.update.Failure.DAMAGED),
        )
    }
}

/** Content key for the hint: it crossfades between kinds, not on every download percent. */
private fun Phase.kind(): Int = when (this) {
    is Phase.Available -> if (failed) 1 else 0
    is Phase.Downloading -> 2
    Phase.Ready -> 3
    Phase.Going -> 4
    Phase.Failed -> 5
}

/** Content key for the button: downloading keeps the download button (it updates in place). */
private fun Phase.button(): Int = when (this) {
    is Phase.Available, is Phase.Downloading -> 0
    Phase.Ready, Phase.Going -> 1
    Phase.Failed -> 2
}

@Composable
private fun UpdateBarContent(services: EfiraApp.Services, release: Release, phase: Phase, compact: Boolean, card: Boolean = false) {
    val updater = services.updater
    val changes by updater.changes.collectAsStateWithLifecycle()
    // Notes of builds newer than this one up to the offered one, newest first; quiet builds have none. Notes under
    // this version name are already installed: a later quiet build carries them over with its number.
    val notes = remember(changes, release) {
        changes.filter { it.code > BuildConfig.VERSION_CODE && it.code <= release.code && it.name != BuildConfig.VERSION_NAME }.flatMap { it.notes }
    }
    var changelog by remember { mutableStateOf(false) }
    // Compact and full bars crossfade while the height animates.
    AnimatedContent(
        compact,
        transitionSpec = { fadeIn(tween(200, delayMillis = 60)) togetherWith fadeOut(tween(120)) using SizeTransform(clip = false) { _, _ -> tween(240) } },
        label = "update bar compact",
    ) { small ->
        if (small) {
            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Title(phase)
                Version(release, Modifier.weight(1f).padding(start = 8.dp, end = 8.dp))
                Action(services, phase, compact = true)
                Close(updater, release, phase)
            }
        } else {
            Column(Modifier.fillMaxWidth().animateContentSize(tween(220)).padding(start = if (card) 16.dp else 14.dp, end = 12.dp, top = if (card) 13.dp else 10.dp, bottom = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Title(phase)
                    Version(release, Modifier.weight(1f).padding(start = 8.dp))
                }
                if (notes.isNotEmpty()) Notes(notes, Modifier.padding(top = 4.dp)) { changelog = true }
                Hint(services, release, phase, Modifier.fillMaxWidth().padding(top = 8.dp), later = !card)
                Row(
                    Modifier.align(Alignment.End).padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!card) Later(updater, release, phase)
                    Action(services, phase, compact = false)
                }
            }
        }
    }
    if (changelog) WhatsNewDialog(changes) { changelog = false }
}

@Composable
private fun Title(phase: Phase) {
    val title = when (phase) {
        is Phase.Available, is Phase.Downloading -> R.string.update_bar_title_available
        Phase.Ready, Phase.Going -> R.string.update_bar_title
        Phase.Failed -> R.string.update_bar_title_failed
    }
    AnimatedContent(title, transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) }, label = "update bar title") { id ->
        Text(stringResource(id), style = AppType.smSemibold, color = appColors.foreground, maxLines = 1)
    }
}

@Composable
private fun Version(release: Release, modifier: Modifier) {
    Text(
        "v${release.name} (${release.code})",
        style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = appColors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

/** Dismisses the bar for this run; a downloaded build installs at the next start or close. Hidden while installing. */
@Composable
private fun Later(updater: Updater, release: Release, phase: Phase) {
    AnimatedVisibility(
        phase != Phase.Going,
        enter = fadeIn(tween(160)) + androidx.compose.animation.expandHorizontally(tween(200), expandFrom = Alignment.End),
        exit = fadeOut(tween(120)) + androidx.compose.animation.shrinkHorizontally(tween(200), shrinkTowards = Alignment.End),
    ) {
        AppButton(
            stringResource(if (phase == Phase.Failed) R.string.action_close else R.string.update_bar_later),
            { updater.dismiss(release) },
            kind = com.efira.app.ui.components.ButtonKind.GHOST,
            height = 36.dp,
            contentPadding = PaddingValues(horizontal = 14.dp),
        )
    }
}

/** The compact bar's dismiss, same as [Later]. Hidden while installing. */
@Composable
private fun Close(updater: Updater, release: Release, phase: Phase) {
    val closeable = phase != Phase.Going
    val closeAlpha by animateFloatAsState(if (closeable) 1f else 0f, tween(160), label = "update bar close")
    Box(
        Modifier
            .size(36.dp)
            .graphicsLayer { alpha = closeAlpha }
            .then(if (closeable) Modifier.pressable({ updater.dismiss(release) }, shape = CircleShape, pressedScale = 0.9f) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(R.drawable.ic_close, tint = appColors.mutedForeground, size = 18.dp, description = stringResource(R.string.action_close))
    }
}

@Composable
private fun Notes(notes: List<String>, modifier: Modifier = Modifier, onAll: () -> Unit) {
    val colors = appColors
    Column(modifier.padding(end = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        notes.take(SHOWN_NOTES).forEach { note ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("•", style = AppType.xs, color = colors.mutedForeground)
                Text(note, style = AppType.xs, color = colors.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
        }
        // Remaining notes and older builds: opens the full changelog.
        if (notes.size > SHOWN_NOTES) {
            Text(
                stringResource(R.string.update_bar_more, notes.size - SHOWN_NOTES),
                style = AppType.xsSemibold, color = colors.primary,
                modifier = Modifier
                    .pressable(onAll, shape = RoundedCornerShape(6.dp), pressedScale = 0.97f)
                    .padding(vertical = 2.dp),
            )
        }
    }
}

/** Status line: why it waits, download progress, what a restart does (and what [later] does), or the failure. */
@Composable
private fun Hint(services: EfiraApp.Services, release: Release, phase: Phase, modifier: Modifier, later: Boolean) {
    val colors = appColors
    val updater = services.updater
    val recording by services.modem.recording.collectAsStateWithLifecycle()
    // The download percent updates in place; other changes crossfade, each side drawing its own phase.
    AnimatedContent(
        phase, contentKey = { it.kind() },
        transitionSpec = { fadeIn(tween(180, delayMillis = 60)) togetherWith fadeOut(tween(120)) using SizeTransform(clip = true) },
        label = "update bar hint", modifier = modifier,
    ) { at ->
        val failedHere = at == Phase.Failed || (at is Phase.Available && at.failed)
        val hint = when (at) {
            is Phase.Available -> when {
                at.failed -> stringResource(R.string.update_bar_download_failed)
                at.roaming -> stringResource(R.string.update_bar_hint_roaming, sizeOf(release.size))
                else -> stringResource(R.string.update_bar_hint_manual, sizeOf(release.size))
            }
            is Phase.Downloading -> stringResource(R.string.update_downloading, (at.fraction * 100).toInt())
            Phase.Failed -> stringResource(R.string.update_bar_failed)
            Phase.Going -> stringResource(R.string.update_bar_going)
            // Where Android asks for install permission, its dialog comes first; the log keeps recording until it is
            // granted.
            Phase.Ready -> stringResource(
                when {
                    !updater.goesInQuietly -> R.string.update_bar_hint_ask
                    recording -> R.string.update_bar_hint_log
                    else -> R.string.update_bar_hint
                },
            ) + if (later) "\n" + stringResource(if (updater.goesInQuietly) R.string.update_bar_later_hint else R.string.update_bar_later_hint_ask) else ""
        }
        Text(
            hint, style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = if (failedHere) colors.destructive else colors.mutedForeground,
            maxLines = 3, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun Action(services: EfiraApp.Services, phase: Phase, compact: Boolean) {
    val updater = services.updater
    // Going has its own key: a width change is a crossfade with an unclipped, end-anchored size animation. A clipped
    // resize (animateContentSize) places the wider button at the start and cuts its end while the box grows.
    AnimatedContent(
        phase, contentKey = { if (it == Phase.Going) 3 else it.button() },
        contentAlignment = Alignment.CenterEnd,
        transitionSpec = { fadeIn(tween(180, delayMillis = 60)) togetherWith fadeOut(tween(120)) using SizeTransform(clip = false) { _, _ -> tween(200) } },
        label = "update bar action",
    ) { at ->
        when (at) {
            is Phase.Available, is Phase.Downloading -> AppButton(
                stringResource(R.string.update_bar_download),
                { updater.downloadNow() },
                icon = R.drawable.ic_download.takeIf { !compact },
                loading = at is Phase.Downloading,
                enabled = at is Phase.Available,
                height = 36.dp,
                iconGap = 8.dp,
                contentPadding = PaddingValues(horizontal = 14.dp),
            )
            Phase.Ready, Phase.Going -> AppButton(
                stringResource(if (at == Phase.Going) R.string.update_installing else R.string.update_bar_restart),
                { updater.restartNow() },
                icon = R.drawable.ic_refresh.takeIf { !compact },
                loading = at == Phase.Going,
                enabled = at == Phase.Ready,
                height = 36.dp,
                iconGap = 8.dp,
                contentPadding = PaddingValues(horizontal = 14.dp),
            )
            Phase.Failed -> Box(Modifier)
        }
    }
}

/** "18 MB", "7.5 MB". */
private fun sizeOf(bytes: Long): String {
    val mb = bytes / 1_000_000.0
    return if (mb < 10) String.format(java.util.Locale.ENGLISH, "%.1f MB", mb) else String.format(java.util.Locale.ENGLISH, "%.0f MB", mb)
}

/** Notes shown on the bar; the rest are behind a tap. */
private const val SHOWN_NOTES = 3

/** Matches ModemScreen's POPUP_ENTER / POPUP_EXIT; StashedPopup adds the fade itself. */
private val BAR_EASING = CubicBezierEasing(0f, 0f, 0.2f, 1f)
private val POPUP_ENTER = expandVertically(tween(260, easing = BAR_EASING), expandFrom = Alignment.Top, clip = false) +
    slideInVertically(tween(260, easing = BAR_EASING)) { it / 3 }
private val POPUP_EXIT = shrinkVertically(tween(200, easing = BAR_EASING), shrinkTowards = Alignment.Top, clip = false) +
    slideOutVertically(tween(200, easing = BAR_EASING)) { it / 3 }
