package com.efira.app.modem

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Makes a [change] and has its answer [kept], to the end even if the caller is cancelled meanwhile: a change handed to
 * the radio in a scope of its own is made all the same, so what came of it must not be lost with the caller.
 */
internal suspend fun <T> changeKept(change: suspend () -> T, kept: (T) -> Unit): T =
    withContext(NonCancellable) { change().also(kept) }
