package com.jpcottin.tairoto.wear

import androidx.compose.foundation.layout.Box
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jpcottin.tairoto.world.TimeOfDay
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WristSettingsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun theGearOpensTheSettingsAndAChoiceIsKept() {
        val chosen = ArrayList<TimeOfDay>()
        compose.setContent {
            var open by remember { mutableStateOf(false) }
            var time by remember { mutableStateOf(TimeOfDay.LOCAL) }
            Box {
                if (open) WristSettingsPanel(time, { time = it; chosen += it }, { open = false })
                else SettingsButton({ open = true })
            }
        }
        compose.onNodeWithTag(WristTags.SETTINGS).performClick()
        compose.onNodeWithTag(WristTags.PANEL).assertIsDisplayed()
        compose.onNodeWithTag(WristTags.choice(TimeOfDay.LOCAL)).assertIsSelected()
        compose.onNodeWithTag(WristTags.choice(TimeOfDay.NIGHT)).performClick()
        compose.onNodeWithTag(WristTags.choice(TimeOfDay.NIGHT)).assertIsSelected()
        compose.onNodeWithTag(WristTags.choice(TimeOfDay.LOCAL)).assertIsNotSelected()
        assertEquals(listOf(TimeOfDay.NIGHT), chosen)
        compose.onNodeWithTag(WristTags.DONE).performClick()
        compose.onNodeWithTag(WristTags.PANEL).assertDoesNotExist()
        compose.onNodeWithTag(WristTags.SETTINGS).assertIsDisplayed()
    }

    @Test fun aTapOnTheSettingsBackdropDoesNotReachTheLagoonUnderneath() {
        var lagoonTaps = 0
        compose.setContent {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().testTag("lagoon").pointerInput(Unit) { detectTapGestures { lagoonTaps++ } })
                WristSettingsPanel(TimeOfDay.LOCAL, {}, {})
            }
        }
        // Near the top left corner: the backdrop, away from every choice.
        compose.onNodeWithTag(WristTags.PANEL).performTouchInput { click(Offset(width * 0.12f, height * 0.5f)) }
        compose.waitForIdle()
        assertEquals(0, lagoonTaps)
        compose.onNodeWithTag(WristTags.DONE).performScrollTo().assertIsDisplayed()
    }
}
