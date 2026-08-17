package com.manticlaw.app.agent.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AppSkillProfilesTest {

    private lateinit var profiles: AppSkillProfiles

    @Before
    fun setUp() {
        profiles = AppSkillProfiles()
    }

    @Test
    fun testCameraProfiles() {
        assertTrue(profiles.hasProfile("com.sec.android.app.camera"))
        assertTrue(profiles.hasProfile("com.google.android.GoogleCamera"))
        val shutterIds = profiles.viewIdsFor("com.sec.android.app.camera", "shutter")
        assertTrue(shutterIds.contains("shutter_button"))
    }

    @Test
    fun testEmailProfiles() {
        assertTrue(profiles.hasProfile("com.google.android.gm"))
        assertTrue(profiles.hasProfile("com.microsoft.office.outlook"))
        val composeIds = profiles.viewIdsFor("com.google.android.gm", "compose")
        assertTrue(composeIds.contains("compose_button"))
        val sendIds = profiles.viewIdsFor("com.microsoft.office.outlook", "send")
        assertTrue(sendIds.contains("action_send"))
    }

    @Test
    fun testMapsProfile() {
        assertTrue(profiles.hasProfile("com.google.android.apps.maps"))
        val searchIds = profiles.viewIdsFor("com.google.android.apps.maps", "search")
        assertTrue(searchIds.contains("search_omnibox_text_box"))
    }

    @Test
    fun testFilesProfile() {
        assertTrue(profiles.hasProfile("com.google.android.apps.nbu.files"))
        val browseIds = profiles.viewIdsFor("com.google.android.apps.nbu.files", "browse")
        assertTrue(browseIds.contains("browse_tab"))
    }

    @Test
    fun testUnknownPackage() {
        assertFalse(profiles.hasProfile("com.example.unknownapp"))
        assertTrue(profiles.viewIdsFor("com.example.unknownapp", "compose").isEmpty())
    }
}
