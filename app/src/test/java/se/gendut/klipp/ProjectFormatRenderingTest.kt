package se.gendut.klipp

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.*

/** The bridge reads the matching .fcproj in rust/tests/project_format.rs. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ProjectFormatRenderingTest {
    @Test fun alpha17TitlesAndAdjacentCaptions() {
        for (name in listOf("wide", "tall")) {
            val json = checkNotNull(javaClass.getResourceAsStream("/projects/alpha17/$name.json"))
                .bufferedReader().use { it.readText() }
            val plan = checkNotNull(LayerPlanner.plan(Snapshot.parse(JSONObject(json))) { null })
            val title = plan.overlays.single { it.overlay is Overlay.Title }
            val text = (title.overlay as Overlay.Title).t
            val wide = name == "wide"
            val look = if (wide) TitleLook(TitleTemplate.LOWER_THIRD, TitleAnim.BOUNCE)
                else TitleLook(TitleTemplate.FREE, TitleAnim.SLIDE, caps = true, opacity = 0.75f)
            assertEquals(look, text.look)
            val w = if (wide) 1920 else 1080
            val h = if (wide) 1080 else 1920
            val reference = TextSnap("Åsa Öberg", 80.0, w / 2.0, h / 2.0, name = look.encode())
            assertTrue(TitleArt.draw(reference, w, h).sameAs(TitleArt.draw(text, w, h)))
            for (frame in 0 until 100) {
                val t = frame / 25.0
                val p = placementOf(title, t, w, h)
                val pose = TitleMotion.pose(look, t, 4.0, w, h)
                assertEquals(pose.scale * (1f + minOf(frame, 50) / 200f), p.scale, 0.0001f)
                assertEquals(pose.alpha, p.alpha, 0.0001f)
                val shown = plan.overlays.filter { it.shows(t) }.mapNotNull { (it.overlay as? Overlay.Caption)?.text }
                assertEquals("Frame $frame", when (frame) {
                    in 4..25 -> listOf("Första raden")
                    in 26..74 -> listOf("Här är\nnästa.")
                    else -> emptyList<String>()
                }, shown)
            }
        }
    }
}
