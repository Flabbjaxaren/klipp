package se.gendut.klipp

import android.net.Uri
import android.os.Looper
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.*
import java.io.File

/** The plan where files run out and pieces meet – and the app's fonts in styles their files lack. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class K90LayersPlanTest {
    private val ctx = RuntimeEnvironment.getApplication()

    private fun clip(id: Long, start: Double, dur: Double, srcIn: Double = 0.0, hold: Double? = null, text: TextSnap? = null) =
        ClipSnap(id, id, "c$id", start, dur, srcIn, 1.0, null, text = text, hold = hold)
    private fun x(effect: String, start: Double, dur: Double, from: Long?, to: Long?) = TransitionSnap(50, effect, start, dur, from, to)
    private fun plan(clips: List<ClipSnap>, vararg t: TransitionSnap, fileS: Double = 10.0) = LayerPlanner.plan(Snapshot(0.0, 25.0, false, false, emptyList(),
        SequenceSnap(1280, 720, 6.0, listOf(TrackSnap(1, "V1", false, false, clips, transitions = t.toList())), emptyList()))) { fileS }!!
    private fun times(l: Layer) = l.segs.map { Math.round(it.start * 1000) to Math.round(it.end * 1000) }

    /** Neither file has a frame outside its clip: the padding lies in the track, the moving clip above it. */
    @Test fun aDissolveBetweenWholeFilesHoldsTheirOutermostFrames() {
        val p = plan(listOf(clip(1, 0.0, 2.0), clip(2, 2.0, 2.0)), x("cross_dissolve", 1.5, 1.0, 1, 2), fileS = 2.0)
        val (over, base) = p.layers
        assertEquals(listOf(1500L to 2000L, 2000L to 2500L), times(over))
        assertEquals(listOf(SegSrc.Media(1, 1.5, 1.0), SegSrc.Media(2, 0.0, 1.0)), over.segs.map { it.src })
        assertEquals(listOf(Ramp(1.5, 2.5, 1f, 0f), Ramp(1.5, 2.5, 0f, 1f)), over.segs.map { it.ramp })
        assertTrue("nothing below: on black", over.segs.all { it.flat })
        assertEquals(listOf(0L to 1500L, 1500L to 2000L, 2000L to 2500L, 2500L to 4000L), times(base))
        assertEquals(SegSrc.Still(2, 0.0, HoldPick.From), base.segs[1].src)
        assertEquals(SegSrc.Still(1, 1.999, HoldPick.Last), base.segs[2].src)
    }

    @Test fun aFreezeFrameLiesUnderTheMovingClipOnEitherSideOfTheCut() {
        val first = plan(listOf(clip(1, 0.0, 2.0, hold = 1.0), clip(2, 2.0, 2.0, 1.0)), x("push", 1.5, 1.0, 1, 2)).layers
        assertEquals(listOf(SegSrc.Media(2, 0.5, 1.0)), first[0].segs.map { it.src })
        assertTrue(first[0].segs.single().fx!!.let { it.incoming && it.over })
        assertEquals("the freeze frame through the whole push", listOf(1L, 1L, 1L, 2L), first[1].segs.map { it.src.item })
        assertTrue(first[1].segs.last().windows.single().incoming)
        val second = plan(listOf(clip(1, 0.0, 2.0), clip(2, 2.0, 2.0, hold = 1.0)), x("cross_dissolve", 1.5, 1.0, 1, 2)).layers
        assertEquals(listOf(SegSrc.Media(1, 1.5, 1.0)), second[0].segs.map { it.src })
        assertEquals(Ramp(1.5, 2.5, 1f, 0f), second[0].segs.single().ramp)
        assertEquals(listOf(1L, 2L, 2L, 2L), second[1].segs.map { it.src.item })
    }

    @Test fun transitionsThatRunIntoEachOtherAreCutAndEmptyOnesLeftOut() {
        val clips = listOf(clip(1, 0.0, 2.0, 1.0), clip(2, 2.0, 1.0, 2.0), clip(3, 3.0, 2.0, 2.0))
        val over = plan(clips, x("cross_dissolve", 1.5, 1.1, 1, 2), x("cross_dissolve", 2.4, 1.1, 2, 3)).layers[0]
        assertEquals(listOf(1500L to 2000L, 2000L to 2600L, 2600L to 3000L, 3000L to 3500L), times(over))
        assertEquals("the shortened piece starts later in its file", 1.6, (over.segs[2].src as SegSrc.Media).srcIn, 1e-6)
        assertEquals(1, plan(clips, x("cross_dissolve", 2.0, 0.0, 1, 2), x("push", 1.5, 1.0, 1, 99), x("push", 1.5, 1.0, 98, 2)).layers.size)
    }

    @Test fun titlesDissolveOverEachOtherButDipOneAtATime() {
        val t = TextSnap("A", 100.0, null, null)
        fun titles(effect: String) = plan(listOf(clip(1, 0.0, 2.0, text = t), clip(2, 2.0, 2.0, text = t)), x(effect, 1.5, 1.0, 1, 2)).overlays
        val (a, b) = titles("cross_dissolve")
        assertEquals(2.5 to 1.5, a.shownTo to b.shownFrom)
        assertEquals(0.5f, a.alpha(2.0), 1e-6f); assertEquals(0.5f, b.alpha(2.0), 1e-6f)
        val (c, d) = titles("dip_to_black")
        assertEquals(2.0 to 2.0, c.shownTo to d.shownFrom)
        assertEquals(0f, c.alpha(2.0), 1e-6f); assertEquals(0f, d.alpha(2.0), 1e-6f); assertEquals(1f, d.alpha(2.5), 1e-6f)
    }

    @Test fun aHandleOutsideTheFileOrWithoutOne() {
        fun segs(c: ClipSnap, len: Double, offset: Double, fileS: Double?) = LayerPlanner.handleSegs(c, 1.0, len, offset, { fileS }, null, null)
        val c = clip(1, 0.0, 1.0)
        assertTrue(segs(c, 0.0, 0.0, 5.0).isEmpty())
        assertEquals(SegSrc.Still(1, 0.7), segs(c.copy(hold = 0.7), 1.0, 0.0, 5.0).single().src)
        for (unknown in listOf(null, 0.0)) assertEquals("the file's length isn't known", SegSrc.Media(1, 8.0, 1.0), segs(c, 1.0, 8.0, unknown).single().src)
        assertEquals("speed 0 reads as 1", 1.0, segs(c.copy(speed = 0.0), 1.0, 0.0, 5.0).single().dur, 1e-9)
        assertEquals(listOf(SegSrc.Still(1, 0.0), SegSrc.Media(1, 0.0, 1.0), SegSrc.Still(1, 0.999, HoldPick.Last)), segs(c, 2.0, -0.5, 1.0).map { it.src })
        for (bad in listOf("", "a:1", "1:b", "1:2:3:4")) assertNull(bad, Follow.parse(bad))
        assertEquals("a fade of no length is over", 1f, Ramp(1.0, 1.0, 0f, 1f).at(0.0), 0f)
    }

    // ---------------------------------------------------------------- fonts

    @Before @After fun forgetFonts() {
        for (f in listOf("dir", "assets")) Fonts::class.java.getDeclaredField(f).apply { isAccessible = true }.set(Fonts, null)
        (Fonts::class.java.getDeclaredField("cache").apply { isAccessible = true }.get(Fonts) as MutableMap<*, *>).clear()
        Fonts.custom.clear()
    }

    @Test fun aStyleTheFamilyLacksIsMadeFromTheOneItHas() {
        val dir = File(ctx.filesDir, "fonts").apply { mkdirs() }
        File(dir, ".import-1.tmp").writeText("half"); File(dir, "b.otf").writeText("no font"); File(dir, "A.ttf").writeText("no font")
        Fonts.init(ctx)
        assertFalse("an import cut off is cleared away", File(dir, ".import-1.tmp").exists())
        val anton = Fonts.typeface("Anton", bold = true, italic = true)
        assertTrue(anton.isBold && anton.isItalic)
        assertTrue("slanted by Android", Fonts.typeface("Caveat", bold = false, italic = true).isItalic)
        assertTrue(Fonts.typeface("DM Serif Display", bold = true, italic = true).isBold)
        val poppins = listOf(false to false, true to false, false to true, true to true).map { (b, i) -> Fonts.typeface("Poppins", b, i) }
        assertEquals("a file of its own for each style", 4, poppins.toSet().size)
        assertSame("made once", anton, Fonts.typeface("Anton", bold = true, italic = true))
        assertTrue("a font that is gone: the phone's sans", Fonts.typeface("Borta", bold = true, italic = false).isBold)
        Fonts.installed(emptyList()); Fonts.installed(listOf("A", "Ny"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("listed once", listOf("A", "b", "Ny"), Fonts.custom.toList())
    }

    @Test fun anImportedFontKeepsItsNameWhateverItsExtension() {
        val uri = Uri.parse("content://k90/font")
        shadowOf(ctx.contentResolver).registerInputStreamSupplier(uri) { ctx.assets.open("fonts/Anton/Regular.ttf") }
        repeat(2) { assertEquals("Min font", Fonts.import(ctx, uri, "Min font.woff")) }
        assertEquals(listOf("Min font"), Fonts.custom.toList())
        assertTrue(File(ctx.filesDir, "fonts/Min font.ttf").length() > 1000)
    }
}
