package androidx.media3.transformer

import androidx.media3.common.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Where the next clip of an export starts when a clip's file ended before the clip (SequenceAssetLoader, see KLIPP.md). */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
class KlippItemLengthTest {
    private fun item(silent: Boolean, durationUs: Long? = 4_020_000) = EditedMediaItem.Builder(
        MediaItem.Builder().setUri("file:///a.mp4").setClippingConfiguration(
            MediaItem.ClippingConfiguration.Builder().setStartPositionUs(33_333).setEndPositionUs(4_020_000).build()).build())
        .setRemoveAudio(silent).apply { durationUs?.let { setDurationUs(it) } }.build()

    @Test fun aSilentClipKeepsItsLengthWhenItsFileEndsBeforeIt() {
        assertEquals(3_986_667, SequenceAssetLoader.klippItemLengthUs(item(true), 3_966_667))
        assertEquals("a longer read isn't cut", 4_000_000, SequenceAssetLoader.klippItemLengthUs(item(true), 4_000_000))
    }

    @Test fun withSoundOrWithoutALengthItIsAsRead() {
        assertEquals(3_966_667, SequenceAssetLoader.klippItemLengthUs(item(false), 3_966_667))
        assertEquals(3_966_667, SequenceAssetLoader.klippItemLengthUs(item(true, null), 3_966_667))
    }
}
