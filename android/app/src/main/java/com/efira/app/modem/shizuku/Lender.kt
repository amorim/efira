package com.efira.app.modem.shizuku

import android.content.Context
import com.efira.app.R
import com.efira.app.modem.qc.RootAccess
import com.efira.app.modem.qc.RootShell

/** Lends the app the shell user's identity for [ShizukuForcing]: Shizuku without root, or root itself. */
internal interface Lender {
    val gate: Gate

    val name: String

    /** True when available and allowing this app. */
    fun allowed(): Boolean

    fun asRoot(): Boolean

    /** Its state while the phone is not held through it. */
    fun standing(context: Context): ShizukuForcing.Phase

    /** Asks for access where needed (may show a prompt); null once allowed, else the reason. */
    suspend fun ask(context: Context): String?

    /** Why the phone is not held in [phase], when nothing more specific is known. */
    fun unready(context: Context, phase: ShizukuForcing.Phase): String

    /** Calls [changed] when it starts or stops while the app is open; returns the unsubscribe function. */
    fun watch(changed: (running: Boolean) -> Unit): () -> Unit

    /** One line for the debug archive. */
    fun summary(context: Context): String
}

/** Shizuku: a separately started service that runs the app's calls as the shell user (or root, if started so). */
internal object ShizukuLender : Lender {
    override val gate: Gate get() = ShizukuGate
    override val name: String get() = "Shizuku"

    override fun allowed(): Boolean = ShizukuAccess.allowed()

    override fun asRoot(): Boolean = ShizukuAccess.asRoot()

    override fun standing(context: Context): ShizukuForcing.Phase = when {
        !ShizukuAccess.running() -> if (ShizukuAccess.managerVersion(context) == null) ShizukuForcing.Phase.NOT_INSTALLED else ShizukuForcing.Phase.NOT_RUNNING
        !ShizukuAccess.allowed() -> ShizukuForcing.Phase.NOT_ALLOWED
        else -> ShizukuForcing.Phase.IDLE
    }

    override suspend fun ask(context: Context): String? = when (ShizukuAccess.request()) {
        ShizukuAccess.Asked.ALLOWED -> null
        ShizukuAccess.Asked.NOT_RUNNING -> if (ShizukuAccess.managerVersion(context) == null) R.string.shizuku_not_installed else R.string.shizuku_not_running
        ShizukuAccess.Asked.TOO_OLD -> R.string.shizuku_too_old
        ShizukuAccess.Asked.DENIED_FOR_GOOD -> R.string.shizuku_denied_earlier
        ShizukuAccess.Asked.DENIED -> R.string.shizuku_denied
        ShizukuAccess.Asked.UNANSWERED -> R.string.shizuku_prompt_unanswered
    }?.let { context.getString(it) }

    override fun unready(context: Context, phase: ShizukuForcing.Phase): String = context.getString(
        when (phase) {
            ShizukuForcing.Phase.UNSUPPORTED -> R.string.shizuku_unsupported
            ShizukuForcing.Phase.NOT_INSTALLED -> R.string.shizuku_not_installed
            ShizukuForcing.Phase.NOT_RUNNING -> R.string.shizuku_not_running
            else -> R.string.shizuku_not_allowed
        },
    )

    override fun watch(changed: (running: Boolean) -> Unit): () -> Unit = ShizukuAccess.watch(changed)

    override fun summary(context: Context): String = "Shizuku: ${ShizukuAccess.summary(context)}"
}

/**
 * Root, for phones whose modem the app can't reach its own way (Galaxy Shannon has no engineering menu): runs each call
 * as the shell user through `su` and `service call` ([RootGate]).
 */
internal object RootLender : Lender {
    private val root = RootGate()
    override val gate: Gate get() = root
    override val name: String get() = "Root"

    override fun allowed(): Boolean = RootShell.access.value == RootAccess.GRANTED

    /** True where this phone's `su` can't switch to the shell user. Queries `su` once: keep off the main thread. */
    override fun asRoot(): Boolean = !root.asShellUser

    override fun standing(context: Context): ShizukuForcing.Phase = if (allowed()) ShizukuForcing.Phase.IDLE else ShizukuForcing.Phase.NOT_ALLOWED

    override suspend fun ask(context: Context): String? = if (RootShell.ask() == RootAccess.GRANTED) null else unready(context, ShizukuForcing.Phase.NOT_ALLOWED)

    override fun unready(context: Context, phase: ShizukuForcing.Phase): String =
        context.getString(if (phase == ShizukuForcing.Phase.UNSUPPORTED) R.string.shizuku_unsupported else R.string.modem_check_root_denied)

    // Root does not come and go while the app is open.
    override fun watch(changed: (running: Boolean) -> Unit): () -> Unit = {}

    /**
     * With root, also probes `su` and `service` as the app uses them (user, SELinux domain, services found), to show
     * why reads fail on an untested phone. Blocks for a few commands.
     */
    override fun summary(context: Context): String {
        if (!allowed()) return "Root: service call through su — not tried; root access ${RootShell.access.value}"
        fun first(said: () -> String): String = runCatching { said().trim().lineSequence().firstOrNull().orEmpty().take(200).ifEmpty { "(nothing)" } }.getOrElse { "(${it.message})" }
        return buildString {
            append("Root: service call through su, ").append(if (root.asShellUser) "as the shell user" else "as root itself (su names no user here)")
            append("\n  su 2000 -c id → ").append(first { RootShell.runAs(RootShell.SHELL_USER, "id", PROBE_MS) })
            append("\n  su -c id → ").append(first { RootShell.runAs(null, "id", PROBE_MS) })
            for (service in listOf("phone", "isub", "isemtelephony")) append("\n  service check $service → ").append(first { root.shell("service check $service", PROBE_MS) })
        }
    }

    private const val PROBE_MS = 5_000L
}
