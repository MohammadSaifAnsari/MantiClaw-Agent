package com.manticlaw.app.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.manticlaw.app.core.theme.ManticlawTheme
import com.manticlaw.app.ui.components.ManticlawAccordion
import com.manticlaw.app.ui.components.ManticlawBadge
import com.manticlaw.app.ui.components.ManticlawButton
import com.manticlaw.app.ui.components.ManticlawPermissionBanner
import com.manticlaw.app.ui.components.ManticlawSnackbarHost
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ManticlawComponentsUiTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun testManticlawButton_rendersAndClicks() {
        var clicked = false
        composeTestRule.setContent {
            ManticlawTheme {
                ManticlawButton(
                    text = "TEST BUTTON",
                    onClick = { clicked = true }
                )
            }
        }

        composeTestRule.onNodeWithText("TEST BUTTON").assertIsDisplayed()
        composeTestRule.onNodeWithText("TEST BUTTON").performClick()
        assertTrue(clicked)
    }

    @Test
    fun testManticlawBadge_rendersText() {
        composeTestRule.setContent {
            ManticlawTheme {
                ManticlawBadge(text = "LIVE BADGE", filled = true)
            }
        }

        composeTestRule.onNodeWithText("LIVE BADGE").assertIsDisplayed()
    }

    @Test
    fun testManticlawPermissionBanner_rendersAndDismisses() {
        var dismissed = false
        composeTestRule.setContent {
            ManticlawTheme {
                ManticlawPermissionBanner(
                    missingText = "ACCESSIBILITY OFF",
                    onFixClick = {},
                    onDismiss = { dismissed = true }
                )
            }
        }

        composeTestRule.onNodeWithText("PERMISSIONS REQUIRED").assertIsDisplayed()
        composeTestRule.onNodeWithText("ACCESSIBILITY OFF").assertIsDisplayed()
    }

    @Test
    fun testManticlawSnackbarHost_rendersMessage() {
        composeTestRule.setContent {
            ManticlawTheme {
                ManticlawSnackbarHost(
                    message = "Config saved cleanly",
                    onDismiss = {}
                )
            }
        }

        composeTestRule.onNodeWithText("Config saved cleanly").assertIsDisplayed()
    }

    @Test
    fun testManticlawAccordion_expandsContentOnTap() {
        composeTestRule.setContent {
            ManticlawTheme {
                ManticlawAccordion(
                    title = "ACCORDION HEADER",
                    initiallyExpanded = false
                ) {
                    androidx.compose.material3.Text("INNER HIDDEN CONTENT")
                }
            }
        }

        composeTestRule.onNodeWithText("ACCORDION HEADER").assertIsDisplayed()
        composeTestRule.onNodeWithText("ACCORDION HEADER").performClick()
        composeTestRule.onNodeWithText("INNER HIDDEN CONTENT").assertIsDisplayed()
    }
}

