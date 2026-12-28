package com.efira.app.modem.moto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The helper's guard calls here once the helper is gone (modemd/efira-mtkd.c, -gone): with the app killed, Motorola's logger
 * would go on by itself, and the shell user can't bind to the service that stops it. Only the shell user may call.
 */
class MotoLogEnd : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        end(context, goAsync())
    }

    companion object {
        /** A receiver in the foreground has 10 s. */
        private const val MOST_MS = 9_000L

        fun end(context: Context, done: PendingResult) {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    withTimeoutOrNull(MOST_MS) {
                        MotoExtLog.endLeft(context.applicationContext)
                        MotoRecorder.endLeft(context.applicationContext)
                    }
                } finally {
                    done.finish()
                }
            }
        }
    }
}
