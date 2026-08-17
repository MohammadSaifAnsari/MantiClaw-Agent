package com.manticlaw.app.agent.tools

import javax.inject.Inject
import javax.inject.Singleton

/**
 * App-specific skill profiles — per-package-name knowledge that helps the agent
 * interact with apps whose UI varies across OEMs (especially camera apps).
 *
 * When [tap_element]("Shutter") is called, the executor tries in order:
 *   1. Text/content-description match (language-dependent)
 *   2. Known view IDs for the current foreground package (language-independent)
 *   3. VLM-based visual tap (last resort)
 *
 * This registry provides the view IDs for step 2. It's keyed by package name,
 * with a generic fallback for unknown camera apps.
 *
 * To add support for a new OEM's camera app, add an entry here with the
 * package name and the known view ID resource names for the shutter button,
 * mode switcher, flip camera, etc.
 */
@Singleton
class AppSkillProfiles @Inject constructor() {

    /**
     * Per-package view ID mappings. Each entry maps a logical action name
     * (e.g. "shutter", "flip_camera", "mode_switch") to the view ID resource
     * name (e.g. "com.sec.android.app.camera:id/shutter_button").
     */
    private val profiles: Map<String, Map<String, List<String>>> = mapOf(
        // Samsung camera
        "com.sec.android.app.camera" to mapOf(
            "shutter" to listOf(
                "shutter_button", "shutter_button_normal", "thumbnail_aim_button",
                "shutter_btn", "btn_shutter", "shutter_view", "camera_capture_button",
            ),
            "flip_camera" to listOf("front_back_switcher", "camera_flip_button", "switch_camera", "camera_switch"),
            "mode_switch" to listOf("mode_switcher", "mode_list_view", "mode_picker"),
            "video_mode" to listOf("video_mode_button", "mode_video", "video_button"),
            "gallery" to listOf("thumbnail_button", "review_thumbnail", "thumbnail"),
        ),
        // Google Pixel camera
        "com.google.android.GoogleCamera" to mapOf(
            "shutter" to listOf(
                "shutter_button", "gcam_shutter_button", "shutter_btn",
                "camera_capture_button", "btn_shutter", "shutter_view",
            ),
            "flip_camera" to listOf("front_back_switcher", "camera_flip_button", "camera_switch"),
            "mode_switch" to listOf("mode_switcher", "mode_picker"),
            "video_mode" to listOf("video_mode_button", "video_button"),
            "gallery" to listOf("thumbnail_button", "review_thumbnail", "thumbnail"),
        ),
        // Google Camera mods (Arnova8G2, BSG, Urnyx, etc.)
        "org.codeaurora.snapcam" to mapOf(
            "shutter" to listOf("shutter_button", "shutter_btn", "btn_shutter"),
            "flip_camera" to listOf("front_back_switcher", "camera_flip_button", "camera_switch"),
            "mode_switch" to listOf("mode_switcher"),
            "video_mode" to listOf("video_mode_button"),
            "gallery" to listOf("thumbnail_button", "thumbnail"),
        ),
        "com.google.android.apps.cameralite" to mapOf(
            "shutter" to listOf("shutter_button", "shutter_btn", "capture_button"),
            "flip_camera" to listOf("camera_flip_button", "camera_switch"),
            "mode_switch" to listOf("mode_switcher"),
            "video_mode" to listOf("video_mode_button"),
            "gallery" to listOf("thumbnail"),
        ),
        "com.google.android.apps.cameraslite" to mapOf(
            "shutter" to listOf("shutter_button", "shutter_btn", "capture_button"),
            "flip_camera" to listOf("camera_flip_button", "camera_switch"),
            "mode_switch" to listOf("mode_switcher"),
            "video_mode" to listOf("video_mode_button"),
            "gallery" to listOf("thumbnail"),
        ),
        // AOSP / LineageOS / Xiaomi MIUI camera
        // Note: MIUI uses the same package name as AOSP ("com.android.camera") but
        // with different view IDs. We merge both sets of IDs so the agent can
        // interact with either variant without runtime OEM detection.
        "com.android.camera" to mapOf(
            "shutter" to listOf(
                "shutter_button", "shutter_button_normal", "v9_shutter_button",
                "shutter_btn", "camera_capture_button", "btn_shutter",
                "miui_shutter_button", "v10_shutter_button", "shutter_view",
                "capture_button", "camera_shutter",
            ),
            "flip_camera" to listOf("camera_switch", "camera_switcher", "front_back_switcher", "camera_flip_button"),
            "mode_switch" to listOf("mode_picker", "mode_switcher", "mode_list"),
            "video_mode" to listOf("video_button", "video_mode_button", "mode_video"),
            "gallery" to listOf("thumbnail", "thumbnail_button", "review_thumbnail"),
        ),
        "com.android.camera2" to mapOf(
            "shutter" to listOf("shutter_button", "shutter_button_normal", "shutter_btn", "btn_shutter"),
            "flip_camera" to listOf("camera_switch", "front_back_switcher"),
            "mode_switch" to listOf("mode_picker", "mode_switcher"),
            "video_mode" to listOf("video_button", "video_mode_button"),
            "gallery" to listOf("thumbnail", "thumbnail_button"),
        ),
        // Xiaomi MIUI camera (standalone package on some HyperOS builds)
        "com.miui.camera" to mapOf(
            "shutter" to listOf(
                "shutter_button", "miui_shutter_button", "v9_shutter_button",
                "v10_shutter_button", "shutter_btn", "capture_button",
            ),
            "flip_camera" to listOf("camera_switch", "camera_switcher"),
            "mode_switch" to listOf("mode_picker", "mode_list"),
            "video_mode" to listOf("video_button", "video_mode_button"),
            "gallery" to listOf("thumbnail", "thumbnail_button"),
        ),
        // OPPO / Realme ColorOS camera
        "com.oppo.camera" to mapOf(
            "shutter" to listOf(
                "shutter_button", "camera_shutter", "shutter_btn",
                "btn_shutter", "capture_button",
            ),
            "flip_camera" to listOf("switch_camera", "camera_switch", "front_back_switcher"),
            "mode_switch" to listOf("mode_picker", "mode_switcher"),
            "video_mode" to listOf("video_mode", "video_button"),
            "gallery" to listOf("preview_surface", "thumbnail", "thumbnail_button"),
        ),
        "com.coloros.camera" to mapOf(
            "shutter" to listOf(
                "shutter_button", "camera_shutter", "shutter_btn",
                "btn_shutter", "capture_button",
            ),
            "flip_camera" to listOf("switch_camera", "camera_switch"),
            "mode_switch" to listOf("mode_picker"),
            "video_mode" to listOf("video_mode", "video_button"),
            "gallery" to listOf("thumbnail", "thumbnail_button"),
        ),
        // Realme standalone camera app
        "com.realme.camera" to mapOf(
            "shutter" to listOf("shutter_button", "camera_shutter", "shutter_btn"),
            "flip_camera" to listOf("switch_camera", "camera_switch"),
            "mode_switch" to listOf("mode_picker"),
            "video_mode" to listOf("video_mode"),
            "gallery" to listOf("thumbnail"),
        ),
        // OnePlus camera (OxygenOS / HydrogenOS)
        "com.oneplus.camera" to mapOf(
            "shutter" to listOf(
                "shutter_button", "camera_shutter", "shutter_btn",
                "btn_shutter", "capture_button", "op_shutter_button",
            ),
            "flip_camera" to listOf("switch_camera", "camera_switch", "front_back_switcher"),
            "mode_switch" to listOf("mode_picker", "mode_switcher"),
            "video_mode" to listOf("video_mode", "video_button"),
            "gallery" to listOf("thumbnail", "thumbnail_button"),
        ),
        "com.oplus.camera" to mapOf(
            "shutter" to listOf("shutter_button", "camera_shutter", "shutter_btn"),
            "flip_camera" to listOf("switch_camera", "camera_switch"),
            "mode_switch" to listOf("mode_picker"),
            "video_mode" to listOf("video_mode"),
            "gallery" to listOf("thumbnail"),
        ),
        // Vivo camera (FunTouch OS / OriginOS)
        "com.vivo.camera" to mapOf(
            "shutter" to listOf(
                "shutter_button", "camera_shutter", "shutter_btn",
                "btn_shutter", "capture_button",
            ),
            "flip_camera" to listOf("switch_camera", "camera_switch"),
            "mode_switch" to listOf("mode_picker"),
            "video_mode" to listOf("video_mode", "video_button"),
            "gallery" to listOf("thumbnail"),
        ),
        "com.bbk.camera" to mapOf(
            "shutter" to listOf("shutter_button", "camera_shutter"),
            "flip_camera" to listOf("switch_camera"),
            "mode_switch" to listOf("mode_picker"),
            "video_mode" to listOf("video_mode"),
            "gallery" to listOf("thumbnail"),
        ),
        // Huawei / Honor camera (EMUI / Magic UI)
        "com.huawei.camera" to mapOf(
            "shutter" to listOf(
                "shutter_button", "camera_shutter", "shutter_btn",
                "btn_shutter", "capture_button", "hw_shutter_button",
            ),
            "flip_camera" to listOf("switch_camera", "camera_switch", "front_back_switcher"),
            "mode_switch" to listOf("mode_picker", "mode_switcher"),
            "video_mode" to listOf("video_mode", "video_button"),
            "gallery" to listOf("thumbnail", "thumbnail_button"),
        ),
        "com.hihonor.camera" to mapOf(
            "shutter" to listOf("shutter_button", "camera_shutter", "shutter_btn"),
            "flip_camera" to listOf("switch_camera", "camera_switch"),
            "mode_switch" to listOf("mode_picker"),
            "video_mode" to listOf("video_mode"),
            "gallery" to listOf("thumbnail"),
        ),
        // Motorola camera
        "com.motorola.cameraone" to mapOf(
            "shutter" to listOf("shutter_button", "shutter_btn", "btn_shutter", "capture_button"),
            "flip_camera" to listOf("switch_camera", "camera_switch"),
            "mode_switch" to listOf("mode_picker"),
            "video_mode" to listOf("video_mode", "video_button"),
            "gallery" to listOf("thumbnail", "review_thumbnail"),
        ),
        "com.motorola.camera2" to mapOf(
            "shutter" to listOf("shutter_button", "shutter_btn", "btn_shutter"),
            "flip_camera" to listOf("switch_camera", "camera_switch"),
            "mode_switch" to listOf("mode_picker"),
            "video_mode" to listOf("video_mode"),
            "gallery" to listOf("thumbnail"),
        ),
        "com.motorola.camera3" to mapOf(
            "shutter" to listOf("shutter_button", "shutter_btn"),
            "flip_camera" to listOf("switch_camera"),
            "mode_switch" to listOf("mode_picker"),
            "video_mode" to listOf("video_mode"),
            "gallery" to listOf("thumbnail"),
        ),
        // Sony Xperia camera
        "com.sonyericsson.android.camera" to mapOf(
            "shutter" to listOf(
                "shutter_button", "camera_shutter", "shutter_btn",
                "btn_shutter", "capture_button", "shutter_key",
            ),
            "flip_camera" to listOf("switch_camera", "camera_switch"),
            "mode_switch" to listOf("mode_picker", "mode_switcher"),
            "video_mode" to listOf("video_mode", "video_button"),
            "gallery" to listOf("thumbnail", "review_thumbnail"),
        ),
        // ASUS camera (ZenUI)
        "com.asus.camera" to mapOf(
            "shutter" to listOf("shutter_button", "camera_shutter", "shutter_btn"),
            "flip_camera" to listOf("switch_camera", "camera_switch"),
            "mode_switch" to listOf("mode_picker"),
            "video_mode" to listOf("video_mode"),
            "gallery" to listOf("thumbnail"),
        ),
        // Nothing camera
        "com.nothing.camera" to mapOf(
            "shutter" to listOf("shutter_button", "shutter_btn", "btn_shutter", "capture_button"),
            "flip_camera" to listOf("switch_camera", "camera_switch"),
            "mode_switch" to listOf("mode_picker"),
            "video_mode" to listOf("video_mode"),
            "gallery" to listOf("thumbnail"),
        ),
        // LG camera
        "com.lge.camera" to mapOf(
            "shutter" to listOf("shutter_button", "camera_shutter", "shutter_btn"),
            "flip_camera" to listOf("switch_camera", "camera_switch"),
            "mode_switch" to listOf("mode_picker"),
            "video_mode" to listOf("video_mode"),
            "gallery" to listOf("thumbnail"),
        ),
        // HTC camera
        "com.htc.camera" to mapOf(
            "shutter" to listOf("shutter_button", "camera_shutter", "shutter_btn"),
            "flip_camera" to listOf("switch_camera", "camera_switch"),
            "mode_switch" to listOf("mode_picker"),
            "video_mode" to listOf("video_mode"),
            "gallery" to listOf("thumbnail"),
        ),
        // Lenovo camera
        "com.lenovo.camera" to mapOf(
            "shutter" to listOf("shutter_button", "shutter_btn"),
            "flip_camera" to listOf("switch_camera"),
            "mode_switch" to listOf("mode_picker"),
            "video_mode" to listOf("video_mode"),
            "gallery" to listOf("thumbnail"),
        ),
        // LineageOS camera
        "org.lineageos.camera" to mapOf(
            "shutter" to listOf("shutter_button", "shutter_btn"),
            "flip_camera" to listOf("camera_switch"),
            "mode_switch" to listOf("mode_picker"),
            "video_mode" to listOf("video_button"),
            "gallery" to listOf("thumbnail"),
        ),
        // Open Camera (third-party, very popular)
        "net.sourceforge.opencamera" to mapOf(
            "shutter" to listOf("take_photo", "shutter", "shutter_button"),
            "flip_camera" to listOf("switch_camera", "switch_video"),
            "mode_switch" to listOf("popup_menu"),
            "video_mode" to listOf("take_video"),
            "gallery" to listOf("gallery"),
        ),
        // Gmail
        "com.google.android.gm" to mapOf(
            "compose" to listOf("compose_button", "fab_compose", "compose"),
            "send" to listOf("send_button", "send", "action_send"),
            "to" to listOf("to", "people_to", "to_field"),
            "subject" to listOf("subject", "subject_field"),
            "body" to listOf("body", "body_field", "email_body"),
            "search" to listOf("open_search", "search_action", "search_bar"),
        ),
        // Outlook
        "com.microsoft.office.outlook" to mapOf(
            "compose" to listOf("fab_compose", "compose_button"),
            "send" to listOf("action_send", "send_button"),
            "to" to listOf("to_edit_text", "people_picker"),
            "subject" to listOf("subject_edit_text"),
            "body" to listOf("body_edit_text"),
            "search" to listOf("search_icon", "search_tab"),
        ),
        // Samsung Email
        "com.samsung.android.email" to mapOf(
            "compose" to listOf("compose_button", "btn_compose"),
            "send" to listOf("send_button", "action_send"),
            "to" to listOf("to_field"),
            "subject" to listOf("subject_field"),
            "body" to listOf("body_field"),
            "search" to listOf("search_button"),
        ),
        // Xiaomi Mail
        "com.unicom.mail" to mapOf(
            "compose" to listOf("compose", "btn_write"),
            "send" to listOf("btn_send", "action_send"),
            "to" to listOf("edit_to"),
            "subject" to listOf("edit_subject"),
            "body" to listOf("edit_body"),
            "search" to listOf("btn_search"),
        ),
        // Google Maps
        "com.google.android.apps.maps" to mapOf(
            "search" to listOf("search_omnibox_text_box", "search_box_text"),
            "directions" to listOf("directions_button", "place_directions"),
            "start_navigation" to listOf("start_button", "navigation_start"),
            "recenter" to listOf("my_location_button", "recenter_button"),
            "layer" to listOf("layers_button", "map_type_button"),
        ),
        // Files by Google
        "com.google.android.apps.nbu.files" to mapOf(
            "search" to listOf("search_bar", "search_text"),
            "share" to listOf("share_button", "action_share"),
            "clean" to listOf("clean_tab", "clean_button"),
            "browse" to listOf("browse_tab", "browse_button"),
        ),
        // Samsung My Files
        "com.sec.android.app.myfiles" to mapOf(
            "search" to listOf("search_icon", "search_button"),
            "share" to listOf("share_button", "menu_share"),
            "copy" to listOf("copy_button", "menu_copy"),
            "delete" to listOf("delete_button", "menu_delete"),
        ),
    )

    /**
     * Generic camera fallback — view IDs that are common across many camera
     * apps regardless of OEM. Used when the foreground package isn't in the
     * [profiles] map but looks like a camera (contains "camera" in the name).
     */
    private val genericCameraProfile: Map<String, List<String>> = mapOf(
        "shutter" to listOf(
            "shutter_button", "shutter", "btn_shutter", "camera_shutter",
            "shutter_btn", "capture_button", "take_photo", "shoot_button",
            "shutter_view", "camera_capture_button",
        ),
        "flip_camera" to listOf(
            "camera_flip", "flip_camera", "switch_camera", "front_back_switcher",
            "camera_switch", "camera_switcher",
        ),
        "mode_switch" to listOf("mode_switcher", "mode_picker", "mode_button", "mode_list"),
        "video_mode" to listOf("video_mode", "video_button", "mode_video", "take_video"),
        "gallery" to listOf("thumbnail", "thumbnail_button", "gallery_button", "review_thumbnail"),
    )

    /**
     * Get the view ID resource names for a logical action in a given package.
     *
     * @param packageName the foreground app's package name
     * @param action the logical action (e.g. "shutter", "flip_camera")
     * @return list of view ID resource names to try (without the package prefix),
     *         or empty list if no profile matches
     */
    fun viewIdsFor(packageName: String, action: String): List<String> {
        val profile = profiles[packageName]
        if (profile != null) {
            profile[action]?.let { return it }
        }
        // Generic fallback for camera-like packages
        if (packageName.contains("camera", ignoreCase = true)) {
            return genericCameraProfile[action] ?: emptyList()
        }
        return emptyList()
    }

    /**
     * Check if a package has a skill profile registered.
     */
    fun hasProfile(packageName: String): Boolean = profiles.containsKey(packageName) ||
        packageName.contains("camera", ignoreCase = true)

    /**
     * Get all known logical actions for a package (e.g. shutter, flip_camera).
     */
    fun actionsFor(packageName: String): Set<String> {
        val profile = profiles[packageName]
        if (profile != null) return profile.keys
        if (packageName.contains("camera", ignoreCase = true)) return genericCameraProfile.keys
        return emptySet()
    }
}
