package com.efira.app.ui.modem

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.efira.app.EfiraApp
import com.efira.app.R
import com.efira.app.modem.log.LogStore
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** [file], converted from [entry]'s log into a folder of its own ([LogStore.exportFile]), to be saved or shared. Main thread. */
internal class ExportedFile(val entry: LogStore.Entry, val file: File) {
    val size = file.length()
    var saving by mutableStateOf(false)
        private set
    /** Outcome of the last save, and whether it failed. */
    var outcome by mutableStateOf<Pair<String, Boolean>?>(null)
        private set
    private var shared = false
    private var left = false

    /** Copies the file to [uri] in the app's scope: a closed sheet must not leave half of it there. */
    fun save(app: EfiraApp, uri: Uri) {
        if (saving) return
        saving = true
        outcome = null
        app.scope.launch {
            val failure = withContext(Dispatchers.IO) { runCatching { copy(app, uri) }.exceptionOrNull() }
            val text = when {
                failure != null -> app.getString(R.string.debug_archive_save_failed, failure.message ?: failure.javaClass.simpleName)
                else -> savedFolder(uri)?.let { app.getString(R.string.debug_archive_saved_in, it) } ?: app.getString(R.string.debug_archive_saved)
            }
            saving = false
            outcome = text to (failure != null)
            if (left) {
                Toast.makeText(app, text, Toast.LENGTH_LONG).show()
                drop(app)
            }
        }
    }

    fun share(context: Context, uri: Uri) {
        shared = true
        sendFile(context, uri, file.name)
    }

    /** No longer on screen. The app's own copy goes, unless another app was given it and may still be reading. */
    fun leave(app: EfiraApp) {
        left = true
        if (!saving) drop(app)
    }

    private fun drop(app: EfiraApp) {
        if (!shared) app.scope.launch(Dispatchers.IO) { file.parentFile?.deleteRecursively() }
    }

    private fun copy(context: Context, uri: Uri) {
        val resolver = context.contentResolver
        // "t": a longer file picked to be replaced would otherwise keep its end.
        val out = resolver.openOutputStream(uri, "wt") ?: throw IOException("the place cannot be written")
        try {
            out.use { stream -> file.inputStream().use { it.copyTo(stream) } }
        } catch (failure: Throwable) {
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            throw failure
        }
    }
}

/** The file's name and size, with Save and Share under them. */
@Composable
internal fun ExportedFileCard(exported: ExportedFile, onSave: () -> Unit, onShare: () -> Unit) {
    val colors = appColors
    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AppIcon(R.drawable.ic_file, tint = colors.foreground, size = 18.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(exported.file.name, style = AppType.smMedium, color = colors.foreground)
                Text(sizeText(exported.size), style = AppType.xs, color = colors.mutedForeground)
            }
        }
        val said = remember(exported) { mutableStateOf("" to false) }
        exported.outcome?.let { said.value = it }
        AnimatedVisibility(
            exported.outcome != null,
            enter = expandVertically(tween(NOTE_MS, easing = FastOutSlowInEasing), expandFrom = Alignment.Top) + fadeIn(tween(NOTE_MS)),
            exit = shrinkVertically(tween(NOTE_MS, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Top) + fadeOut(tween(NOTE_MS)),
            label = "exported-outcome",
        ) {
            val (text, failed) = said.value
            Text(text, style = AppType.xs, color = if (failed) colors.destructive else colors.emerald, modifier = Modifier.padding(start = 30.dp, top = 6.dp))
        }
        Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppButton(
                stringResource(R.string.modem_log_save), onSave, Modifier.weight(1f),
                kind = ButtonKind.OUTLINE, icon = R.drawable.ic_floppy, loading = exported.saving, height = 38.dp,
            )
            AppButton(stringResource(R.string.modem_log_share), onShare, Modifier.weight(1f), kind = ButtonKind.OUTLINE, icon = R.drawable.ic_share, height = 38.dp)
        }
    }
}

/** Asks where to save a file, then copies it there. */
@Composable
internal fun rememberExportedSaver(): (ExportedFile) -> Unit {
    val app = LocalContext.current.applicationContext as EfiraApp
    val contract = remember { CreateNamed() }
    var asked by remember { mutableStateOf<ExportedFile?>(null) }
    val launcher = rememberLauncherForActivityResult(contract) { uri ->
        if (uri != null) asked?.save(app, uri)
        asked = null
    }
    return { exported ->
        asked = exported
        launcher.launch(exported.file.name)
    }
}

/** A new document of the type its name's extension stands for: with any other type the system adds that type's extension to the name. */
private class CreateNamed : ActivityResultContracts.CreateDocument(ANY_TYPE) {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).setType(MimeTypeMap.getSingleton().getMimeTypeFromExtension(input.substringAfterLast('.').lowercase()) ?: ANY_TYPE)
}

internal fun sendFile(context: Context, uri: Uri, name: String) {
    val send = Intent(Intent.ACTION_SEND).setType(ANY_TYPE).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

private const val ANY_TYPE = "application/octet-stream"
private const val NOTE_MS = 200
