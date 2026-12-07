package com.nuvio.app.features.settings

/*
 * Desktop settings rows that nothing reads on Linux, so Linux hides them (and their search entries)
 * instead of showing a control that does nothing. Each flag is false only on Linux: Windows and macOS
 * keep every row they had.
 */

/** "Interface Renderer": Linux always starts the interface on OpenGL, whatever was saved. */
internal expect val platformOffersInterfaceRenderer: Boolean

/** "HDR display correction": the correction only ever runs on Windows (DWM's HDR composition). */
internal expect val platformOffersHdrUiCompensation: Boolean

/** "Close to notification area": on Linux, only where the desktop has a tray to close to. */
/** fork:linux - the Voice control microphone row's "the system's default device" choice. */
internal expect val platformDefaultMicrophoneLabel: String

/** fork:linux - which controller button is push to talk, in the Voice control page's sentence. */
internal expect val platformVoiceControllerHint: String

internal expect val platformOffersCloseToTray: Boolean

/** "Low VRAM Mode": only the Windows player bridge reads it. */
internal expect val platformOffersLowVramMode: Boolean

/** The screensaver's "Shut down the PC" section: on Linux, only where logind will do it unasked. */
internal expect val platformOffersScreensaverShutdown: Boolean

/** SVP's shortcut and HUD button: Linux has no SVP (LinuxPlayerMenu.kt), so they would do nothing. */
internal expect val platformOffersSvp: Boolean

/**
 * Whether settings search lists the Windows-only Playback rows (NVIDIA RTX Video, SVP). The Playback
 * page shows those rows only on Windows while search lists them on every desktop; Linux drops the
 * entries that lead nowhere.
 */
internal expect val platformListsWindowsOnlyPlaybackRowsInSearch: Boolean

/**
 * "Play trailer in hover preview": the card's software-rendered trailer (SoftwareTrailerPlayer) is in the Windows
 * and Linux player bridges (fork:linux), and HomePosterHoverTrailerSurface.desktop.kt plays it on those two.
 */
internal expect val platformOffersHoverPreviewTrailer: Boolean

/** "Keep audio output awake": on Linux the sound server decides (see PreshowAudioKeepAlive.desktop.kt). */
internal expect val platformOffersAudioKeepAlive: Boolean

/** The phone remote's "Waiting for a phone" line: which firewall may need to let it in. */
internal expect val platformPhoneRemoteFirewallNote: String

/** The phone remote's wake-from-sleep instructions for this system's network settings. */
internal expect val platformPhoneRemoteWakeNote: String
