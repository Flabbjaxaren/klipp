package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class EdgeTransitionTest {
    // (the bridge test edge_crossfade_replaces_in_one_step_and_atomically checks what the command does in the engine)
    @Test fun aNewLengthOverAnOldTransitionIsOneBridgeEditThatReplacesIt() {
        val (cmd, p) = EdgeTransition.command(7, edgeIn = true, frames = 20, audio = false, old = listOf(3L))!!
        assertEquals("klipp.fadeAtCut", cmd)
        assertEquals(true, p.getBoolean("cross"))
        assertEquals(listOf(7L, 20, "in", "cross_dissolve", false), listOf(p.getLong("clip"), p.getInt("frames"), p.getString("edge"), p.getString("effect"), p.getBoolean("audio")))
        // audio: Constant Power, the out edge
        val (acmd, a) = EdgeTransition.command(9, edgeIn = false, frames = 0, audio = true, old = emptyList())!!
        assertEquals("klipp.fadeAtCut", acmd)
        assertEquals(listOf(1, "out", "constant_power", true, true), listOf(a.getInt("frames"), a.getString("edge"), a.getString("effect"), a.getBoolean("audio"), a.getBoolean("cross")))
    }

    @Test fun noLengthRemovesWhatIsOnTheEdgeAndNothingIsNothing() {
        val (cmd, p) = EdgeTransition.command(7, edgeIn = true, frames = null, audio = false, old = listOf(3L, 4L))!!
        assertEquals("sequence.removeTransition", cmd)
        assertEquals("[3,4]", p.getJSONArray("transitions").toString())
        assertNull(EdgeTransition.command(7, edgeIn = true, frames = null, audio = false, old = emptyList()))
    }
}
