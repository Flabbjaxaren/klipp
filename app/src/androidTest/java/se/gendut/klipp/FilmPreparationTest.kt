package se.gendut.klipp

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import se.gendut.klipp.engine.*

class FilmPreparationTest {
    @Test fun cancelBeforeEncodingThenPrepareBothNodes() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        Spektra.init(context)
        val file = File(context.cacheDir, "film-preparation.mp4")
        inst.context.assets.open("signals/hlg.mp4").use { file.writeBytes(it.readBytes()) }
        val uri = Uri.fromFile(file)
        fun composition(nodes: List<FilmEffect>): Composition {
            val item = EditedMediaItem.Builder(MediaItem.fromUri(uri))
                .setRemoveAudio(true).setEffects(Effects(emptyList(), nodes)).build()
            val seq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                .addItem(item).addItem(item).build()
            return Composition.Builder(listOf(seq)).build()
        }
        val events = mutableListOf<Int?>()
        Exporter.prepareFilm(context, composition(emptyList()), null) { events.add(it) }
        check(events.isEmpty())
        val film = Film(diffusion = "black_pro_mist", enlargerDiffusion = "glimmerglass")
        val comp = composition(listOf(FilmEffect(film), FilmEffect(film.copy(boostEv = 1f), refShort = 512)))
        val out = File(context.cacheDir, "cancel-film-test.mp4")
        out.delete()
        val job = launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext[kotlinx.coroutines.Job]!!
            Exporter.transform(context, comp, out, ExportSettings(), false, onFilmProgress = {
                events.add(it)
                if (it == 25) owner.cancel()
            }) {}
        }
        job.start()
        job.join()
        check(job.isCancelled && !out.exists() && events == listOf(0, 25, null)) { events }
        events.clear()
        Exporter.prepareFilm(context, comp, null) { events.add(it) }
        check(events == listOf(0, 25, 50, 75, 100, null)) { events }
        file.delete()
        Unit
    }
}
