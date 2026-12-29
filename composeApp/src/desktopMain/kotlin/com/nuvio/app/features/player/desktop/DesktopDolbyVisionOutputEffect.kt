package com.nuvio.app.features.player.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import co.touchlab.kermit.Logger
import com.nuvio.app.features.player.DesktopHdrMode
import com.nuvio.app.features.player.PlayerSettingsRepository
import java.awt.Window
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val dvEffectLog = Logger.withTag("DolbyVisionOutput")

private fun hasLeftoverDvStateFiles(): Boolean {
    val localAppData = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() } ?: return false
    val dir = File(localAppData, "NuvioHTPC")
    return File(dir, "dv-saved-colour.bin").isFile || File(dir, "dv-saved-hdr.bin").isFile
}

/**
 * Keeps NVIDIA's TV-led Dolby Vision runtime state in sync with Settings:
 * - On launch, recovers any leftover DV state/HDR left behind by a previous crash (without
 *   loading the DV DLL at startup for users who have never turned the feature on).
 * - When the user turns TV-led Dolby Vision off, removes the NVIDIA Fixed-Refresh DRS profile
 *   so G-SYNC/VRR is no longer locked off for Nuvio.exe.
 * - Propagates live changes to Prefer 60 Hz DV and HDR Mode (Always Tone Map to SDR).
 */
@Composable
internal fun DesktopDolbyVisionOutputEffect(window: Window) {
    if (DesktopHostOs.current != DesktopHostOs.WINDOWS) return
    val settings by PlayerSettingsRepository.uiState.collectAsStateWithLifecycle()
    val enabled = settings.desktopDolbyVisionOutputEnabled
    val prefer60Hz = settings.desktopDolbyVisionPrefer60Hz
    val tonemapBypass = settings.desktopHdrMode == DesktopHdrMode.AlwaysTonemap

    var lastConfiguredEnabled by remember { mutableStateOf<Boolean?>(null) }

    LaunchedEffect(window, enabled) {
        val prev = lastConfiguredEnabled
        val needsConfigure = when {
            prev != null -> prev != enabled
            enabled -> true
            else -> withContext(Dispatchers.IO) { hasLeftoverDvStateFiles() }
        }
        lastConfiguredEnabled = enabled
        if (!needsConfigure) return@LaunchedEffect

        withContext(Dispatchers.IO) {
            val hwnd = if (window.isDisplayable) {
                runCatching { AwtNativeViewResolver.resolveNativeViewPointer(window) }.getOrDefault(0L)
            } else {
                0L
            }
            runCatching {
                NativePlayerBridge.configureDolbyVisionOutput(hwnd, enabled)
                if (enabled) {
                    NativePlayerBridge.setDolbyVisionPrefer60Hz(prefer60Hz)
                    if (tonemapBypass) {
                        NativePlayerBridge.setDolbyVisionRuntimeEnabled(false)
                    }
                }
            }.onFailure { err ->
                dvEffectLog.w { "Failed to configure TV-led Dolby Vision output (enabled=$enabled): ${err.message}" }
            }
        }
    }

    LaunchedEffect(enabled, prefer60Hz) {
        if (!enabled) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            runCatching { NativePlayerBridge.setDolbyVisionPrefer60Hz(prefer60Hz) }
        }
    }

    LaunchedEffect(enabled, tonemapBypass) {
        if (!enabled) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            runCatching { NativePlayerBridge.setDolbyVisionRuntimeEnabled(!tonemapBypass) }
        }
    }
}
