package dev.petercast.receiver

import android.content.res.Configuration
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Test strumentati su emulatore Android TV o dispositivo:
 *   ./gradlew connectedDebugAndroidTest
 * Verificano navigazione solo D-pad, landscape, keep-screen-on e che il servizio di rete
 * sopravviva a onStop/onDestroy dell'Activity.
 */
@RunWith(AndroidJUnit4::class)
class DpadLifecycleTest {

    @get:Rule val rule = ActivityScenarioRule(MainActivity::class.java)
    private val instr = InstrumentationRegistry.getInstrumentation()

    private fun key(code: Int) {
        instr.sendKeyDownUpSync(code)
        instr.waitForIdleSync()
    }

    private fun focusedId(): Int {
        var id = View.NO_ID
        rule.scenario.onActivity { id = it.currentFocus?.id ?: View.NO_ID }
        return id
    }

    private fun visibility(viewId: Int): Int {
        var v = -1
        rule.scenario.onActivity { v = it.findViewById<View>(viewId).visibility }
        return v
    }

    private fun portOpen(timeoutMs: Long = 3000): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", 7250), 500); return true }
            } catch (_: Exception) { Thread.sleep(100) }
        }
        return false
    }

    @Test fun initialFocusIsOnFirstButton() {
        instr.waitForIdleSync()
        key(KeyEvent.KEYCODE_DPAD_DOWN) // esce dalla touch mode senza spostare il focus fuori dal pannello
        assertTrue(focusedId() in setOf(R.id.btn_restart, R.id.btn_stats))
    }

    @Test fun dpadMovesFocusAndNeverLosesIt() {
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals(R.id.btn_restart, focusedId())
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(R.id.btn_stats, focusedId())
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals(R.id.btn_restart, focusedId())
        repeat(3) { key(KeyEvent.KEYCODE_DPAD_UP); key(KeyEvent.KEYCODE_DPAD_DOWN) }
        assertTrue("il focus non deve sparire con UP/DOWN", focusedId() in setOf(R.id.btn_restart, R.id.btn_stats))
    }

    @Test fun centerOnStatsButtonTogglesOverlay() {
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(R.id.btn_stats, focusedId())
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(View.VISIBLE, visibility(R.id.stats))
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(View.GONE, visibility(R.id.stats))
    }

    @Test fun menuKeyTogglesOverlay() {
        key(KeyEvent.KEYCODE_MENU)
        assertEquals(View.VISIBLE, visibility(R.id.stats))
        key(KeyEvent.KEYCODE_MENU)
        assertEquals(View.GONE, visibility(R.id.stats))
    }

    @Test fun landscapeAndKeepScreenOn() {
        rule.scenario.onActivity {
            assertEquals(Configuration.ORIENTATION_LANDSCAPE, it.resources.configuration.orientation)
            val root = it.window.decorView
            assertTrue("larghezza > altezza", root.width > root.height)
            assertTrue((it.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)
        }
    }

    @Test fun receiverSurvivesStopAndRecreate() {
        assertTrue("porta 7250 in ascolto all'avvio", portOpen())
        rule.scenario.moveToState(Lifecycle.State.CREATED)   // onPause + onStop (come il tasto Home)
        assertTrue("porta ancora in ascolto dopo onStop", portOpen())
        rule.scenario.moveToState(Lifecycle.State.RESUMED)
        rule.scenario.recreate()                             // onDestroy + onCreate
        assertTrue("porta ancora in ascolto dopo recreate", portOpen())
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("focus ripristinato dopo recreate", R.id.btn_restart, focusedId())
    }
}
