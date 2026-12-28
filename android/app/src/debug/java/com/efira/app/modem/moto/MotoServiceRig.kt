package com.efira.app.modem.moto

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log

/**
 * In the place of Motorola's log service on a phone without it, in a debug build: takes the same requests and says them in
 * the log, where a script on the phone starts and stops a stand-in of the recorder by them.
 *
 *     adb shell setprop debug.efira.motoservice 1; adb shell setprop debug.efira.motorecorder <folder>
 *     adb shell logcat -v raw -s MotoServiceRig
 */
class MotoServiceRig : Service() {
    private val messenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(message: Message) {
            val asked = message.data
            val action = asked.getString("com.motorola.help.extlog.extra.request_action").orEmpty().substringAfterLast('.')
            Log.i("MotoServiceRig", "$action ${asked.getString("com.motorola.help.extlog.extra.request_content")}")
        }
    })

    override fun onBind(intent: Intent): IBinder = messenger.binder
}
