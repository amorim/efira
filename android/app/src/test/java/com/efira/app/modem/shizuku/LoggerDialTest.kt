package com.efira.app.modem.shizuku

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class LoggerDialTest {
    /** A phone with a dialer: takes the code when the star is pressed where it is. */
    private class Phone(var on: Boolean = false, var star: Pair<Int, Int> = 210 to 1992) {
        var density = 440
        var layout = SCREEN
        val said = mutableListOf<String>()
        var front = APP
        var filled = false
        var mayTap = true
        var sees = true
        var hints = 0

        /** The logger's own window: none in front at first, then the dialer once more. */
        var blinks = 0
        var now = 0L
        val kept = HashMap<String, Pair<Int, Int>>()

        /** After a hint: what the user does. */
        var user: Phone.() -> Unit = {}

        fun press(at: Pair<Int, Int>) {
            if (front != DIALER || at != star || !filled) return
            filled = false
            on = !on
            blinks = 3
        }

        fun shell(command: String): String {
            said += command
            when {
                command.startsWith("am start -a android.intent.action.DIAL") -> { front = DIALER; filled = true }
                command.startsWith("am start -a android.intent.action.MAIN") -> front = APP
                command.startsWith("input keyevent KEYCODE_HOME") -> front = "home"
                command.startsWith("input tap") -> {
                    if (!mayTap) throw IOException("INJECT_EVENTS")
                    press(command.split(' ').let { it[2].toInt() to it[3].toInt() })
                }
                command.startsWith("getprop") -> return if (on) "true" else ""
                command.startsWith("uiautomator") -> return if (sees) layout else ""
                "displays" in command -> return "init=1080x2400 ${density}dpi cur=1080x2400 app=1080x2265\n1.0\n2\npackage:$DIALER versionCode:473"
                "mCurrentFocus" in command -> return if (blinks-- > 0) "  mCurrentFocus=null" else "mCurrentFocus=Window{1 u0 $front/.Page}"
            }
            return ""
        }

        val spots = object : LoggerDial.Spots {
            override val any get() = kept.isNotEmpty()
            override fun get(screen: String) = kept[screen]
            override fun set(screen: String, at: Pair<Int, Int>) { kept[screen] = at }
        }

        val dial = LoggerDial({ command, _ -> shell(command) }, { DIALER }, "$APP/.Main", spots, { hints++; user() }, { now }, { now += it })
        fun count(what: String) = said.count { what in it }
    }

    @Test
    fun theStarIsFoundOnceAndPressed() = runBlocking {
        val phone = Phone()
        assertFalse(phone.dial.byItself)
        assertTrue(phone.dial.turn(on = true))
        assertTrue(phone.on)
        assertEquals(APP, phone.front)
        assertEquals(1, phone.count("uiautomator"))
        assertTrue(phone.dial.byItself)
        assertTrue(phone.dial.turn(on = false, back = false))
        assertFalse(phone.on)
        assertEquals("home", phone.front)
        assertEquals("not looked for again", 1, phone.count("uiautomator"))
        assertEquals(0, phone.hints)
    }

    @Test
    fun aLoggerThatIsOnIsNotTurnedOff() = runBlocking {
        val phone = Phone(on = true)
        assertTrue(phone.dial.turn(on = true))
        assertTrue(phone.on)
        assertEquals("the dialer stays closed", 0, phone.count("action.DIAL"))
    }

    @Test
    fun anewIsOffAndOn() = runBlocking {
        val phone = Phone(on = true)
        assertTrue(phone.dial.turn(on = true, anew = true))
        assertTrue(phone.on)
        assertEquals(2, phone.count("action.DIAL"))
        assertEquals(1, phone.count("pidof diag_mdlog"))
    }

    @Test
    fun aStarThatMovedIsLookedForAgain() = runBlocking {
        val phone = Phone()
        phone.kept[SCREEN_KEY] = 5 to 5
        assertTrue(phone.dial.turn(on = true))
        assertEquals(phone.star, phone.kept[SCREEN_KEY])
        assertEquals("the code is filled in afresh", 2, phone.count("action.DIAL"))
    }

    @Test
    fun anotherDensityIsAnotherScreen() = runBlocking {
        val phone = Phone()
        assertTrue(phone.dial.turn(on = true))
        phone.density = 520
        phone.star = 180 to 2050
        phone.layout = SCREEN.replace("[45,1893][375,2091]", "[20,1950][340,2150]")
        assertFalse("not known here: nothing is pressed on the way out", phone.dial.stopAndLeave())
        assertTrue(phone.dial.turn(on = false))
        assertEquals("the old place is not tried", 0, phone.said.takeLastWhile { "action.DIAL" !in it }.count { "210 1992" in it })
        assertEquals(2, phone.count("uiautomator"))
        phone.density = 440
        assertTrue("each is remembered", phone.dial.stopAndLeave())
        assertTrue("210 1992" in phone.said.last())
    }

    @Test
    fun theUserPressesItWhereTheShellMayNot() = runBlocking {
        val phone = Phone().apply { mayTap = false; user = { press(star) } }
        assertTrue(phone.dial.turn(on = true))
        assertEquals(1, phone.hints)
        assertEquals("and the app comes back", APP, phone.front)
        assertFalse("not by itself next time", phone.dial.byItself)
        val blind = Phone().apply { sees = false; user = { front = "home" } }
        assertFalse(blind.dial.turn(on = true))
        assertEquals("who left the dialer is not called back", "home", blind.front)
        assertFalse(blind.dial.dialing.value)
    }

    @Test
    fun theStopOnClosingNeedsTheStarKnown() = runBlocking {
        val phone = Phone(on = true)
        assertFalse(phone.dial.stopAndLeave())
        phone.kept[SCREEN_KEY] = phone.star
        assertTrue(phone.dial.stopAndLeave())
        assertTrue(phone.said.last().startsWith("setsid sh -c '") && "input tap 210 1992" in phone.said.last())
        val script = LoggerDial.leaving(DIALER, phone.star)
        assertFalse("it goes into single quotes", "'" in script)
        val shell = ProcessBuilder("sh", "-n", "-c", script).redirectErrorStream(true).start()
        assertEquals("", shell.inputStream.bufferedReader().readText())
        assertEquals(0, shell.waitFor())
    }

    @Test
    fun theStarOfEachDialer() {
        assertEquals(210 to 1992, LoggerDial.star(SCREEN))
        assertEquals(187 to 1888, LoggerDial.star("""<node text="" resource-id="com.google.android.dialer:id/star" class="android.view.View" content-desc="*" bounds="[21,1803][353,1974]" />"""))
        assertEquals(30 to 60, LoggerDial.star("""<node text="*" resource-id="" bounds="[20,40][40,80]" />"""))
        assertNull(LoggerDial.star("""<node text="*#*#995995#*#" resource-id="x:id/digits" bounds="[20,40][40,80]" />"""))
    }

    @Test
    fun theWayIsByWhatAnswersInTheLoggersApp() {
        assertEquals(XiaomiLog.Way.CATCHLOG, XiaomiLog.catchlog(listOf("com.bsp.catchlog.CatchLogReceiver", "com.bsp.catchlog.ScreenshotReceiver")))
        assertEquals(XiaomiLog.Way.DIAL, XiaomiLog.catchlog(listOf("com.bsp.catchlog.CatBroadcastReceiver")))
        assertNull(XiaomiLog.catchlog(listOf("com.bsp.catchlog.ReceiverFun")))
    }

    private companion object {
        const val DIALER = "com.android.contacts"
        const val APP = "com.efira.app"
        const val SCREEN_KEY = "$DIALER init=1080x2400 440dpi cur=1080x2400 app=1080x2265 1.0 2 package:$DIALER versionCode:473"
        const val SCREEN = """<node text="*#*#995995#*#" resource-id="com.android.contacts:id/digits" bounds="[190,1108][890,1259]" /><node text="" resource-id="com.android.contacts:id/star" content-desc="star,Comma" bounds="[45,1893][375,2091]" />"""
    }
}
