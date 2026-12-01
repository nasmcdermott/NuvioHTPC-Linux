#pragma once

// Pure mpv option lists for the two Linux presentation boundaries. No JNI, mpv
// handle, display or GTK state, so the exact contracts are unit-testable.

#include <string>
#include <utility>
#include <vector>

using LinuxMpvOptionList = std::vector<std::pair<std::string, std::string>>;

// Windows' startup baseline for diagnostics and the compiled-shader cache, applied before shared and
// custom options, so those still win. The stats overlay renders at about 75% of its default size. The
// shader cache needs its directory too (config=no leaves mpv without one), which Kotlin supplies.
inline LinuxMpvOptionList linuxStartupDefaults() {
    return {
        {"script-opts", "stats-font_size=15,stats-border_size=1.25"},
        {"gpu-shader-cache", "yes"},
    };
}

// A resume opens with start=, and under Nuvio's own hr-seek=no mpv snaps that to the keyframe before
// the target, seconds early on sparse-keyframe encodes. As on Windows (upstream 0b388a8e), the
// opening seek is exact and hr-seek goes back to "no" at the first playback restart. Not when Nuvio
// does not own hr-seek: Full mode sets none of Nuvio's defaults, and any hr-seek line wins as written.
inline bool linuxExactInitialStart(const std::vector<std::string> &extraOptions) {
    const std::string modePrefix = "@nuvio-config-mode=";
    const std::string userPrefix = "@nuvio-user:";
    for (std::string entry : extraOptions) {
        if (entry.rfind(modePrefix, 0) == 0 && entry.substr(modePrefix.size()) == "full") return false;
        if (entry.rfind(userPrefix, 0) == 0) entry.erase(0, userPrefix.size());
        if (entry.rfind("hr-seek=", 0) == 0) return false;
    }
    return true;
}

// The accepted embedded X11/AWT Canvas player. These boundaries are applied after
// shared/custom options so saved desktop options cannot replace them. Order and
// values are the existing SDR contract; the HDR session must never change them.
inline LinuxMpvOptionList linuxX11EmbeddingOptions(long long canvasXid) {
    return {
        {"config", "no"},
        {"terminal", "no"},
        {"osc", "no"},
        {"input-default-bindings", "no"},
        {"input-vo-keyboard", "no"},
        {"input-cursor", "no"},
        {"window-dragging", "no"},
        {"stop-screensaver", "no"},
        {"keep-open", "yes"},
        {"idle", "yes"},
        {"vo", "gpu-next"},
        {"gpu-api", "vulkan"},
        {"gpu-context", "x11vk"},
        {"wid", std::to_string(canvasXid)},
    };
}

// Windows' HDR baseline (startMpv), applied before shared and custom options, so those still win.
// HDR reaches the embedded player's SDR surface through these. Windows also sets
// tone-mapping-mode=hybrid, which mpv 0.41 no longer has: that option is rejected on both platforms.
inline LinuxMpvOptionList linuxToneMappingDefaults() {
    return {
        {"target-colorspace-hint", "auto"},
        {"target-colorspace-hint-mode", "target"},
        {"target-contrast", "auto"},
        {"tone-mapping", "bt.2446a"},
        {"tone-mapping-param", "0.5"},
        {"gamut-mapping-mode", "perceptual"},
        {"hdr-compute-peak", "yes"},
        {"hdr-peak-percentile", "99.8"},
        {"hdr-peak-decay-rate", "20"},
        {"hdr-contrast-recovery", "0.3"},
    };
}

struct LinuxHdrSessionConfig {
    // Exact Vulkan device name selected by the capability policy; empty keeps mpv's choice.
    std::string vulkanDevice;
    // Wayland xdg-toplevel application id, so the compositor attributes the window to Nuvio.
    std::string appId;
};

// Experimental native-Wayland HDR session: mpv owns its own fullscreen xdg_toplevel
// (no wid, no X11, no WebKit HUD). Keys/mouse reach mpv only to be forwarded to the
// application through explicit keybind/script-message bindings; default bindings
// stay disabled. Target colour-space options are supplied by the application (the
// shared desktop HDR-mode mapping), never forced here.
inline LinuxMpvOptionList linuxHdrSessionOptions(const LinuxHdrSessionConfig &config) {
    LinuxMpvOptionList options{
        {"config", "no"},
        {"terminal", "no"},
        {"osc", "no"},
        {"input-default-bindings", "no"},
        {"input-vo-keyboard", "yes"},
        {"input-cursor", "yes"},
        {"window-dragging", "no"},
        {"stop-screensaver", "no"},
        {"keep-open", "yes"},
        {"idle", "yes"},
        {"vo", "gpu-next"},
        {"gpu-api", "vulkan"},
        {"gpu-context", "waylandvk"},
        {"fullscreen", "yes"},
        {"title", "${?media-title:${media-title}}${!media-title:Nuvio} - Nuvio HDR (experimental)"},
    };
    if (!config.appId.empty()) options.emplace_back("wayland-app-id", config.appId);
    if (!config.vulkanDevice.empty()) options.emplace_back("vulkan-device", config.vulkanDevice);
    return options;
}
