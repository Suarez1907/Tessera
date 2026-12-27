package com.suarez.coder.macrobenchmark

import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opens every settings page and every tab of the shrunk release code on a real Android, the way a new user would, and says
 * which one stops the app. The tests on the computer draw the same pages, but with Java's own classes: a pattern that only
 * Android refuses, or a class that R8 took away, shows here first.
 */
@RunWith(AndroidJUnit4::class)
class EveryScreenOpensTest {
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val problems = mutableListOf<String>()

    @Test
    fun everyPageAndTabOpens() {
        device.executeShellCommand("pm clear $APP")
        // Else its question covers the first screen.
        device.executeShellCommand("pm grant $APP android.permission.POST_NOTIFICATIONS")
        device.executeShellCommand("logcat -b crash -c")
        start()
        // Without a key the app begins with its settings.
        for (page in PAGES) {
            // From the list again, else one page that did not open takes the next ones with it.
            if (!open(page) { openPage(page) }) start()
        }
        open("Sohbet") {
            find(By.desc("Geri")).click()
            find(By.desc("Sohbet"))
        }
        for (tab in TABS) {
            open(tab) {
                find(By.desc(tab)).click()
                Thread.sleep(SETTLE_MS)
            }
        }
        assertEquals("these did not open", emptyList<String>(), problems)
    }

    private fun openPage(title: String) {
        val row = By.text(title)
        // A slow emulator tells late what is on the screen, so the row may be there already, or was scrolled past.
        device.wait(Until.hasObject(row), SETTLE_MS)
        val low = device.displayHeight * 3 / 4
        val high = device.displayHeight / 3
        scrollTo(row, from = low, to = high)
        scrollTo(row, from = high, to = low)
        find(row).click()
        // A busy emulator took longer than two seconds for a page that did open.
        check(within(WAIT_MS) { !isListOpen() }) { "a tap on it does nothing" }
        // What the page asks the server for comes a moment later, and is drawn then.
        Thread.sleep(SETTLE_MS)

        // While one screen gives way to the other, neither may be reported for a while.
        fun isPageOpen() = device.hasObject(row) && !isListOpen()
        check(within(WAIT_MS) { isPageOpen() }) { "its title is not there" }
        // The first press may only close the keyboard. A press too many would leave the settings.
        repeat(MAX_BACKS) {
            if (isPageOpen()) device.pressBack()
            within(SETTLE_MS) { isListOpen() }
        }
        check(within(WAIT_MS) { isListOpen() }) { "there is no way back" }
    }

    private fun scrollTo(
        row: BySelector,
        from: Int,
        to: Int,
    ) = repeat(MAX_SCROLLS) {
        if (!device.hasObject(row)) {
            device.swipe(device.displayWidth / 2, from, device.displayWidth / 2, to, SWIPE_STEPS)
            // A tap on a list that still moves only stops it.
            Thread.sleep(SETTLE_MS)
        }
    }

    /** The list of pages shows several of their names at once, a page only its own. */
    private fun isListOpen(): Boolean = PAGES.count { device.hasObject(By.text(it)) } > 2

    private fun within(
        limitMs: Long,
        done: () -> Boolean,
    ): Boolean {
        val end = SystemClock.uptimeMillis() + limitMs
        while (!done()) {
            if (SystemClock.uptimeMillis() > end) return false
            Thread.sleep(POLL_MS)
        }
        return true
    }

    /** Goes on with the next one after a crash, so that one run names them all. False: the app still runs, but [how] failed. */
    private fun open(
        name: String,
        how: () -> Unit,
    ): Boolean {
        val before = pid()
        val failure = runCatching(how).exceptionOrNull()
        if (pid() == before && before.isNotEmpty()) {
            if (failure != null) problems += "$name: ${failure.message}"
            return failure == null
        }
        val log = device.executeShellCommand("logcat -b crash -d -v raw").lines().filter { it.isNotBlank() }
        problems += "$name stopped the app: " + log.filter { "Exception" in it || "Error" in it }.take(MAX_LINES).joinToString(" | ")
        device.executeShellCommand("logcat -b crash -c")
        start()
        return true
    }

    private fun start() {
        val context = InstrumentationRegistry.getInstrumentation().context
        val intent = checkNotNull(context.packageManager.getLaunchIntentForPackage(APP)) { "$APP is not installed" }
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        assertTrue("the app does not show up", device.wait(Until.hasObject(By.pkg(APP).depth(0)), START_MS))
        find(By.text("Yapay zekâ"))
    }

    private fun find(what: BySelector): UiObject2 = checkNotNull(device.wait(Until.findObject(what), WAIT_MS)) { "$what is not on the screen" }

    private fun pid(): String = device.executeShellCommand("pidof $APP").trim()

    private companion object {
        const val APP = "com.suarez.coder"
        const val START_MS = 60_000L
        const val WAIT_MS = 15_000L
        const val SETTLE_MS = 2_000L
        const val POLL_MS = 200L
        const val MAX_SCROLLS = 6
        const val MAX_BACKS = 3
        const val SWIPE_STEPS = 80
        const val MAX_LINES = 4
        val PAGES =
            listOf(
                "Sağlayıcılar ve anahtarlar",
                "Modeller ve roller",
                "Talimatlar ve bütçe",
                "Beceriler",
                "Bağlı hizmetler",
                "Araç Kutusu",
                "Google Colab",
                "Hazır komutlar",
                "Öz-gelişim",
                "Sunucu",
                "GitHub",
                "Görünüm",
                "Bildirimler ve gizlilik",
                "Telefon modu",
            )
        val TABS = listOf("Video", "Botlar", "Kokpit", "NPU", "Ayarlar", "Sohbet")
    }
}
