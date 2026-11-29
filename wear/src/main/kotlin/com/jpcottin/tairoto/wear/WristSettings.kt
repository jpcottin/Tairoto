package com.jpcottin.tairoto.wear

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jpcottin.tairoto.world.TimeOfDay

/** The watch's settings, kept on the watch. */
class WristPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("wrist", Context.MODE_PRIVATE)

    var timeOfDay: TimeOfDay
        get() = TimeOfDay.parse(prefs.getString(KEY_TIME, null)) ?: TimeOfDay.LOCAL
        set(value) = prefs.edit().putString(KEY_TIME, value.name).apply()

    private companion object {
        const val KEY_TIME = "timeOfDay"
    }
}

object WristTags {
    const val SETTINGS = "wrist_settings"
    const val PANEL = "wrist_settings_panel"
    const val DONE = "wrist_settings_done"
    fun choice(t: TimeOfDay) = "wrist_time_${t.name.lowercase()}"
}

private val Foam = Color(0xFFE6FBF7)
private val SeaGlass = Color(0xFF7FE3D2)
private val Deep = Color(0xFF06232B)

/** What each choice is called on the watch. */
fun TimeOfDay.label(): String = when (this) {
    TimeOfDay.LOCAL -> "Local time"
    TimeOfDay.DAY -> "Always day"
    TimeOfDay.NIGHT -> "Always night"
}

/** A small gear at the bottom of the round screen, out of the way of the fish. */
@Composable
fun SettingsButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(Deep.copy(alpha = 0.55f))
            .border(1.dp, Foam.copy(alpha = 0.35f), CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Settings" }
            .testTag(WristTags.SETTINGS),
        contentAlignment = Alignment.Center,
    ) {
        Gear(Modifier.size(20.dp))
    }
}

/** A gear drawn with lines: the watch app carries no icon library. */
@Composable
private fun Gear(modifier: Modifier) {
    Canvas(modifier) {
        val c = Offset(size.width / 2, size.height / 2)
        val r = size.minDimension / 2
        val w = r * 0.28f
        for (i in 0 until 8) {
            val a = Math.PI * i / 4
            val dir = Offset(Math.cos(a).toFloat(), Math.sin(a).toFloat())
            drawLine(Foam, c + dir * (r * 0.55f), c + dir * (r * 0.95f), strokeWidth = w, cap = StrokeCap.Round)
        }
        drawCircle(Foam, r * 0.55f, c, style = Stroke(width = w))
    }
}

/**
 * Day and night on the watch: by the clock, or always one of them. The
 * lagoon shows through, so a choice is seen at once; Done (or back) closes.
 */
@Composable
fun WristSettingsPanel(timeOfDay: TimeOfDay, onChoose: (TimeOfDay) -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    Box(
        modifier
            .fillMaxSize()
            .background(Deep.copy(alpha = 0.72f))
            // The lagoon underneath gets no touch while the settings are open (a tap would feed it).
            .pointerInput(Unit) { detectTapGestures { } }
            .testTag(WristTags.PANEL),
        contentAlignment = Alignment.Center,
    ) {
        // A round screen: everything stays within the middle 70 % of its width, and scrolls (a finger,
        // or the crown) when it is taller than the screen: a small watch, or a large font.
        Column(
            Modifier
                .fillMaxWidth(0.7f)
                .onRotaryScrollEvent {
                    scope.launch { scroll.scrollBy(it.verticalScrollPixels) }
                    true
                }
                .focusRequester(focus)
                .focusable()
                .verticalScroll(scroll)
                .padding(vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BasicText("Time of day", style = TextStyle(color = Foam, fontSize = 14.sp, fontWeight = FontWeight.SemiBold))
            for (t in TimeOfDay.entries) {
                val on = t == timeOfDay
                Pill(
                    t.label(),
                    filled = on,
                    onClick = { onChoose(t) },
                    modifier = Modifier.semantics { selected = on }.testTag(WristTags.choice(t)),
                )
            }
            Pill("Done", filled = false, onClick = onClose, modifier = Modifier.padding(top = 2.dp).testTag(WristTags.DONE), quiet = true)
        }
    }
    // The crown scrolls the settings while they are open (it zooms the lagoon again once they close).
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
}

@Composable
private fun Pill(text: String, filled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, quiet: Boolean = false) {
    val shape = RoundedCornerShape(50)
    BasicText(
        text,
        style = TextStyle(
            color = if (filled) Deep else Foam,
            fontSize = 13.sp,
            fontWeight = if (filled) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.Center,
        ),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .wrapContentHeight(Alignment.CenterVertically)
            .clip(shape)
            .background(if (filled) SeaGlass else Color.Transparent)
            .border(1.dp, Foam.copy(alpha = if (quiet) 0.2f else 0.4f), shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 8.dp),
    )
}

@Preview(device = "id:wearos_small_round", showBackground = true, backgroundColor = 0xFF0B4F5C)
@Composable
private fun SettingsPanelPreview() {
    WristSettingsPanel(TimeOfDay.LOCAL, {}, {})
}

@Preview(device = "id:wearos_large_round", showBackground = true, backgroundColor = 0xFF0B4F5C)
@Composable
private fun SettingsPanelNightPreview() {
    WristSettingsPanel(TimeOfDay.NIGHT, {}, {})
}

@Preview(device = "id:wearos_small_round", showBackground = true, backgroundColor = 0xFF0B4F5C)
@Composable
private fun SettingsButtonPreview() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        SettingsButton({}, Modifier.padding(bottom = 10.dp))
    }
}
