package com.efira.app.modem.shizuku

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Modem logs on the ylog layouts of UNISOC builds: current, Android 9–11 and card roots. */
class UnisocLogPathsTest {
    @Test
    fun knowsTheYlogFoldersAndNames() {
        assertTrue(isUnisocLogPath("/data/ylog/modem/md_20261225-153937.log"))
        assertTrue(isUnisocLogPath("/data/vendor/ylog/modem/md_20261225-153937.log"))
        assertTrue(isUnisocLogPath("/data/vendor/ylog/md_20261225-153937.log"))
        assertTrue(isUnisocLogPath("/data/vendor/ylog/cp0/md_20261225-153937.bin"))
        assertTrue(isUnisocLogPath("/data/vendor/ylog/modem/armlog.log"))
        assertTrue(isUnisocLogPath("/data/ylog/modem/modem_log.bin"))
        assertTrue(isUnisocLogPath("/data/ylog/smp/smp_20261225.smp"))
        assertTrue(isUnisocLogPath("/storage/emulated/0/ylog/modem/md_20261225-153937.log"))
        assertTrue(isUnisocLogPath("/storage/1A2B-3C4D/ylog/modem/md_20261225-153937.log"))
        assertTrue(isUnisocLogPath("/sdcard/ylog/md_20261225-153937.log"))
        assertTrue(isUnisocLogPath("/mnt/media_rw/1A2B-3C4D/ylog/modem/md_1.log"))
        assertTrue(isUnisocLogPath("/data/vendor/ylog/armlog.log"))
        assertTrue(isUnisocLogPath("/data/vendor/ylog/modem/armlog"))
        assertTrue(isUnisocLogPath("/data/vendor/ylog/modem/extra.raw"))
    }

    @Test
    fun leavesOtherFilesAlone() {
        assertFalse(isUnisocLogPath("/data/ylog/journal.log"))
        assertFalse(isUnisocLogPath("/data/ylog/ap/000-1225_140014.ylog"))
        assertFalse(isUnisocLogPath("/data/ylog/modem/notes.txt"))
        assertFalse(isUnisocLogPath("/data/ylog/modem/notes"))
        assertFalse(isUnisocLogPath("/data/ylog/modem/md_1.log/extra"))
        assertFalse(isUnisocLogPath("/data/ylog/modem/../md_1.log"))
        assertFalse(isUnisocLogPath("/data/ylog2/modem/md_1.log"))
        assertFalse(isUnisocLogPath("/sdcard/Download/md_1.log"))
        assertFalse(isUnisocLogPath("/data/ylog/modem/bad name.log"))
        assertFalse(isUnisocLogPath("md_1.log"))
        assertFalse(isUnisocLogPath(""))
    }
}
