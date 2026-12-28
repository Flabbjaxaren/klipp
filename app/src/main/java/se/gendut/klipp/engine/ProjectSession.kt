package se.gendut.klipp.engine

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import se.gendut.klipp.DuckMark
import se.gendut.klipp.SameFrames

/**
 * What [ProjectController] holds for the project that is open, beside the engine. Another project gets a new one:
 * clip and media numbers start from 1 in every project, so nothing kept by number may follow along.
 */
internal class ProjectSession {
    /** Media item → its file's address. */
    val uris = mutableMapOf<Long, Uri>()
    /** Addresses of media that couldn't be opened – saved anyway, otherwise they're gone after the next save. */
    val offline = mutableMapOf<Long, Uri>()
    /**
     * The missing files linked in this session, a step the user can undo: item → the address it had and the file it
     * got. Keeps [uris] and [offline] with the engine's undo and redo.
     */
    val relinked = HashMap<Long, Pair<Uri?, Uri>>()
    /** Missing files the last folder search found only other files of the same name for, asked one by one. */
    var relinkDoubts by mutableStateOf<List<RelinkDoubt>>(emptyList())
    val crawSources = mutableStateMapOf<Long, CrawSource>()
    /** RAW develops that replaced one another with the same frames. */
    val sameFrames = SameFrames()
    /**
     * Per media item: the address and content generation ([SourceIds]) its transcript and analyses in this project were
     * made of – saved with the links ("gen"), set again when a change has been dealt with. Without it, a change found
     * while another project was open, or one found just before the app died with this project unsaved, left the old
     * file's words and analyses in the project for good.
     */
    val analysedGens = HashMap<Long, Pair<String, Int>>()
    /** The open files the engine reads by number: closed only once the engine has let go of the project. */
    val fds = mutableListOf<ParcelFileDescriptor>()

    /**
     * The auto captions' word times: put in each snapshot, saved in the side file. Those of captions edited or undone
     * stay for the session, so an Undo or Redo finds them; only what still fits is saved.
     */
    var wordTimes = CaptionWordTimes.EMPTY
    /** The marks earlier ducking runs replaced: Undo brings such a run's curve back, but not its mark. */
    val pastDucking = LinkedHashSet<Pair<Long, DuckMark>>()
    /** The audio tracks (ids) whose words the transcript view leaves out. */
    var hiddenTranscriptTracks by mutableStateOf(emptySet<Long>())
    /** What Copy took (empty = nothing to paste): the clips as they were, for finding their copies after a paste. */
    var copied: List<CopiedClip> = emptyList()

    /**
     * The choices for the sequence the project doesn't have yet (made at the first import): see [PendingSequence]. Kept
     * in the side file – in memory only, a Mono project reopened before it had a sequence got a Stereo one.
     */
    var pendingSeq = PendingSequence()
    /** The provisional format, while no video and no choice in Project settings has decided it. */
    var openFormat: SequenceFormat? = null

    fun close() {
        fds.forEach { runCatching { it.close() } }
        fds.clear()
    }
}
