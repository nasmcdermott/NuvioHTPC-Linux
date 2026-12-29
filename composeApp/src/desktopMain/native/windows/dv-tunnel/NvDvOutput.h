/*
 *  NVAPI TV-led Dolby Vision display output controller for Nuvio HTPC.
 *  Adapted from dane-9/xbmc-windows-dv (DolbyVisionOutput.h).
 *
 *  SPDX-License-Identifier: GPL-2.0-or-later
 */
#pragma once

#include <functional>
#include <memory>
#include <optional>
#include <string>

#include <windows.h>

namespace NUVIODV
{

using LogCallback = std::function<void(int level, const std::string& message)>;

struct OutputMode
{
  unsigned width{0};
  unsigned height{0};
  double refresh{0.0};
};

enum class PreEnterFixedRefreshStatus
{
  READY,
  PROFILE_CREATED_NEEDS_VO_REINIT,
};

class CNvDvOutput
{
public:
  struct Impl;

  CNvDvOutput();
  ~CNvDvOutput();

  CNvDvOutput(const CNvDvOutput&) = delete;
  CNvDvOutput& operator=(const CNvDvOutput&) = delete;

  static void SetLogCallback(LogCallback cb);
  static void Log(int level, const std::string& message);

  static void SetFixedRefreshProfile(bool enable);
  static bool PrepareBeforeVo(HWND hwnd);
  static void SetHandoffPending(bool pending);
  static bool IsHandoffPending();
  static bool HasPendingPreEnterState();
  static void RestorePendingPreEnterHdr();
  static void RemoveLeftoverOutput(HWND hwnd);
  static bool IsSupportedDisplay(HWND hwnd);
  static std::string LastRefusal();

  void SetWindow(HWND window);
  std::wstring DisplayName() const;

  bool IsActive() const;
  bool IsSuspended() const;
  bool UsesCarrierSwapChain() const;
  bool LastEnterFailedDueToVrrAfterProfileCreate() const;
  std::string ActiveMode() const;
  double ActiveFps() const;
  std::optional<unsigned> DisplayPeakPq() const;

  /*
   * Selects the best HDMI_VIC-compatible output mode (3840x2160 or 1920x1080)
   * for the current display resolution and stream fps.
   */
  OutputMode SelectOutputMode(double fps) const;

  /*
   * Checks whether the window is fullscreen on its monitor and not covered by
   * another window on the same screen. Optionally fills whyBlocked when false.
   * When requireForeground is true (used while suspended), also requires this
   * window to be the active foreground window before re-entering DV.
   */
  bool IsFullscreenUncovered(std::string* whyBlocked = nullptr,
                             bool requireForeground = false) const;

  /*
   * Ensures the per-app Fixed Refresh DRS profile exists before upgrading WebView2/WGC or
   * touching display modes. Returns PROFILE_CREATED_NEEDS_VO_REINIT when the profile was
   * newly created so mpv can recreate its VO once immediately with zero mode switches.
   */
  PreEnterFixedRefreshStatus EnsureFixedRefreshBeforeEnter();

  /*
   * Enters TV-led Dolby Vision output (disabling Windows HDR if needed,
   * switching to 8 bpc RGB, applying the HDMI_VIC 0 trial timing, preparing
   * the BGRA8 swapchain, exiting VRR, and setting NV_HDR_MODE_DOLBY_VISION).
   */
  bool Enter(unsigned targetWidth,
             unsigned targetHeight,
             double fps,
             const std::function<bool(unsigned, unsigned)>& prepareCarrierSwapChain,
             const std::function<void()>& presentBlack,
             const std::function<void()>& restoreSwapChain = {});

  /*
   * Leaves DV mode (HDMI_VIC timing + NVAPI mode 7 + carrier swapchain),
   * optionally restoring Windows HDR and 8 bpc output colour.
   * Keep restoreDisplayExtras=false when suspending briefly (e.g. HUD shown)
   * to avoid double HDR/colour mode flashes on quick re-entry.
   */
  void Leave(bool restoreDisplayExtras,
             const std::function<void()>& presentBlack,
             const std::function<void()>& restoreSwapChain);

  void SetSuspended(bool suspended);

  /*
   * Returns true if stream fps changed significantly enough from active mode
   * to require re-entering DV at a new HDMI_VIC timing.
   */
  bool NeedsRateChange(double fps) const;

private:
  std::unique_ptr<Impl> m_impl;
};

} // namespace NUVIODV
