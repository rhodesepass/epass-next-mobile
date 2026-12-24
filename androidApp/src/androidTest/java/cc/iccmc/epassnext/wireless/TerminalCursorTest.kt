package cc.iccmc.epassnext.wireless

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class TerminalCursorTest {
    @get:Rule val ui = createComposeRule()

    @Test fun cursorBlinksMovesAndRestartsWithoutChangingText() {
        val terminal = TerminalBuffer()
        terminal.append("你😀abc".encodeToByteArray())
        val output = mutableStateOf(terminal.snapshot())
        val connected = mutableStateOf(true)
        val inputs = mutableIntStateOf(0)
        lateinit var view: View
        ui.mainClock.autoAdvance = false
        ui.setContent {
            view = LocalView.current
            Box(Modifier.size(200.dp, 64.dp).background(Color.White).testTag("terminal")) {
                CompositionLocalProvider(LocalContentColor provides Color.Black) {
                    TerminalOutput(output.value, connected.value, inputs.intValue, follow = false)
                }
            }
        }
        fun frame(ms: Long = 64) = ui.run {
            waitForIdle()
            mainClock.advanceTimeBy(ms)
            val bounds = onNodeWithTag("terminal").fetchSemanticsNode().boundsInRoot
            runOnIdle {
                val image = Bitmap.createBitmap(bounds.width.toInt(), bounds.height.toInt(), Bitmap.Config.ARGB_8888)
                val canvas = Canvas(image)
                canvas.translate(-bounds.left, -bounds.top)
                view.draw(canvas)
                image
            }
        }
        val on = frame()
        val off = frame(500)
        assertFalse(on.sameAs(off))
        inputs.intValue++
        assertTrue(on.sameAs(frame()))

        terminal.append("\u001b[2D".encodeToByteArray())
        output.value = terminal.snapshot()
        val moved = frame()
        assertFalse(moved.sameAs(on))
        assertFalse(moved.sameAs(off))
        ui.onNodeWithText("你😀abc").assertExists()

        terminal.append("\u001b[?25l".encodeToByteArray())
        output.value = terminal.snapshot()
        assertTrue(off.sameAs(frame()))
        assertTrue(off.sameAs(frame(550)))
        terminal.append("\u001b[?25h".encodeToByteArray())
        output.value = terminal.snapshot()
        assertTrue(moved.sameAs(frame()))
        connected.value = false
        assertTrue(off.sameAs(frame()))
    }
}
