package com.efira.app.ui.modem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.qc.EfsKept
import com.efira.app.modem.qc.EfsOrder
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.Segment
import com.efira.app.ui.settings.Segmented
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.launch

/** The editor lock, owned by the page: closed whenever the page reopens; [asking] while the unlock warning shows. */
internal class EfsLock {
    var open by mutableStateOf(false)
    var asking by mutableStateOf(false)

    /** Closes an open lock, or asks before opening a closed one. */
    fun toggle() {
        if (open) open = false else asking = true
    }
}

/**
 * The file browser's position: folder, open file (one being [making] has nothing at its path yet), search and sort.
 * Owned by the page so switching views keeps it. [open] shows a file from elsewhere on the page (the RF front end
 * report) in the browser.
 */
internal class EfsPlace {
    var path by mutableStateOf("/")
    var file by mutableStateOf<String?>(null)
    var making by mutableStateOf(false)
    var query by mutableStateOf("")
    var order by mutableStateOf(EfsOrder.NAME)
    var showFiles by mutableStateOf(false)

    fun open(file: String) {
        path = file.substringBeforeLast('/').ifEmpty { "/" }
        this.file = file
        making = false
        query = ""
        showFiles = true
    }
}

/**
 * A change's outcome: [title] what was done, [error] why not, [note] more detail; [syncing] while the modem is asked
 * whether it reached flash, then [synced] (null: the modem doesn't say).
 */
internal class EfsReport(val title: String, val error: String? = null, val note: String? = null, val syncing: Boolean = false, val synced: Boolean? = null)

/**
 * The editor as views use it: [unlocked], [busy] during a change, and [run], which runs [block] under [title], then
 * [after] (the view re-reads), and reports the result.
 */
internal class EfsEditor(
    val unlocked: Boolean,
    val busy: Boolean,
    val run: (title: String, after: suspend () -> Unit, block: suspend () -> String?) -> Unit,
    val say: (EfsReport) -> Unit,
    /** Re-reads the editor's backups (one was discarded). */
    val refresh: () -> Unit,
)

private enum class EfsView { FILES, DECODED, SNAPSHOTS, CHANGED, TOOLS }

/**
 * Qualcomm EFS (root). An NV item file holds a setting that differs from the modem's default; a missing file means the
 * default. Nothing is written while the editor lock is closed; it opens after a warning and closes with the page.
 */
@Composable
internal fun ColumnScope.EfsBrowser(modem: ModemMonitor, visible: Boolean, slot: Int, lock: EfsLock, place: EfsPlace) {
    val colors = appColors
    val scope = rememberCoroutineScope()
    var view by rememberSaveable { mutableStateOf(EfsView.FILES) }
    var kept by remember { mutableStateOf(modem.efsKept()) }
    var report by remember { mutableStateOf<EfsReport?>(null) }
    var busy by remember { mutableStateOf(false) }
    // Something was written: the modem reads most of it only at start.
    var wrote by rememberSaveable { mutableStateOf(false) }
    val restart by modem.restart.collectAsStateWithLifecycle()
    // A file opened from elsewhere on the page shows in the file browser.
    LaunchedEffect(place.showFiles) {
        if (place.showFiles) {
            view = EfsView.FILES
            place.showFiles = false
        }
    }

    val locked = stringResource(R.string.efs_locked_note)
    val editor = EfsEditor(
        unlocked = lock.open,
        busy = busy,
        run = { title, after, block ->
            // A control still fading out after the lock closed, or a file picked before it did, must not write.
            if (!lock.open) {
                report = EfsReport(title, error = locked)
            } else if (!busy) {
                busy = true
                scope.launch {
                    val outcome = runCatching { block() }
                    kept = modem.efsKept()
                    runCatching { after() }
                    busy = false
                    val failure = outcome.exceptionOrNull()
                    if (failure != null) {
                        report = EfsReport(title, error = failure.message ?: failure.javaClass.simpleName)
                    } else {
                        wrote = true
                        val waiting = EfsReport(title, note = outcome.getOrNull(), syncing = true)
                        report = waiting
                        val synced = modem.efsAwaitSync()
                        if (report === waiting) report = EfsReport(title, note = outcome.getOrNull(), synced = synced)
                    }
                }
            }
        },
        say = { report = it },
        refresh = { kept = modem.efsKept() },
    )

    Segmented(
        listOf(
            Segment(EfsView.FILES, stringResource(R.string.efs_files)), Segment(EfsView.DECODED, stringResource(R.string.efs_decoded)),
            Segment(EfsView.SNAPSHOTS, stringResource(R.string.efs_snapshots)),
            Segment(EfsView.CHANGED, stringResource(R.string.efs_changed, kept.size)), Segment(EfsView.TOOLS, stringResource(R.string.efs_tools)),
        ),
        view,
        { picked ->
            if (picked == EfsView.CHANGED) kept = modem.efsKept()
            view = picked
        },
        Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 6.dp),
    )
    // Read as the page opens, so the warning has the newest backup from its first frame; again with each warning.
    LaunchedEffect(lock.asking) { if (!modem.remoteQualcommActive) modem.partitionBackups.refresh() }
    if (lock.asking) EfsUnlockDialog(modem.partitionBackups, { lock.open = true; lock.asking = false }) { lock.asking = false }
    report?.let { EfsReportCard(it) { report = null } }
    if (wrote || restart?.running == true) {
        val blocked = restartBlock(modem)
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.efs_restart_note), style = AppType.xs, color = colors.amber, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            AppButton(
                stringResource(if (restart?.running == true) R.string.modem_restart_waiting else R.string.modem_radio_restart),
                { modem.startRestart(slot) }, kind = ButtonKind.OUTLINE, height = 34.dp,
                enabled = restart?.running != true && blocked == null, loading = restart?.running == true,
            )
        }
        RestartBlockedLine(blocked, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 4.dp))
        RestartStatusLine(restart)
    }
    Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
    when (view) {
        EfsView.FILES -> EfsFiles(modem, visible, editor, place)
        EfsView.DECODED -> EfsDecoded(modem, visible) { path -> place.open(path) }
        EfsView.SNAPSHOTS -> EfsSnapshotsView(modem)
        EfsView.CHANGED -> EfsChanged(modem, kept, visible, editor)
        EfsView.TOOLS -> EfsTools(modem, slot, editor)
    }
}

@Composable
private fun EfsReportCard(report: EfsReport, onClose: () -> Unit) {
    val colors = appColors
    val tint = if (report.error == null) colors.emerald else colors.destructive
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            .background(tint.copy(alpha = if (colors.isDark) 0.14f else 0.1f), RoundedCornerShape(10.dp))
            .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 2.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(report.title, style = AppType.smMedium, color = colors.foreground)
            report.error?.let { Text(it, style = AppType.xs, color = colors.destructive) }
            report.note?.let { Text(it, style = AppType.xs, color = colors.foreground) }
            when {
                report.syncing -> Text(stringResource(R.string.efs_sync_waiting), style = AppType.xs, color = colors.mutedForeground)
                report.synced == true -> Text(stringResource(R.string.efs_sync_done), style = AppType.xs, color = colors.mutedForeground)
                report.synced == false -> Text(stringResource(R.string.efs_sync_pending), style = AppType.xs, color = colors.amber)
            }
        }
        Box(Modifier.size(32.dp).pressable(onClose, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
            AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 16.dp, description = stringResource(R.string.efs_report_close))
        }
    }
}

@Composable
internal fun EfsNote(text: String, modifier: Modifier = Modifier) {
    Text(text, style = AppType.xs, color = appColors.mutedForeground, modifier = modifier.padding(horizontal = 16.dp, vertical = 8.dp))
}

/** Bytes as hex lines: eight per line, offset first ("0010  00 01 … "). */
internal fun hexLines(bytes: ByteArray): List<String> = (bytes.indices step 8).map { offset ->
    val end = minOf(bytes.size, offset + 8)
    val hex = (offset until end).joinToString(" ") { "%02x".format(bytes[it]) }.padEnd(23)
    val ascii = (offset until end).joinToString("") { val c = bytes[it].toInt() and 0xFF; if (c in 0x20..0x7E) c.toChar().toString() else "." }
    "%04x  %s  %s".format(offset, hex, ascii)
}

/** The bytes as text only if exactly that: UTF-8 that round-trips, no control bytes except line ends and tabs. */
internal fun exactText(bytes: ByteArray): String? {
    if (bytes.isEmpty()) return null
    val text = runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() }.getOrNull() ?: return null
    return text.takeIf { it.none { c -> c < ' ' && c != '\n' && c != '\r' && c != '\t' } }
}

/**
 * The bytes as text when they are text except for a few control bytes, which show as control pictures (␁, ␂…). The
 * modem's RF device report (/rfc/rfdevice_report.dat) writes some numbers as raw bytes (12 in 27 KB on a Snapdragon
 * 750G, X52). Display only: edits and saves keep the original bytes.
 */
internal fun readableText(bytes: ByteArray): String? {
    if (bytes.isEmpty()) return null
    val text = runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() }.getOrNull() ?: return null
    fun odd(c: Char) = c < ' ' && c != '\n' && c != '\r' && c != '\t'
    if (text.count(::odd) > maxOf(8, text.length / 200)) return null
    return buildString(text.length) { for (c in text) append(if (odd(c)) (0x2400 + c.code).toChar() else c) }
}

/** What a backed-up path was, as text. */
@Composable
internal fun keptWas(kept: EfsKept): String = when (kept.kind) {
    EfsKept.Kind.ABSENT -> stringResource(R.string.efs_was_absent)
    EfsKept.Kind.FILE -> stringResource(R.string.efs_was_file, kept.size)
    EfsKept.Kind.ITEM -> stringResource(R.string.efs_was_item, kept.size)
    EfsKept.Kind.FOLDER -> stringResource(R.string.efs_was_folder)
    EfsKept.Kind.NV -> if (kept.size > 0) stringResource(R.string.efs_was_nv, kept.size) else stringResource(R.string.efs_was_nv_unset)
    EfsKept.Kind.MODE -> stringResource(R.string.efs_was_mode, efsMode(kept.mode))
}
