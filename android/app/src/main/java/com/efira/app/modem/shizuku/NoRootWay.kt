package com.efira.app.modem.shizuku

/**
 * The fullest way to the modem's own figures without root on a phone, as far as it can be told before anything is
 * started: whether the logger then records, and lets the shell user read it, only starting it shows.
 */
enum class NoRootWay {
    /** UNISOC's logger, followed whenever the shell user may be used ([ShellUnisocLog]): nothing to switch on. */
    UNISOC_LOG,

    /** The logger of a MediaTek phone (Settings.modemMtkLog). */
    MEDIATEK_LOG,

    /** Samsung's Silent log on an Exynos or a Snapdragon ([SamsungSilentLog]), or a Snapdragon Motorola's recorder ([com.efira.app.modem.moto.MotoRecorder]). */
    SAMSUNG_LOG,

    /** MediaTek's logger on a Motorola, through its log service ([MotoExtLog]). */
    MOTO_LOG,

    /** Samsung's service mode ([ServiceModeWindow]): figures of one SIM, no signalling and no sessions. */
    SERVICE_MODE;

    /** The modem's log, not only what a menu shows of it. */
    val log: Boolean get() = this != SERVICE_MODE

    companion object {
        /**
         * The way of a phone with these. [mediatekApp]: MediaTek's logger has an app to start it through; without one
         * (some Samsungs) its log is begun by hand in a menu many of them keep closed, so service mode goes before it.
         */
        internal inline fun of(
            unisoc: Boolean,
            mediatekLog: Boolean,
            mediatekApp: () -> Boolean,
            samsungLog: Boolean,
            serviceMode: () -> Boolean,
            motoLog: Boolean = false,
        ): NoRootWay? = when {
            unisoc -> UNISOC_LOG
            samsungLog -> SAMSUNG_LOG
            mediatekLog && mediatekApp() -> MEDIATEK_LOG
            serviceMode() -> SERVICE_MODE
            mediatekLog -> MEDIATEK_LOG
            motoLog -> MOTO_LOG
            else -> null
        }
    }
}
