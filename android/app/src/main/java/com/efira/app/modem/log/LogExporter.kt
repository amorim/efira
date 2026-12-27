package com.efira.app.modem.log

import java.io.OutputStream
import java.nio.channels.FileChannel

/** A file format a modem log is exported to, besides its raw DIAG as the modem sent it ([DiagExport]). */
interface LogExporter {
    /** File extension, without the leading dot. */
    val extension: String

    /** String resource saying what the file of [opened] would hold; null when it would hold nothing. Unpacks a chunk or a few. */
    fun hint(channel: FileChannel, opened: OpenedLog): Int?

    /** Writes the whole log to [out]; [progress] 0 to 1, may throw to cancel. */
    fun write(channel: FileChannel, opened: OpenedLog, out: OutputStream, progress: (Float) -> Unit)
}
