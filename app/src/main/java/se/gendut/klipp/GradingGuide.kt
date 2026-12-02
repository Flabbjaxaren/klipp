package se.gendut.klipp

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Settings → Grading for beginners: from log footage to a finished picture, in tabs (Steps, Film, LUTs, Tips). */
@Composable
fun GradingGuide() {
    val pages = listOf(
        listOf(R.string.guide_step1_title to R.string.guide_step1, R.string.guide_step2_title to R.string.guide_step2,
            R.string.guide_step3_title to R.string.guide_step3, R.string.guide_step4_title to R.string.guide_step4,
            R.string.guide_step5_title to R.string.guide_step5),
        listOf(R.string.guide_film1_title to R.string.guide_film1, R.string.guide_film2_title to R.string.guide_film2),
        listOf(R.string.guide_lut1_title to R.string.guide_lut1, R.string.guide_lut2_title to R.string.guide_lut2),
        listOf(R.string.guide_tip1_title to R.string.guide_tip1, R.string.guide_tip2_title to R.string.guide_tip2,
            R.string.guide_tip3_title to R.string.guide_tip3),
    )
    var tab by rememberSaveable { mutableIntStateOf(0) }
    ConnectedToggleGroup(
        listOf(stringResource(R.string.guide_tab_steps), stringResource(R.string.guide_tab_film), stringResource(R.string.guide_tab_luts), stringResource(R.string.guide_tab_tips)),
        tab, { tab = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), height = 40.dp, tag = { "guide:tab$it" },
    )
    for ((title, text) in pages[tab]) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("guide:item")) {
            Text(stringResource(title), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(stringResource(text), color = K.OnSurfaceVar, fontSize = 13.sp, lineHeight = 19.sp, modifier = Modifier.padding(top = 2.dp))
        }
    }
}
