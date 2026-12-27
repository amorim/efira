package com.efira.app.modem.shizuku

/**
 * A UNISOC modem's log from the node the modem itself writes it to, for who may open it: root. Nothing goes through the
 * phone's storage, and the frames are those the phone's logger would have put into its files. The calls block, and come from one
 * caller at a time.
 */
internal interface UnisocNode {
    /**
     * Switches the modem's log output on and returns the node's path. Throws an [java.io.IOException] that says why where
     * the node cannot be read.
     */
    fun open(): String

    /** The whole SMP frames that came since the last call, one after another; empty when none did. */
    fun take(): ByteArray

    /** The last [take] left some behind. */
    val more: Boolean

    /** Puts the log output back as [open] found it. */
    fun close()
}
