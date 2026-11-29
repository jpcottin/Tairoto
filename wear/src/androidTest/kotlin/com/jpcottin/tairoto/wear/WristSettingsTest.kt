package com.jpcottin.tairoto.wear

import androidx.compose.foundation.layout.Box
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
}
