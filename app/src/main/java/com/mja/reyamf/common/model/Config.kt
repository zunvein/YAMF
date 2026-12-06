package com.mja.reyamf.common.model

data class Config(
    var reduceDPI: Int = 50,
    /*
     * VIRTUAL_DISPLAY_FLAG_SECURE                          1 << 2
     * VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY                1 << 3
     * VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT            1 << 7
     * VIRTUAL_DISPLAY_FLAG_TRUSTED                         1 << 10
     */
    var flags: Int = 1164,
    var coloredController: Boolean = false,
    /*
     * 0: move task only
     * 1: start activity only
     * 2: move task, failback to start activity
    */
    var windowfy: Int = 0,
    /*
     * 0: TextureView
     * 1: SurfaceView
    */
    var surfaceView: Int = 1,
    var recentBackHome: Boolean = false,
    var showImeInWindow: Boolean = false,
    var defaultWindowWidth: Int = 280,
    var defaultWindowHeight: Int = 380,
    /** Default window size while the device is in landscape. */
    var defaultWindowWidthLandscape: Int = 380,
    var defaultWindowHeightLandscape: Int = 280,
    /** DPI reduction applied to landscape windows. */
    var reduceDpiLandscape: Int = 50,
    /** Small toggle: legacy single scale, used when the per-axis scales below are unset. */
    var smallWindowScale: Float = 0.65f,
    /** Small toggle: width factor, 0 when unset (falls back to [smallWindowScale]). */
    var smallWindowWidthScale: Float = 0f,
    /** Small toggle: height factor, 0 when unset (falls back to [smallWindowScale]). */
    var smallWindowHeightScale: Float = 0f,
    /** Hide the app label in the title bar; only the icon shows, centred. */
    var hideTitleLabel: Boolean = false,
    /**
     * Inverted on purpose: Gson leaves an absent Boolean at false, and a config written before this
     * field existed must mean "raise on tap", which is the shipped default.
     */
    var disableRaiseOnTap: Boolean = false,
    /**
     * Inverted for the same reason as [disableRaiseOnTap]: absent must mean "a tap opens the dock".
     * When true the pill is a drag handle only, which is what games need.
     */
    var disablePillTap: Boolean = false,
    /** Landscape window placement: 0=center, 1=left, 2=right, 3=follow sidebar. */
    var landscapeWindowPlacement: Int = 3,
    /** Minimum distance from the landscape screen edge, in dp. */
    var landscapeEdgeMargin: Int = 8,
    /**
     * Corner drop actions, one per corner; 0 = default (top corners Small, bottom corners
     * Fullscreen). Values match WindowGeometry.ACTION_*.
     */
    var cornerTopLeftAction: Int = 0,
    var cornerTopRightAction: Int = 0,
    var cornerBottomLeftAction: Int = 0,
    var cornerBottomRightAction: Int = 0,
    var hookLauncher: HookLauncher = HookLauncher(),
    var showForceShowIME: Boolean = false,
    var portraitY: Int = 0,
    var landscapeY: Int = 0,
    var favApps: MutableList<FavApps> = mutableListOf(),
    var launchSideBarAtBoot: Boolean = false,
    var enableSidebar: Boolean = true,
    var sidebarTransparency: Int = 80,
    /** Sidebar panel width in dp. */
    var sidebarWidth: Int = 70,
    /** Sidebar panel height in dp. */
    var sidebarHeight: Int = 350,
    /** Width of the edge pill that opens the sidebar, in dp. */
    var sidebarPillWidth: Int = 25,
    /** Height of the edge pill that opens the sidebar, in dp. */
    var sidebarPillHeight: Int = 75,
    /** Edge pill bar thickness in dp; 0 when unset (falls back to 3.5). */
    var sidebarPillThickness: Float = 0f,
    /** Gap between the edge pill bar and the screen edge in dp; -1 when unset (falls back to 5). */
    var sidebarPillMargin: Int = -1,
    /** How far the pill bar is pushed past the screen edge in dp (slider values below 0). */
    var sidebarPillOverhang: Int = 0,
    /** Vertical shift of the dock panel from its default anchor, in dp. */
    var sidebarDockOffset: Int = 0,
    var windowRoundedCorner: Int = 20,
    var sidebarPosition: Boolean = false,
    /*
     * animationSpeed: duration in milliseconds for window animations.
     * 0   = disabled (instant, no animation)
     * 1–2000 = animation duration in ms (default: 300ms)
     */
    var animationSpeed: Float = 300f,
    /**
     * When true, intents targeting an app that is already open in a reYAMF freeform window
     * will be redirected to that window instead of launching on the main display.
     */
    var redirectIntentToFreeform: Boolean = true
) {
    data class HookLauncher(
        var hookRecents: Boolean = true,
        var hookTaskbar: Boolean = true,
        var hookPopup: Boolean = true,
        var hookTransientTaskbar: Boolean = false,
    )
}