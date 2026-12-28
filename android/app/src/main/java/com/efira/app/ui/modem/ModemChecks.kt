package com.efira.app.ui.modem

import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.efira.app.EfiraApp
import com.efira.app.R
import com.efira.app.modem.DebugArchive
import com.efira.app.modem.Forcing
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.RootAccess
import com.efira.app.modem.qc.RootFailure
import com.efira.app.modem.shizuku.ShizukuAccess
import com.efira.app.modem.shizuku.ShizukuForcing
import com.efira.app.modem.shizuku.ShizukuForcing.Phase
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.BtnSize
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.settings.SetDialog
import com.efira.app.ui.settings.Spinner
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

/**
 * True when something blocks reading the modem: root refused or absent with no Shizuku in its place ([lent]), or no modem
 * the helpers support.
 */
internal fun checksFail(access: RootAccess, problem: RootFailure?, heldByRoot: Boolean = false, lent: Boolean = false): Boolean =
    !lent && (access == RootAccess.NO_SU || access == RootAccess.DENIED) || problem?.reason.let {
        // A Pixel's MediaTek modem is locked with root and read without it: the best available.
        it == RootFailure.Reason.NO_HELPER && !heldByRoot || it?.passing == true
    }

/** NOTE: works, but not fully; SKIP: not needed or not possible to tell. */
internal enum class Mark { PASS, NOTE, FAIL, WAIT, SKIP }

/** How far Shizuku is from lending the app its identity. */
internal enum class ShizukuNow {
    NOT_INSTALLED, NOT_RUNNING, NOT_ALLOWED, ALLOWED;

    companion object {
        fun read(context: Context): ShizukuNow = when {
            ShizukuAccess.allowed() -> ALLOWED
            ShizukuAccess.running() -> NOT_ALLOWED
            ShizukuAccess.managerVersion(context) != null -> NOT_RUNNING
            else -> NOT_INSTALLED
        }
    }
}

/** Root and Shizuku stand in for each other: a missing root fails only where it was refused and Shizuku does not help. */
internal fun rootMark(access: RootAccess, shizuku: ShizukuNow): Mark = when (access) {
    RootAccess.GRANTED -> Mark.PASS
    RootAccess.UNKNOWN -> Mark.WAIT
    RootAccess.DENIED -> if (shizuku == ShizukuNow.ALLOWED) Mark.SKIP else Mark.FAIL
    RootAccess.NO_SU -> Mark.SKIP
}

/** [rootServes]: root is granted, and the modem is read or locked with it. */
internal fun shizukuMark(access: RootAccess, shizuku: ShizukuNow, rootServes: Boolean): Mark = when {
    shizuku == ShizukuNow.ALLOWED -> Mark.PASS
    access == RootAccess.UNKNOWN -> Mark.WAIT
    access == RootAccess.GRANTED && rootServes -> Mark.SKIP
    else -> Mark.FAIL
}

/** Whether [said], why the locks were not read, tells only where the engineering menu stopped ([com.efira.app.modem.sec.EngMenu]). */
internal fun menuTalk(said: String): Boolean = said.startsWith("the menu ")

/** What Android and Shizuku allow now. [missing]: the first of the app's permissions not granted. */
private data class AccessNow(val shizuku: ShizukuNow, val missing: ModemAccess?, val locationOff: Boolean) {
    companion object {
        fun read(context: Context) = AccessNow(
            ShizukuNow.read(context),
            ModemAccess.listed().firstOrNull { it.android && !it.granted(context) },
            context.getSystemService(LocationManager::class.java)?.let { !LocationManagerCompat.isLocationEnabled(it) } == true,
        )
    }
}

/** Polled while on screen: location, the battery's exemption and access given in Shizuku's own app reach no listener here. */
@Composable
private fun accessNow(): AccessNow {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState(remember { AccessNow.read(context) }, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                value = withContext(Dispatchers.Default) { AccessNow.read(context) }
                delay(ACCESS_POLL_MS)
            }
        }
    }.value
}

private const val ACCESS_POLL_MS = 1_000L

private class CheckAction(val label: String, val run: () -> Unit)

/** [steps]: what is left to do, under the texts. */
private class Check(
    val title: String,
    val mark: Mark,
    val status: String,
    val detail: String? = null,
    val action: CheckAction? = null,
    val steps: (@Composable (Modifier) -> Unit)? = null,
)

/** The checks in order; [modem] and [forcing] are those a debug archive explains. */
private class Checks(val root: Check, val shizuku: Check, val modem: Check, val forcing: Check, val permissions: Check) {
    val all get() = listOf(root, shizuku, modem, forcing, permissions)
    val archiveHelps get() = modem.mark == Mark.FAIL || forcing.mark == Mark.FAIL
    val settled get() = modem.mark != Mark.WAIT && forcing.mark != Mark.WAIT
}

/** Checks everything anew; each call of the result counts as a try ([rememberChecks]). */
@Composable
private fun rememberRecheck(modem: ModemMonitor, tried: () -> Unit): () -> Unit {
    val scope = rememberCoroutineScope()
    return {
        modem.recheckRoot()
        // A failed connection stays failed until connected anew; anything else is only looked at.
        if (modem.shizuku.status.value.phase == Phase.FAILED) scope.launch { modem.shizuku.connect() } else modem.shizuku.probe()
        tried()
    }
}

@Composable
internal fun SourceChecks(services: EfiraApp.Services, source: SourceKind?, slot: Int?, onDismiss: () -> Unit) {
    var tries by remember { mutableIntStateOf(0) }
    val checks = rememberChecks(services, source, slot, tries)
    val recheck = rememberRecheck(services.modem) { tries++ }
    // Kept while everything is checked again, so it does not fold away and come back.
    var archive by remember { mutableStateOf(false) }
    LaunchedEffect(checks.archiveHelps, checks.settled) { if (checks.archiveHelps) archive = true else if (checks.settled) archive = false }
    SetDialog(stringResource(R.string.modem_checks_title), null, onDismiss, footer = {
        Column {
            SetButton(stringResource(R.string.modem_check_again), recheck, Modifier.fillMaxWidth(), kind = BtnKind.OUTLINE, icon = R.drawable.ic_refresh)
            Reveal(Unit.takeIf { archive }) { Column { DebugArchiveButton(services) } }
        }
    }) {
        CheckRows(checks)
    }
}

@Composable
internal fun SourceChecksList(services: EfiraApp.Services, source: SourceKind?, slot: Int?, below: Dp = 0.dp) {
    var tries by remember { mutableIntStateOf(0) }
    val recheck = rememberRecheck(services.modem) { tries++ }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        CheckRows(rememberChecks(services, source, slot, tries))
        SetButton(stringResource(R.string.modem_check_again), recheck, Modifier.fillMaxWidth(), kind = BtnKind.OUTLINE, icon = R.drawable.ic_refresh)
        Column { DebugArchiveButton(services, below) }
    }
}

/**
 * Builds the debug archive (with root, system logs too: [DebugArchive]) on [trigger]; the file is saved or shared only
 * on request. Its parts bring their own 8 dp gaps, so the parent Column must have none. [below]: room under the buttons
 * kept in view when they are scrolled to (a floating bar over the page).
 */
@Composable
internal fun DebugArchiveButton(
    services: EfiraApp.Services,
    below: Dp = 0.dp,
    trigger: @Composable (text: String, loading: Boolean, onClick: () -> Unit) -> Unit = { text, loading, onClick ->
        SetButton(text, onClick, Modifier.fillMaxWidth(), kind = BtnKind.OUTLINE, icon = R.drawable.ic_bug, loading = loading)
    },
) {
    val context = LocalContext.current
    val colors = appColors
    val scope = rememberCoroutineScope()
    /** The step being collected; null when idle. */
    val making by DebugArchive.Now.making.collectAsStateWithLifecycle()
    val made by DebugArchive.Now.made.collectAsStateWithLifecycle()
    val failure by DebugArchive.Now.failure.collectAsStateWithLifecycle()
    /** Outcome of the last save, and whether it failed. */
    var saved by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val note = failure?.let { context.getString(R.string.debug_archive_failed, it.message ?: it.javaClass.simpleName) to true } ?: saved
    val saveAs = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val archive = made
        if (uri == null || archive == null) return@rememberLauncherForActivityResult
        scope.launch {
            val failure = withContext(Dispatchers.IO) {
                runCatching {
                    val out = context.contentResolver.openOutputStream(uri, "w") ?: throw IOException("the place cannot be written")
                    out.use { stream -> archive.file.inputStream().use { it.copyTo(stream) } }
                }.exceptionOrNull()
            }
            saved = if (failure == null) {
                (savedFolder(uri)?.let { context.getString(R.string.debug_archive_saved_in, it) } ?: context.getString(R.string.debug_archive_saved)) to false
            } else {
                context.getString(R.string.debug_archive_save_failed, failure.message ?: failure.javaClass.simpleName) to true
            }
        }
    }

    trigger(
        stringResource(if (making != null) R.string.debug_archive_making else R.string.debug_archive),
        making != null,
        {
            saved = null
            val app = context.applicationContext
            DebugArchive.Now.collect((app as EfiraApp).scope, DebugArchive(app, services.modem))
        },
    )
    Reveal(making?.takeIf { it.isNotEmpty() }) { Text(it, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 2.dp)) }
    Reveal(made) { archive ->
        Column(Modifier.padding(horizontal = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(archive.name, style = AppType.xs, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                (if (archive.size < 1_048_576) "${(archive.size + 1023) / 1024} KB" else String.format(Locale.US, "%.1f MB", archive.size / 1_048_576.0)) + " · " +
                    stringResource(if (archive.root) R.string.debug_archive_root else R.string.debug_archive_no_root),
                style = AppType.xs, color = colors.mutedForeground,
            )
        }
    }
    Reveal(note) { (text, failed) -> Text(text, style = AppType.xs, color = if (failed) colors.destructive else colors.emerald, modifier = Modifier.padding(horizontal = 2.dp)) }
    val buttons = remember { BringIntoViewRequester() }
    val buttonsSize = remember { Kept<IntSize>() }
    val belowPx = with(LocalDensity.current) { below.toPx() }
    LaunchedEffect(made) {
        if (made == null) return@LaunchedEffect
        // After the buttons have expanded: their full height is known and the page can scroll that far.
        delay(REVEAL_MS.toLong())
        val size = buttonsSize.value ?: return@LaunchedEffect
        buttons.bringIntoView(Rect(0f, 0f, size.width.toFloat(), size.height + belowPx))
    }
    Reveal(made, Modifier.bringIntoViewRequester(buttons).onSizeChanged { buttonsSize.value = it }) { archive ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SetButton(stringResource(R.string.debug_archive_save), { saveAs.launch(archive.name) }, Modifier.weight(1f), kind = BtnKind.OUTLINE, icon = R.drawable.ic_floppy)
            SetButton(stringResource(R.string.debug_archive_share), { shareArchive(context, archive) }, Modifier.weight(1f), kind = BtnKind.OUTLINE, icon = R.drawable.ic_share)
        }
    }
}

private const val REVEAL_MS = 220

/** A value kept across recompositions without being state: reading it triggers nothing. */
private class Kept<T : Any> {
    var value: T? = null
}

/** [content] of [value] 8 dp below the previous part, expanding and fading in while [value] is set, collapsing when it is null. */
@Composable
private fun <T : Any> Reveal(value: T?, modifier: Modifier = Modifier, content: @Composable (T) -> Unit) {
    val kept = remember { Kept<T>() }
    if (value != null) kept.value = value
    val shown = kept.value
    AnimatedVisibility(
        value != null,
        enter = expandVertically(tween(REVEAL_MS), expandFrom = Alignment.Top) + fadeIn(tween(REVEAL_MS)),
        exit = shrinkVertically(tween(REVEAL_MS), shrinkTowards = Alignment.Top) + fadeOut(tween(REVEAL_MS)),
    ) {
        if (shown != null) Box(modifier.padding(top = 8.dp)) { content(shown) }
    }
}

private fun shareArchive(context: Context, archive: DebugArchive.Result) {
    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", archive.file)
    val send = Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, archive.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** A saved document's folder in readable form ("Download", "Documents/logs"), when the provider exposes it. */
internal fun savedFolder(uri: Uri): String? {
    val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull().orEmpty()
    id.substringAfter(':', "").takeIf { '/' in it }?.let { path ->
        return path.removePrefix("/storage/emulated/0/").substringBeforeLast('/').ifEmpty { null }
    }
    // The Downloads provider names its documents by number only.
    return if (uri.authority == "com.android.providers.downloads.documents") "Download" else null
}

/**
 * Prerequisite checks: root or Shizuku in its place, a modem the helpers support (Qualcomm QMI and DIAG, Shannon's
 * diagnostic monitor), forcing, and Android's permissions. Forcing is checked by reading the lock state only. Each
 * increment of [tries] reads it anew.
 */
@Composable
private fun rememberChecks(services: EfiraApp.Services, source: SourceKind?, slot: Int?, tries: Int): Checks {
    val modem = services.modem
    val access by modem.rootAccess.collectAsStateWithLifecycle()
    val problem by modem.rootProblem.collectAsStateWithLifecycle()
    val held by modem.forcing.collectAsStateWithLifecycle()
    var forcingError by remember { mutableStateOf<String?>(null) }
    // Forcing is read wherever the app can lock the modem (MediaTek too, whose log isn't decoded yet); without root
    // through Shizuku once connected (the modem page connects when access was granted before).
    val rooted = modem.forcibleWithRoot(source)
    val shizuku by modem.shizuku.status.collectAsStateWithLifecycle()
    val viaShizuku = source != null && !rooted
    val shizukuReady = viaShizuku && shizuku.phase == Phase.READY
    LaunchedEffect(rooted, shizukuReady, slot, tries) {
        forcingError = null
        if (!(rooted || shizukuReady) || slot == null || slot < 0 || slot in held) return@LaunchedEffect
        val result = modem.force(slot)
        if (result.state == null) forcingError = result.error ?: "—"
    }
    val now = accessNow()
    return Checks(
        rootCheck(access, now.shizuku),
        shizukuCheck(modem, access, now.shizuku, rooted),
        modemCheck(services, source, access, problem, now.shizuku),
        forcingCheck(
            access, viaShizuku, shizuku, readable = (rooted || shizukuReady) && slot != null && slot >= 0,
            state = slot?.let { held[it] }, error = forcingError,
        ),
        permissionsCheck(services, now),
    )
}

@Composable
private fun rootCheck(access: RootAccess, shizuku: ShizukuNow): Check {
    val title = stringResource(R.string.modem_check_root)
    val mark = rootMark(access, shizuku)
    return when (access) {
        RootAccess.GRANTED -> Check(title, mark, stringResource(R.string.modem_check_root_granted))
        RootAccess.DENIED -> Check(title, mark, stringResource(R.string.modem_check_root_refused), stringResource(R.string.modem_check_root_allow))
        RootAccess.NO_SU -> Check(title, mark, stringResource(R.string.modem_check_root_none), stringResource(R.string.modem_check_root_ask))
        RootAccess.UNKNOWN -> Check(title, mark, stringResource(R.string.modem_check_waiting))
    }
}

@Composable
private fun shizukuCheck(modem: ModemMonitor, access: RootAccess, shizuku: ShizukuNow, rootServes: Boolean): Check {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val title = stringResource(R.string.modem_access_shizuku)
    val mark = shizukuMark(access, shizuku, rootServes)
    if (mark == Mark.PASS) return Check(title, mark, stringResource(R.string.modem_access_granted))
    if (mark == Mark.WAIT) return Check(title, mark, stringResource(R.string.modem_check_waiting))
    val optional = mark == Mark.SKIP
    if (optional && !ModemAccess.SHIZUKU.needed()) return Check(title, mark, stringResource(R.string.modem_check_shizuku_unneeded))
    val (status, detail) = when (shizuku) {
        ShizukuNow.NOT_INSTALLED -> stringResource(R.string.modem_check_shizuku_none) to stringResource(R.string.modem_check_shizuku_none_text)
        ShizukuNow.NOT_RUNNING -> stringResource(R.string.modem_access_not_running) to
            // Wireless debugging came with Android 11.
            stringResource(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) R.string.modem_check_shizuku_stopped_text else R.string.modem_check_shizuku_stopped_adb)
        // MIUI and HyperOS block adb grants until their own switch is on, so Shizuku can't allow the app.
        else -> stringResource(R.string.modem_check_not_allowed) to if (Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)) stringResource(R.string.shizuku_xiaomi) else null
    }
    val action = when (shizuku) {
        ShizukuNow.NOT_INSTALLED -> CheckAction(stringResource(R.string.modem_access_install)) { openShizukuStore(context) }
        ShizukuNow.NOT_RUNNING -> CheckAction(stringResource(R.string.modem_check_open)) { openShizuku(context) }
        else -> CheckAction(stringResource(R.string.modem_access_allow)) {
            scope.launch {
                when (ShizukuAccess.request()) {
                    ShizukuAccess.Asked.ALLOWED -> modem.shizuku.connect()
                    ShizukuAccess.Asked.TOO_OLD -> openShizukuStore(context)
                    // No prompt came up: access is given in Shizuku's own app.
                    ShizukuAccess.Asked.DENIED_FOR_GOOD, ShizukuAccess.Asked.UNANSWERED -> openShizuku(context)
                    ShizukuAccess.Asked.NOT_RUNNING, ShizukuAccess.Asked.DENIED -> Unit
                }
            }
        }
    }
    return if (optional) Check(title, mark, stringResource(R.string.modem_check_shizuku_optional), stringResource(R.string.modem_check_shizuku_optional_text), action)
    else Check(title, mark, status, detail, action)
}

@Composable
private fun modemCheck(services: EfiraApp.Services, source: SourceKind?, access: RootAccess, problem: RootFailure?, shizuku: ShizukuNow): Check {
    val modem = services.modem
    val title = stringResource(R.string.modem_check_modem)
    val way by modem.noRootWay.collectAsStateWithLifecycle()
    val rootless = access == RootAccess.DENIED || access == RootAccess.NO_SU
    val wayNow = way?.takeIf { rootless && shizuku == ShizukuNow.ALLOWED }?.let { noRootNow(services, it) }
    return when {
        // The modem's log out of the files of the phone's logger, through Shizuku.
        source == SourceKind.MEDIATEK && modem.readsWithoutRoot -> Check(title, Mark.PASS, stringResource(R.string.modem_source_mediatek_shizuku), wayNow?.words)
        (source == SourceKind.QUALCOMM || source == SourceKind.SHANNON) && modem.readsWithoutRoot ->
            Check(title, Mark.PASS, stringResource(if (source == SourceKind.QUALCOMM) R.string.modem_source_qualcomm_shizuku else R.string.modem_source_shannon_shizuku), wayNow?.words)
        // Without root, the shell-user data (carriers, sessions, events) comes with the cells.
        source == SourceKind.SHIZUKU -> Check(
            title, Mark.PASS, stringResource(R.string.modem_source_shizuku),
            when {
                wayNow == null -> stringResource(R.string.modem_check_shell_text)
                wayNow.on -> wayNow.words
                else -> stringResource(if (way?.log == true) R.string.modem_check_log_off else R.string.modem_check_service_off)
            },
            wayNow?.takeIf { !it.on }?.let { CheckAction(stringResource(R.string.mtk_log_turn_on), it.turnOn) },
            wayNow?.steps,
        )
        // A Pixel's MediaTek modem: locked with root, read without it.
        modem.heldByRoot -> Check(title, Mark.PASS, "MediaTek · Not tested", problem?.message)
        source == SourceKind.ANDROID && rootless -> Check(title, Mark.NOTE, stringResource(R.string.modem_check_android_only), stringResource(R.string.modem_check_android_only_text))
        access != RootAccess.GRANTED -> Check(title, Mark.SKIP, stringResource(R.string.modem_check_skipped))
        source == SourceKind.QUALCOMM -> Check(title, Mark.PASS, "Qualcomm", modem.diagProblem?.let { "DIAG: $it" })
        source == SourceKind.SHANNON -> Check(title, Mark.PASS, "Shannon (Exynos)", modem.shannonFirmware)
        source == SourceKind.MEDIATEK -> modem.mediatekStatus.let { status ->
            Check(
                title, Mark.PASS, "MediaTek",
                status?.let { it.error.ifEmpty { if (it.mode == "monitor") "md_monitor · EM ${it.engineering}, signalling ${it.signalling}" else "log ${it.mode}, ${it.bytes} B" } },
            )
        }
        source == SourceKind.UNISOC -> Check(
            title, Mark.PASS, stringResource(R.string.modem_source_unisoc_untested),
            listOfNotNull(
                modem.unisocStatus?.let { it.error.ifEmpty { listOf(it.mode, it.firmware).filter(String::isNotEmpty).joinToString(" · ") } }?.ifEmpty { null },
                modem.shellStatus,
            ).joinToString("; ").ifEmpty { null },
        )
        problem?.reason == RootFailure.Reason.NO_HELPER -> Check(title, Mark.FAIL, stringResource(R.string.modem_check_modem_none), problem.message)
        problem?.reason == RootFailure.Reason.BUSY -> Check(title, Mark.FAIL, stringResource(R.string.modem_check_modem_busy), problem.message)
        problem?.reason == RootFailure.Reason.LOST -> Check(title, Mark.WAIT, stringResource(R.string.modem_check_modem_lost), problem.message)
        problem?.reason == RootFailure.Reason.SILENT -> Check(title, Mark.WAIT, stringResource(R.string.modem_check_modem_silent), problem.message)
        else -> Check(title, Mark.WAIT, stringResource(R.string.modem_check_waiting))
    }
}

/** [readable]: a way to the locks is open; [error]: why reading them through it failed. */
@Composable
private fun forcingCheck(access: RootAccess, viaShizuku: Boolean, shizuku: ShizukuForcing.Status, readable: Boolean, state: Forcing?, error: String?): Check {
    val title = stringResource(R.string.modem_check_forcing)
    val failed = stringResource(R.string.modem_check_forcing_failed)
    val waiting = stringResource(R.string.modem_check_waiting)
    return when {
        viaShizuku && shizuku.phase != Phase.READY -> when (shizuku.phase) {
            Phase.IDLE, Phase.CONNECTING -> Check(title, Mark.WAIT, waiting)
            Phase.UNSUPPORTED -> Check(title, Mark.SKIP, failed, stringResource(R.string.shizuku_unsupported))
            Phase.FAILED -> Check(title, Mark.FAIL, failed, shizuku.detail)
            else -> Check(title, Mark.SKIP, stringResource(if (access == RootAccess.GRANTED) R.string.modem_check_forcing_needs_shizuku else R.string.modem_check_forcing_needs))
        }
        !readable -> Check(title, Mark.SKIP, stringResource(R.string.modem_check_skipped))
        state != null -> Check(title, Mark.PASS, stringResource(R.string.modem_check_forcing_ok), listOfNotNull(state.via, state.summary().ifEmpty { null }).joinToString(" · ").ifEmpty { null })
        // A limit of that way, not a failure.
        error != null && (1..2).any { error == stringResource(R.string.shizuku_mtk_main_only, it) } -> Check(title, Mark.NOTE, failed, error)
        error != null -> Check(title, Mark.FAIL, failed, if (menuTalk(error)) stringResource(R.string.modem_check_forcing_menu) else error)
        else -> Check(title, Mark.WAIT, waiting)
    }
}

/** One gap at a time, the one that hides the most first. */
@Composable
private fun permissionsCheck(services: EfiraApp.Services, now: AccessNow): Check {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val title = stringResource(R.string.modem_check_permissions)
    var asked by remember { mutableStateOf(emptySet<ModemAccess>()) }
    val request = rememberAccessRequest(services) {}
    val missing = now.missing
    val blocks = missing == ModemAccess.LOCATION || missing == ModemAccess.PHONE
    if (now.locationOff && !blocks) return Check(
        title, Mark.FAIL, stringResource(R.string.modem_location_off_title), stringResource(R.string.modem_location_off_text),
        CheckAction(stringResource(R.string.modem_location_off_button)) {
            runCatching { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        },
    )
    if (missing == null) return Check(title, Mark.PASS, stringResource(R.string.modem_check_permissions_ok))
    val battery = missing == ModemAccess.BATTERY
    val action = if (missing in asked && missing.silenced(activity)) CheckAction(stringResource(R.string.modem_permission_settings)) { openAppSettings(context) }
    else CheckAction(stringResource(R.string.modem_access_allow)) {
        asked = asked + missing
        request(missing)
    }
    return Check(
        title, if (blocks) Mark.FAIL else Mark.NOTE,
        if (battery) stringResource(R.string.modem_check_battery) else stringResource(R.string.modem_check_permission_missing, stringResource(missing.title)),
        stringResource(if (battery) R.string.modem_check_battery_text else missing.text), action,
    )
}

@Composable
private fun CheckRows(checks: Checks) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        for (check in checks.all) CheckRow(check)
    }
}

private data class CheckText(val mark: Mark, val status: String, val detail: String?)

@Composable
private fun Mark.tint(): Color = when (this) {
    Mark.PASS -> appColors.emerald
    Mark.NOTE -> appColors.amber
    Mark.FAIL -> appColors.destructive
    Mark.WAIT, Mark.SKIP -> appColors.mutedForeground
}

@Composable
private fun CheckRow(check: Check) {
    val colors = appColors
    Column {
        Row(verticalAlignment = Alignment.Top) {
            Crossfade(check.mark, Modifier.padding(top = 1.dp, end = 10.dp), tween(REVEAL_MS), label = "mark") { mark ->
                Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                    when (mark) {
                        Mark.PASS -> AppIcon(R.drawable.ic_check_circle, tint = mark.tint(), size = 18.dp)
                        Mark.NOTE -> AppIcon(R.drawable.ic_alert_circle, tint = mark.tint(), size = 18.dp)
                        Mark.FAIL -> AppIcon(R.drawable.ic_cancel_circle, tint = mark.tint(), size = 18.dp)
                        Mark.SKIP -> AppIcon(R.drawable.ic_dashed_circle, tint = mark.tint(), size = 18.dp)
                        Mark.WAIT -> Spinner(mark.tint())
                    }
                }
            }
            Box(Modifier.weight(1f)) {
                // The button lies over the corner: taking width from the texts, it would shift them while it comes.
                var beside by remember { mutableIntStateOf(0) }
                val room = if (check.action != null) with(LocalDensity.current) { beside.toDp() } else 0.dp
                Column {
                    Text(check.title, style = AppType.smMedium, color = colors.foreground, modifier = Modifier.padding(end = room))
                    AnimatedContent(
                        CheckText(check.mark, check.status, check.detail),
                        transitionSpec = { (fadeIn(tween(REVEAL_MS)) togetherWith fadeOut(tween(REVEAL_MS))).using(SizeTransform { _, _ -> tween(REVEAL_MS) }) }, label = "check",
                    ) { (mark, status, detail) ->
                        Column(Modifier.fillMaxWidth()) {
                            Text(status, style = AppType.sm, color = mark.tint(), modifier = Modifier.padding(end = room))
                            if (detail != null) Text(detail, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(top = 2.dp))
                        }
                    }
                }
                CheckButton(check.action, Modifier.align(Alignment.TopEnd)) { beside = it }
            }
        }
        check.steps?.invoke(Modifier.padding(start = 28.dp, top = 8.dp))
    }
}

/** Keyed by its label: the same button takes a new [CheckAction] on each recomposition. [wide]: its width with the gap before it, px. */
@Composable
private fun CheckButton(action: CheckAction?, modifier: Modifier = Modifier, wide: (Int) -> Unit) {
    val now by rememberUpdatedState(action)
    AnimatedContent(
        action?.label, modifier,
        transitionSpec = { (fadeIn(tween(REVEAL_MS)) togetherWith fadeOut(tween(REVEAL_MS))).using(null) },
        contentAlignment = Alignment.TopEnd, label = "action",
    ) { label ->
        if (label != null) SetButton(label, { now?.run?.invoke() }, Modifier.onSizeChanged { wide(it.width) }.padding(start = 10.dp), kind = BtnKind.OUTLINE, size = BtnSize.SM)
    }
}
