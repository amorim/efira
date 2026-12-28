package com.efira.app.modem.mtk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What the helper is told of the phone's logger, by the configs of real firmwares. */
class MtkLoggerTest {
    private val closed = "com.mediatek.log.mobile.maxsize = 1000\nmtklog_path = system_data\ncom.mediatek.log.modem.maxsize = 2000\n"
    private val public = "mtklog_path = internal_sd\ncom.mediatek.log.mobile.customer = MTK_Internal\n"
    private val newer = "com.mediatek.log.modem.maxsize = 2000\nmtklog_path = device_storage\n"

    private fun of(
        app: String?, sdk: Int, config: String, samsung: Boolean = false, pinned: String = if (sdk >= 31) "/data" else "",
        version: String = if (sdk >= 31) "6.2.0" else "6.0.0",
    ) = MtkLogger.of(app, sdk, samsung, config, pinned, version)

    @Test
    fun closedFolder() {
        for (sdk in listOf(30, 33, 37)) {
            val logger = of(MtkLogger.CURRENT, sdk, closed)!!
            assertEquals("/data/debuglogger/mdlog1", logger.folders.first())
            assertNull(logger.public)
            assertEquals(false, logger.asks)
        }
        assertEquals(
            listOf("-follow", "/data/debuglogger/mdlog1", "-follow", "/storage/emulated/0/debuglogger/mdlog1", "-follow", "/storage/*/debuglogger/mdlog1", "-logger", "com.debug.loggerui"),
            of(MtkLogger.CURRENT, 36, closed)!!.arguments,
        )
    }

    /** ColorOS, OxygenOS, realme UI: the app's receiver takes SET_DEBUG_APP (shell has it), the folder is closed and pinned to /data. */
    @Test
    fun oplusPinnedClosed() {
        val config = "mtklog_path = system_data\ncom.mediatek.log.modem.maxsize = 8000\n"
        for (sdk in listOf(35, 37)) {
            val logger = of(MtkLogger.CURRENT, sdk, config, pinned = "/data", version = "6.2.0")!!
            assertEquals("/data/debuglogger/mdlog1", logger.folders.first())
            assertNull(logger.public)
            assertEquals(false, logger.asks)
            assertEquals(null, logger.lends)
            assertEquals(
                listOf("-follow", "/data/debuglogger/mdlog1", "-follow", "/storage/emulated/0/debuglogger/mdlog1", "-follow", "/storage/*/debuglogger/mdlog1", "-logger", "com.debug.loggerui"),
                logger.arguments,
            )
        }
    }

    /** Android 10 and some of 11: moved to the closed folder, so there is nothing to ask the person. */
    @Test
    fun publicStorageMoved() {
        for (logger in listOf(of(MtkLogger.CURRENT, 29, public)!!, of(MtkLogger.CURRENT, 30, newer)!!)) {
            assertEquals("device_storage", logger.public)
            assertEquals(false, logger.asks)
            assertEquals("/data/debuglogger/mdlog1", logger.folders.first())
            assertEquals(listOf("-no-choice", "-public", "device_storage", "-lends", "device_storage"), logger.arguments.takeLast(5))
        }
        // Without a word of it the app of Android 10 uses the public storage, later ones the closed folder.
        assertEquals("device_storage", of(MtkLogger.CURRENT, 29, "")!!.public)
        assertNull(of(MtkLogger.CURRENT, 30, "")!!.public)
        assertEquals("portable_storage", MtkLogger.publicStorage("mtklog_path=external_sd", 29))
    }

    /** From Android 12 on the logger can't be moved, and warns. */
    @Test
    fun publicStorageAsked() {
        val logger = of(MtkLogger.CURRENT, 33, newer)!!
        assertEquals(true, logger.asks)
        assertEquals(listOf("-public", "device_storage", "-asks"), logger.arguments.takeLast(3))
        assertEquals("/mnt/logs/debuglogger/mdlog1", of(MtkLogger.CURRENT, 34, closed, pinned = "/mnt/logs/")!!.folders.first())
    }

    @Test
    fun beforeAndroid10() {
        val logger = of(MtkLogger.OLDER, 28, public)!!
        assertEquals(listOf("/sdcard/mtklog/mdlog1", "/storage/*/mtklog/mdlog1"), logger.folders)
        assertNull(logger.public)
        assertEquals(false, logger.asks)
    }

    /** A filter is chosen on a page that came with version 6.1; before Android 10 the helper chooses it itself. */
    @Test
    fun filterPage() {
        fun told(app: String, sdk: Int, version: String) = "-no-choice" !in of(app, sdk, closed, version = version)!!.arguments
        assertEquals(true, told(MtkLogger.CURRENT, 33, "6.2.0"))
        assertEquals(true, told(MtkLogger.CURRENT, 31, "6.1.0"))
        assertEquals(true, told(MtkLogger.CURRENT, 30, "6.2.1"))
        assertEquals(true, told(MtkLogger.CURRENT, 37, "7.0"))
        assertEquals(false, told(MtkLogger.CURRENT, 30, "6.0.0"))
        assertEquals(false, told(MtkLogger.OLDER, 28, "5.0.0"))
        // Not told its version: from Android 12 on every one compared has the page.
        assertEquals(listOf(false, true), listOf(30, 31).map { told(MtkLogger.CURRENT, it, "") })
    }

    /** Without the page a filter takes a log on the public storage, which Android 12 refuses and Samsung's daemon does not heed. */
    @Test
    fun lentStorage() {
        fun lent(app: String, sdk: Int, version: String, samsung: Boolean = false) = of(app, sdk, closed, samsung, version = version)!!.lends
        assertEquals("device_storage", lent(MtkLogger.CURRENT, 29, "6.0.0"))
        assertEquals("device_storage", lent(MtkLogger.CURRENT, 30, "6.0.0"))
        assertNull(lent(MtkLogger.CURRENT, 30, "6.1.0"))
        assertNull(lent(MtkLogger.CURRENT, 31, "6.0.0"))
        assertNull(lent(MtkLogger.CURRENT, 29, "6.0.0", samsung = true))
        assertNull(lent(MtkLogger.OLDER, 28, "5.0.0"))
    }

    /** Samsung's daemon writes to a folder of its own, whether the logger's app is there or not. */
    @Test
    fun samsung() {
        val folders = listOf("/storage/emulated/0/log/cp/mdlog1", "/storage/emulated/0/log/cp")
        for (sdk in listOf(31, 34)) of(MtkLogger.CURRENT, sdk, closed, samsung = true)!!.let {
            assertEquals(folders + "/data/debuglogger/mdlog1", it.folders.take(3))
            // Its app warns by a setting kept from an older system, which the config does not tell.
            assertEquals(true, it.asks)
        }
        assertEquals(false, of(MtkLogger.CURRENT, 30, closed, samsung = true)!!.asks)
        val none = of(null, 35, closed, samsung = true)!!
        assertEquals(folders.flatMap { listOf("-follow", it) } + listOf("-logger", "none"), none.arguments)
        assertNull(of(null, 35, closed))
    }
}
