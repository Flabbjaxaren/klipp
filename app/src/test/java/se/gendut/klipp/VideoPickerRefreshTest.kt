package se.gendut.klipp

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.core.app.ActivityOptionsCompat
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The import page's pull to read the list again: on an empty list too, not without access (F0095). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class VideoPickerRefreshTest {
    @get:Rule val rule = createComposeRule()

    /** The phone's media: the sound files [names], nothing else (a sound's card needs no thumbnail). */
    class MediaProvider : ContentProvider() {
        companion object { @Volatile var names: List<String> = emptyList() }
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
            val cols = projection ?: arrayOf(MediaStore.MediaColumns._ID)
            val out = MatrixCursor(cols)
            if ("audio" in uri.pathSegments) names.forEachIndexed { i, name ->
                out.addRow(cols.map<String, Any?> { c ->
                    when (c) {
                        MediaStore.MediaColumns._ID -> i + 1L
                        MediaStore.MediaColumns.DISPLAY_NAME -> name
                        MediaStore.MediaColumns.BUCKET_DISPLAY_NAME -> "Music"
                        else -> 1000L
                    }
                })
            }
            return out
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }

    /** Permission questions go nowhere: the page stays as it is before an answer. */
    private val silent = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {}
        }
    }

    private val ctx get() = RuntimeEnvironment.getApplication()

    @Before fun media() {
        MediaProvider.names = emptyList()
        Robolectric.setupContentProvider(MediaProvider::class.java, MediaStore.AUTHORITY)
    }

    private fun show() {
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides silent) { KlippTheme { VideoPickerScreen({}, {}, {}) } }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("videoPicker:kind:2").performClick()
        rule.waitForIdle()
    }

    private fun waitForCard(name: String) =
        rule.waitUntil(5000) { rule.onAllNodesWithTag("video:$name").fetchSemanticsNodes().isNotEmpty() }

    private fun pull() = rule.onNodeWithTag("videoPicker:refresh").performTouchInput { swipeDown() }

    @Test fun anEmptyListIsReadAgainWhenPulledDown() {
        shadowOf(ctx).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
        show()
        val none = ctx.getString(R.string.videopicker_none_audio)
        rule.waitUntil(5000) { rule.onAllNodesWithText(none).fetchSemanticsNodes().isNotEmpty() }
        // a file made meanwhile (another app beside this one) comes with the pull
        MediaProvider.names = listOf("one.m4a")
        pull()
        waitForCard("one.m4a")
        rule.onNodeWithText(none).assertDoesNotExist()
        // and the filled list is still pulled down as before
        MediaProvider.names = listOf("one.m4a", "two.m4a")
        pull()
        waitForCard("two.m4a")
    }

    @Test fun withoutAccessThePageOffersItAndHasNoPull() {
        show()
        rule.onNodeWithText(ctx.getString(R.string.videopicker_access_audio)).assertExists()
        rule.onNodeWithTag("videoPicker:refresh").assertDoesNotExist()
    }
}
