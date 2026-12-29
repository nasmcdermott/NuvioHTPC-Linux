/*
 *  NVAPI TV-led Dolby Vision display output controller for Nuvio HTPC.
 *  Adapted from dane-9/xbmc-windows-dv (DolbyVisionOutput.cpp & DisplayUtilsWin32.cpp).
 *
 *  SPDX-License-Identifier: GPL-2.0-or-later
 */
#include "NvDvOutput.h"
#include "NuvioDvTunnelApi.h"
#include "DvRpuTransport.h"

#include <dwmapi.h>
#include <shlobj.h>
#include <shellapi.h>

#include <nvapi.h>
#include <NvApiDriverSettings.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <cwchar>
#include <fstream>
#include <memory>
#include <mutex>
#include <optional>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

namespace NUVIODV
{
namespace
{

// Windows 11 24H2 DisplayConfig HDR API definitions (safe on older SDKs).
// Matches wingdi.h: SDR=0, WCG=1, HDR=2.
constexpr UINT32 kDisplayConfigGetAdvancedColorInfo2 = 15;
constexpr UINT32 kDisplayConfigSetHdrState = 16;
constexpr UINT32 kAdvancedColorModeHdr = 2;

struct NuvioDisplayConfigGetAdvancedColorInfo2
{
  DISPLAYCONFIG_DEVICE_INFO_HEADER header;
  union
  {
    struct
    {
      UINT32 advancedColorSupported : 1;
      UINT32 advancedColorActive : 1;
      UINT32 reserved1 : 1;
      UINT32 advancedColorLimitedByPolicy : 1;
      UINT32 highDynamicRangeSupported : 1;
      UINT32 highDynamicRangeUserEnabled : 1;
      UINT32 wideColorSupported : 1;
      UINT32 wideColorUserEnabled : 1;
      UINT32 reserved : 24;
    };
    UINT32 value;
  };
  UINT32 colorEncoding;
  UINT32 bitsPerColorChannel;
  UINT32 activeColorMode;
};

struct NuvioDisplayConfigSetHdrState
{
  DISPLAYCONFIG_DEVICE_INFO_HEADER header;
  union
  {
    struct
    {
      UINT32 enableHdr : 1;
      UINT32 reserved : 31;
    };
    UINT32 value;
  };
};

// The driver's timings for the Dolby Vision output modes. It reports 24 Hz
// with the nominal 23.976 Hz rrx1k and 59.94 Hz with 60 Hz.
struct HdmiVicFormat
{
  NvU16 width;
  NvU16 height;
  NvU16 hFrontPorch;
  NvU16 hSyncWidth;
  NvU16 hTotal;
  NvU16 vFrontPorch;
  NvU16 vSyncWidth;
  NvU16 vTotal;
  NvU32 pclk;
  NvU32 rrx1k;
  unsigned numerator;
  unsigned denominator;
};

constexpr HdmiVicFormat HDMI_VIC_FORMATS[] = {
    {3840, 2160, 1276, 88, 5500, 8, 10, 2250, 29670, 23976, 24000, 1001},
    {3840, 2160, 1276, 88, 5500, 8, 10, 2250, 29700, 23976, 24, 1},
    {3840, 2160, 1056, 88, 5280, 8, 10, 2250, 29700, 25000, 25, 1},
    {3840, 2160, 176, 88, 4400, 8, 10, 2250, 29670, 29970, 30000, 1001},
    {3840, 2160, 1056, 88, 5280, 8, 10, 2250, 59400, 50000, 50, 1},
    {3840, 2160, 176, 88, 4400, 8, 10, 2250, 59341, 60000, 60000, 1001},
    {3840, 2160, 176, 88, 4400, 8, 10, 2250, 59400, 60000, 60, 1},
    {1920, 1080, 638, 44, 2750, 4, 5, 1125, 7418, 23976, 24000, 1001},
    {1920, 1080, 638, 44, 2750, 4, 5, 1125, 7425, 23976, 24, 1},
    {1920, 1080, 528, 44, 2640, 4, 5, 1125, 7425, 25000, 25, 1},
    {1920, 1080, 88, 44, 2200, 4, 5, 1125, 7418, 29970, 30000, 1001},
    {1920, 1080, 528, 44, 2640, 4, 5, 1125, 14850, 50000, 50, 1},
    {1920, 1080, 88, 44, 2200, 4, 5, 1125, 14835, 60000, 60000, 1001},
    {1920, 1080, 88, 44, 2200, 4, 5, 1125, 14850, 60000, 60, 1},
};

// Low 16 bits of timing status: subtype 0x1b with HDMI_VIC 0.
constexpr NvU32 DOLBY_VISION_TIMING_STATUS = 0x1b00;
constexpr wchar_t FIXED_REFRESH_PROFILE[] = L"Nuvio Dolby Vision output";

std::mutex gLogLock;
LogCallback gLogCb;

std::mutex gRefusalLock;
std::string gLastRefusal;

struct PreColourWorkerState
{
  std::mutex mutex;
  std::condition_variable cv;
  bool cancel{false};
  bool done{false};
};

std::mutex gPreEnterHdrLock;
std::shared_ptr<PreColourWorkerState> gPreColourWorker;
bool gHasPreTurnedOffHdr = false;
LUID gPreTurnedOffHdrAdapter{};
UINT32 gPreTurnedOffHdrId = 0;
bool gPreSetFixedRefresh = false;
bool gHasPreSwitchedColour = false;
NV_COLOR_DATA gPreSwitchedOriginalColour{};
NvU32 gPreSwitchedColourDisplayId = 0;
bool gPreColourCommittedAfterHdrOff = false;
bool gPreSwitchedColourWasNon8Bpc = false;
std::chrono::steady_clock::time_point gPreSwitchedColourCommittedAt{};
std::atomic<bool> gHandoffPending{false};

void WaitForPreEnterColourWorker(bool cancelPending)
{
  std::shared_ptr<PreColourWorkerState> worker;
  {
    std::lock_guard<std::mutex> lock(gPreEnterHdrLock);
    worker = gPreColourWorker;
  }
  if (!worker)
    return;
  {
    std::unique_lock<std::mutex> lk(worker->mutex);
    if (cancelPending)
    {
      worker->cancel = true;
      worker->cv.notify_all();
    }
    worker->cv.wait(lk, [&] { return worker->done; });
  }
  std::lock_guard<std::mutex> lock(gPreEnterHdrLock);
  if (gPreColourWorker == worker)
    gPreColourWorker.reset();
}

void LogMsg(int level, const std::string& msg)
{
  std::lock_guard<std::mutex> lock(gLogLock);
  if (gLogCb)
    gLogCb(level, msg);
}

void LogRefusal(int level, const std::string& reason)
{
  {
    std::lock_guard<std::mutex> lock(gRefusalLock);
    if (reason == gLastRefusal)
      return;
    gLastRefusal = reason;
  }
  LogMsg(level, "Dolby Vision output: " + reason);
}

void ClearRefusal()
{
  std::lock_guard<std::mutex> lock(gRefusalLock);
  gLastRefusal.clear();
}

std::string NarrowAscii(const std::wstring& w)
{
  std::string s;
  s.reserve(w.size());
  for (wchar_t c : w)
    s.push_back(static_cast<char>(c));
  return s;
}

std::wstring StateFilePath(const wchar_t* fileName)
{
  wchar_t localAppData[MAX_PATH]{};
  if (SUCCEEDED(SHGetFolderPathW(nullptr, CSIDL_LOCAL_APPDATA, nullptr, SHGFP_TYPE_CURRENT,
                                 localAppData)) &&
      localAppData[0] != L'\0')
  {
    std::wstring dir = std::wstring(localAppData) + L"\\NuvioHTPC";
    CreateDirectoryW(dir.c_str(), nullptr);
    return dir + L"\\" + fileName;
  }
  wchar_t tempDir[MAX_PATH]{};
  if (GetTempPathW(MAX_PATH, tempDir) > 0)
    return std::wstring(tempDir) + fileName;
  return fileName;
}

std::wstring SavedColourFile() { return StateFilePath(L"dv-saved-colour.bin"); }
std::wstring SavedHdrFile() { return StateFilePath(L"dv-saved-hdr.bin"); }

std::wstring ExitHelperExePath()
{
  HMODULE selfMod = nullptr;
  if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS |
                              GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                          reinterpret_cast<LPCWSTR>(&ExitHelperExePath), &selfMod) ||
      !selfMod)
    return {};
  wchar_t dllPath[MAX_PATH]{};
  if (GetModuleFileNameW(selfMod, dllPath, MAX_PATH) == 0)
    return {};
  std::wstring dir(dllPath);
  const auto slash = dir.find_last_of(L"\\/");
  if (slash == std::wstring::npos)
    return {};
  return dir.substr(0, slash + 1) + L"nuvio-dv-exit-helper.exe";
}

std::wstring DisplayNameForWindow(HWND hwnd)
{
  if (!hwnd || !IsWindow(hwnd))
    return {};
  MONITORINFOEXW monitor{};
  monitor.cbSize = sizeof(monitor);
  if (!GetMonitorInfoW(MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST), &monitor))
    return {};
  return monitor.szDevice;
}

struct DisplayTarget
{
  LUID adapterId{};
  UINT32 id{};
};

struct ActiveDisplay
{
  const HdmiVicFormat* format{nullptr};
  unsigned width{0};
  unsigned height{0};
  double refresh{0.0};
  bool hdmi{false};
};

const HdmiVicFormat* FormatFor(long width, long height, double refresh)
{
  for (const HdmiVicFormat& format : HDMI_VIC_FORMATS)
  {
    if (format.width == width && format.height == height &&
        std::abs(refresh - static_cast<double>(format.numerator) / format.denominator) < 0.01)
      return &format;
  }
  return nullptr;
}

const HdmiVicFormat* BestFormatForStream(unsigned displayW, unsigned displayH, double fps)
{
  if (fps <= 0.0)
    return nullptr;
  // Match display resolution; only 3840x2160 and 1920x1080 have HDMI_VIC DV timings.
  const HdmiVicFormat* best = nullptr;
  double bestErr = 1e9;
  // Pass 1: direct 1x match (23.976->23.976, 24->24, 25->25, 29.97->29.97, 50->50, 59.94->59.94, 60->60)
  for (const HdmiVicFormat& f : HDMI_VIC_FORMATS)
  {
    if (f.width != displayW || f.height != displayH)
      continue;
    const double rate = static_cast<double>(f.numerator) / f.denominator;
    const double relErr = std::abs(rate - fps) / fps;
    if (relErr < 0.002 && relErr < bestErr)
    {
      bestErr = relErr;
      best = &f;
    }
  }
  if (best)
    return best;
  // Pass 2: integer multiple (e.g. 25->50, 29.97->59.94, 30->60)
  for (const HdmiVicFormat& f : HDMI_VIC_FORMATS)
  {
    if (f.width != displayW || f.height != displayH)
      continue;
    const double rate = static_cast<double>(f.numerator) / f.denominator;
    const int mult = static_cast<int>(std::lround(rate / fps));
    if (mult < 1)
      continue;
    const double relErr = std::abs(rate - mult * fps) / (mult * fps);
    if (relErr < 0.002 && relErr < bestErr)
    {
      bestErr = relErr;
      best = &f;
    }
  }
  if (best)
    return best;
  // Pass 3: sped-up or non-standard cadence (e.g. 23.976 fps at 1.1x-4.0x).
  // Pick the highest HDMI_VIC rate <= 60 Hz (prefer 59.94 Hz for NTSC fractional rates
  // and 60 Hz for integer rates) so VSync has full 60 Hz headroom without dropping frames.
  if (fps > 24.1)
  {
    const bool preferFractional = std::abs(fps - std::round(fps)) > 0.01;
    const unsigned wantDen = preferFractional ? 1001u : 1u;
    for (const HdmiVicFormat& f : HDMI_VIC_FORMATS)
    {
      if (f.width != displayW || f.height != displayH)
        continue;
      if (f.numerator >= 59000 || f.numerator == 60)
      {
        if (f.denominator == wantDen)
          return &f;
        best = &f;
      }
    }
  }
  return best;
}

bool QueryActivePaths(std::vector<DISPLAYCONFIG_PATH_INFO>& paths,
                      std::vector<DISPLAYCONFIG_MODE_INFO>& modes)
{
  UINT32 pathCount = 0;
  UINT32 modeCount = 0;
  if (GetDisplayConfigBufferSizes(QDC_ONLY_ACTIVE_PATHS, &pathCount, &modeCount) != ERROR_SUCCESS ||
      pathCount == 0)
    return false;
  paths.resize(pathCount);
  modes.resize(modeCount);
  if (QueryDisplayConfig(QDC_ONLY_ACTIVE_PATHS, &pathCount, paths.data(), &modeCount, modes.data(),
                         nullptr) != ERROR_SUCCESS)
    return false;
  paths.resize(pathCount);
  modes.resize(modeCount);
  return true;
}

std::optional<DisplayTarget> FindTarget(const std::wstring& gdiName)
{
  std::vector<DISPLAYCONFIG_PATH_INFO> paths;
  std::vector<DISPLAYCONFIG_MODE_INFO> modes;
  if (!QueryActivePaths(paths, modes))
    return {};
  for (const DISPLAYCONFIG_PATH_INFO& path : paths)
  {
    DISPLAYCONFIG_SOURCE_DEVICE_NAME source{};
    source.header = {DISPLAYCONFIG_DEVICE_INFO_GET_SOURCE_NAME, sizeof(source),
                     path.sourceInfo.adapterId, path.sourceInfo.id};
    if (DisplayConfigGetDeviceInfo(&source.header) == ERROR_SUCCESS &&
        _wcsicmp(source.viewGdiDeviceName, gdiName.c_str()) == 0)
      return DisplayTarget{path.targetInfo.adapterId, path.targetInfo.id};
  }
  return {};
}

ActiveDisplay GetActiveDisplay(const DisplayTarget& target)
{
  ActiveDisplay display;
  std::vector<DISPLAYCONFIG_PATH_INFO> paths;
  std::vector<DISPLAYCONFIG_MODE_INFO> modes;
  if (!QueryActivePaths(paths, modes))
    return display;
  for (const DISPLAYCONFIG_PATH_INFO& path : paths)
  {
    if (path.targetInfo.id != target.id ||
        path.targetInfo.adapterId.LowPart != target.adapterId.LowPart ||
        path.targetInfo.adapterId.HighPart != target.adapterId.HighPart)
      continue;

    display.hdmi = path.targetInfo.outputTechnology == DISPLAYCONFIG_OUTPUT_TECHNOLOGY_HDMI;
    if (path.targetInfo.modeInfoIdx >= modes.size() ||
        modes[path.targetInfo.modeInfoIdx].infoType != DISPLAYCONFIG_MODE_INFO_TYPE_TARGET)
      return display;

    const DISPLAYCONFIG_VIDEO_SIGNAL_INFO& signal =
        modes[path.targetInfo.modeInfoIdx].targetMode.targetVideoSignalInfo;
    display.width = signal.activeSize.cx;
    display.height = signal.activeSize.cy;
    display.refresh = path.targetInfo.refreshRate.Denominator == 0
                          ? 0.0
                          : static_cast<double>(path.targetInfo.refreshRate.Numerator) /
                                path.targetInfo.refreshRate.Denominator;
    display.format = FormatFor(signal.activeSize.cx, signal.activeSize.cy, display.refresh);
    return display;
  }
  return display;
}

ActiveDisplay GetActiveDisplay(const std::wstring& gdiName)
{
  const auto target = FindTarget(gdiName);
  return target ? GetActiveDisplay(*target) : ActiveDisplay{};
}

// Returns true if Windows HDR is currently ON for this target.
bool IsWindowsHdrOn(const DisplayTarget& target)
{
  NuvioDisplayConfigGetAdvancedColorInfo2 info2{};
  info2.header.type = static_cast<DISPLAYCONFIG_DEVICE_INFO_TYPE>(kDisplayConfigGetAdvancedColorInfo2);
  info2.header.size = sizeof(info2);
  info2.header.adapterId = target.adapterId;
  info2.header.id = target.id;
  if (DisplayConfigGetDeviceInfo(&info2.header) == ERROR_SUCCESS)
    return info2.activeColorMode == kAdvancedColorModeHdr ||
           (info2.advancedColorActive != 0 && info2.highDynamicRangeUserEnabled != 0);

  DISPLAYCONFIG_GET_ADVANCED_COLOR_INFO info{};
  info.header.type = DISPLAYCONFIG_DEVICE_INFO_GET_ADVANCED_COLOR_INFO;
  info.header.size = sizeof(info);
  info.header.adapterId = target.adapterId;
  info.header.id = target.id;
  if (DisplayConfigGetDeviceInfo(&info.header) == ERROR_SUCCESS)
    return info.advancedColorSupported && !info.wideColorEnforced && info.advancedColorEnabled;
  return false;
}

bool SetWindowsHdrState(const DisplayTarget& target, bool enable)
{
  NuvioDisplayConfigSetHdrState set2{};
  set2.header.type = static_cast<DISPLAYCONFIG_DEVICE_INFO_TYPE>(kDisplayConfigSetHdrState);
  set2.header.size = sizeof(set2);
  set2.header.adapterId = target.adapterId;
  set2.header.id = target.id;
  set2.enableHdr = enable ? 1u : 0u;
  const LONG r2 = DisplayConfigSetDeviceInfo(&set2.header);
  if (r2 == ERROR_SUCCESS)
    return true;

  DISPLAYCONFIG_SET_ADVANCED_COLOR_STATE set1{};
  set1.header.type = DISPLAYCONFIG_DEVICE_INFO_SET_ADVANCED_COLOR_STATE;
  set1.header.size = sizeof(set1);
  set1.header.adapterId = target.adapterId;
  set1.header.id = target.id;
  set1.enableAdvancedColor = enable ? TRUE : FALSE;
  const LONG r1 = DisplayConfigSetDeviceInfo(&set1.header);
  if (r1 == ERROR_SUCCESS)
    return true;

  LogMsg(NUVIO_DV_LOG_WARNING,
         "Dolby Vision output: DisplayConfig HDR toggle (" + std::string(enable ? "on" : "off") +
             ") failed (SET_HDR_STATE=" + std::to_string(r2) +
             ", SET_ADVANCED_COLOR_STATE=" + std::to_string(r1) + ").");
  return false;
}

bool TargetExistsInActivePaths(const DisplayTarget& target)
{
  std::vector<DISPLAYCONFIG_PATH_INFO> paths;
  std::vector<DISPLAYCONFIG_MODE_INFO> modes;
  if (!QueryActivePaths(paths, modes))
    return false;
  for (const DISPLAYCONFIG_PATH_INFO& path : paths)
  {
    if (path.targetInfo.id == target.id &&
        path.targetInfo.adapterId.LowPart == target.adapterId.LowPart &&
        path.targetInfo.adapterId.HighPart == target.adapterId.HighPart)
      return true;
  }
  return false;
}

bool RestoreWindowsHdrReliably(const DisplayTarget& target)
{
  if (IsWindowsHdrOn(target))
    return true;
  // Give RevertHdmiVicTiming a moment to settle the desktop modeset before re-enabling HDR;
  // DisplayConfigSetDeviceInfo can silently drop or fail while a modeset is still in flight.
  Sleep(400);
  for (unsigned attempt = 0; attempt < 12; ++attempt)
  {
    if (IsWindowsHdrOn(target))
      return true;
    SetWindowsHdrState(target, true);
    for (unsigned poll = 0; poll < 5; ++poll)
    {
      Sleep(50);
      if (IsWindowsHdrOn(target))
        return true;
    }
  }
  return IsWindowsHdrOn(target);
}

void SaveHdrState(const DisplayTarget& target)
{
  std::ofstream f(SavedHdrFile(), std::ios::binary | std::ios::trunc);
  if (f)
    f.write(reinterpret_cast<const char*>(&target), sizeof(target));
}

std::optional<DisplayTarget> LoadSavedHdrState()
{
  std::ifstream f(SavedHdrFile(), std::ios::binary);
  DisplayTarget t{};
  if (!f || !f.read(reinterpret_cast<char*>(&t), sizeof(t)))
    return {};
  return t;
}

void DeleteSavedHdrState()
{
  DeleteFileW(SavedHdrFile().c_str());
}

std::optional<NvU32> FindStandardDolbyVisionDisplay(const std::wstring& gdiName, bool log = true)
{
  NvU32 displayId = 0;
  const std::string name = NarrowAscii(gdiName);
  const NvAPI_Status idStatus = NvAPI_DISP_GetDisplayIdByDisplayName(name.c_str(), &displayId);
  if (idStatus != NVAPI_OK)
  {
    if (log)
      LogMsg(NUVIO_DV_LOG_WARNING,
             "Dolby Vision output: " + name + " is not an NVIDIA display (status " +
                 std::to_string(static_cast<int>(idStatus)) + ").");
    return {};
  }

  NV_HDR_CAPABILITIES capabilities{};
  capabilities.version = NV_HDR_CAPABILITIES_VER;
  const NvAPI_Status hdrStatus = NvAPI_Disp_GetHdrCapabilities(displayId, &capabilities);
  if (hdrStatus != NVAPI_OK || !capabilities.isDolbyVisionSupported)
  {
    if (log)
      LogMsg(NUVIO_DV_LOG_WARNING,
             "Dolby Vision output: " + name + " does not report Dolby Vision support (status " +
                 std::to_string(static_cast<int>(hdrStatus)) + ", flag " +
                 std::to_string(static_cast<unsigned>(capabilities.isDolbyVisionSupported)) + ").");
    return {};
  }

  const auto& dv = capabilities.dv_static_metadata;
  const bool standard = dv.VSVDB_version < 2 || dv.interface_supported_by_sink >= 2;
  if (log)
  {
    std::ostringstream oss;
    oss << "Dolby Vision output: " << name << " reports Dolby VSVDB version "
        << static_cast<unsigned>(dv.VSVDB_version) << ", interface "
        << static_cast<unsigned>(dv.interface_supported_by_sink);
    if (!standard)
      oss << "; only low-latency Dolby Vision (TV-led required)";
    oss << ".";
    LogMsg(standard ? NUVIO_DV_LOG_DEBUG : NUVIO_DV_LOG_WARNING, oss.str());
  }
  if (!standard)
    return {};
  return displayId;
}

std::optional<NvU32> OpenDisplay(const std::wstring& gdiName, bool log = true)
{
  const NvAPI_Status init = NvAPI_Initialize();
  if (init != NVAPI_OK)
  {
    if (log)
      LogMsg(NUVIO_DV_LOG_WARNING, "Dolby Vision output: NVAPI initialization failed (status " +
                                       std::to_string(static_cast<int>(init)) + ").");
    return {};
  }
  const auto displayId = FindStandardDolbyVisionDisplay(gdiName, log);
  if (!displayId)
    NvAPI_Unload();
  return displayId;
}

std::optional<NV_HDR_COLOR_DATA> GetHdr(NvU32 displayId)
{
  NV_HDR_COLOR_DATA hdr{};
  hdr.version = NV_HDR_COLOR_DATA_VER;
  hdr.cmd = NV_HDR_CMD_GET;
  if (NvAPI_Disp_HdrColorControl(displayId, &hdr) != NVAPI_OK)
    return {};
  return hdr;
}

NvAPI_Status SetHdrStatus(NvU32 displayId, NV_HDR_COLOR_DATA hdr)
{
  hdr.version = NV_HDR_COLOR_DATA_VER;
  hdr.cmd = NV_HDR_CMD_SET;
  return NvAPI_Disp_HdrColorControl(displayId, &hdr);
}

std::optional<NV_COLOR_DATA> GetColour(NvU32 displayId)
{
  NV_COLOR_DATA colour{};
  colour.version = NV_COLOR_DATA_VER;
  colour.size = sizeof(colour);
  colour.cmd = NV_COLOR_CMD_GET;
  if (NvAPI_Disp_ColorControl(displayId, &colour) != NVAPI_OK)
    return {};
  return colour;
}

NvAPI_Status SetColour(NvU32 displayId, NV_COLOR_DATA colour)
{
  colour.version = NV_COLOR_DATA_VER;
  colour.size = sizeof(colour);
  colour.cmd = NV_COLOR_CMD_SET;
  return NvAPI_Disp_ColorControl(displayId, &colour);
}

NvAPI_Status SetColourInCurrentMode(const std::wstring& gdiName,
                                    NvU32 displayId,
                                    const NV_COLOR_DATA& colour)
{
  DEVMODEW current{};
  DEVMODEW saved{};
  current.dmSize = saved.dmSize = sizeof(DEVMODEW);
  const auto save = [&gdiName](DEVMODEW& mode)
  {
    mode.dmDriverExtra = 0;
    mode.dmFields = DM_PELSWIDTH | DM_PELSHEIGHT | DM_DISPLAYFREQUENCY | DM_DISPLAYFLAGS;
    return ChangeDisplaySettingsExW(gdiName.c_str(), &mode, nullptr,
                                    CDS_UPDATEREGISTRY | CDS_NORESET,
                                    nullptr) == DISP_CHANGE_SUCCESSFUL;
  };
  const bool switched =
      EnumDisplaySettingsW(gdiName.c_str(), ENUM_CURRENT_SETTINGS, &current) &&
      EnumDisplaySettingsW(gdiName.c_str(), ENUM_REGISTRY_SETTINGS, &saved) && save(current);
  const NvAPI_Status status = SetColour(displayId, colour);
  if (switched && !save(saved))
    LogMsg(NUVIO_DV_LOG_ERROR, "Dolby Vision output: restoring the saved display mode failed.");
  return status;
}

void PowerCycleDisplay(HWND topLevel,
                       NvU32 displayId,
                       const DisplayTarget& target,
                       DWORD preDelayMs = 2000)
{
  if (preDelayMs > 0)
    Sleep(preDelayMs);
  DWORD_PTR result = 0;
  if (topLevel && !SendMessageTimeoutW(topLevel, WM_SYSCOMMAND, SC_MONITORPOWER, 2,
                                       SMTO_ABORTIFHUNG, 2000, &result))
    LogMsg(NUVIO_DV_LOG_WARNING, "Dolby Vision output: turning the display off failed.");
  Sleep(2000);
  const auto wakeStart = std::chrono::steady_clock::now();
  INPUT move[2]{};
  move[0].type = move[1].type = INPUT_MOUSE;
  move[0].mi.dwFlags = move[1].mi.dwFlags = MOUSEEVENTF_MOVE;
  move[0].mi.dx = 1;
  move[1].mi.dx = -1;
  if (SendInput(2, move, sizeof(INPUT)) != 2)
    LogMsg(NUVIO_DV_LOG_WARNING, "Dolby Vision output: turning the display on again failed.");

  // Keep a safe minimum floor so HDMI power-on re-training starts before polling, then
  // proceed as soon as the link reports active HDMI timing, 8 bpc RGB, and VRR off cleanly
  // twice in a row (capped at the original 3000 ms wait).
  Sleep(1300);
  unsigned readyStreak = 0;
  while (true)
  {
    const auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(
                               std::chrono::steady_clock::now() - wakeStart)
                               .count();
    const ActiveDisplay cur = GetActiveDisplay(target);
    NV_TIMING_INPUT tin{};
    tin.version = NV_TIMING_INPUT_VER;
    tin.type = NV_TIMING_OVERRIDE_CURRENT;
    NV_TIMING timing{};
    const bool timingOk =
        NvAPI_DISP_GetTiming(displayId, &tin, &timing) == NVAPI_OK && timing.HVisible > 0 &&
        timing.pclk > 0;
    const auto col = GetColour(displayId);
    const bool colOk =
        col && col->data.bpc == NV_BPC_8 && col->data.colorFormat == NV_COLOR_FORMAT_RGB;
    NV_GET_VRR_INFO vrr{};
    vrr.version = NV_GET_VRR_INFO_VER;
    const NvAPI_Status vrrSt = NvAPI_Disp_GetVRRInfo(displayId, &vrr);
    const bool vrrClear = (vrrSt != NVAPI_OK) || !vrr.bIsVRRPossible || !vrr.bIsDisplayInVRRMode;
    if (cur.hdmi && cur.width > 0 && cur.refresh > 0.0 && timingOk && colOk && vrrClear)
    {
      if (++readyStreak >= 2)
      {
        LogMsg(NUVIO_DV_LOG_INFO,
               "Dolby Vision output: display link ready after power-cycle wake (" +
                   std::to_string(elapsedMs) + " ms).");
        return;
      }
    }
    else
    {
      readyStreak = 0;
    }
    if (elapsedMs >= 3000)
    {
      LogMsg(NUVIO_DV_LOG_WARNING,
             "Dolby Vision output: power-cycle wake poll hit 3000 ms cap (vrrClear=" +
                 std::string(vrrClear ? "1" : "0") + "); continuing.");
      return;
    }
    Sleep(50);
  }
}

bool WaitForVrrExit(NvU32 displayId, const std::function<void()>& presentBlack)
{
  const auto start = std::chrono::steady_clock::now();
  bool seen = false;
  bool inVrr = false;
  unsigned clear = 0;
  for (unsigned attempt = 0; attempt < 140; ++attempt)
  {
    NV_GET_VRR_INFO vrr{};
    vrr.version = NV_GET_VRR_INFO_VER;
    const NvAPI_Status status = NvAPI_Disp_GetVRRInfo(displayId, &vrr);
    if (status == NVAPI_NOT_SUPPORTED || status == NVAPI_NO_IMPLEMENTATION ||
        (status == NVAPI_OK && !vrr.bIsVRRPossible))
      return true;
    if (status == NVAPI_OK)
    {
      inVrr = vrr.bIsDisplayInVRRMode != 0;
      seen |= inVrr;
      clear = inVrr ? 0 : clear + 1;
    }
    const unsigned requiredClear = seen ? 3u : 2u;
    if (clear >= requiredClear)
      break;
    if (presentBlack)
      presentBlack();
    Sleep(25);
  }
  if (inVrr)
    LogMsg(NUVIO_DV_LOG_ERROR,
           "Dolby Vision output: G-SYNC keeps the display in VRR mode. Set Monitor Technology to "
           "Fixed Refresh for Nuvio in the NVIDIA Control Panel, or turn G-SYNC off.");
  else if (seen)
  {
    const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                        std::chrono::steady_clock::now() - start)
                        .count();
    LogMsg(NUVIO_DV_LOG_INFO,
           "Dolby Vision output: display left VRR mode after " + std::to_string(ms) + " ms.");
  }
  return !inVrr;
}

void CopyDrsString(NvAPI_UnicodeString& target, const wchar_t* text)
{
  static_assert(sizeof(wchar_t) == sizeof(NvU16));
  std::memset(target, 0, sizeof(target));
  const size_t len = std::min<size_t>(wcslen(text), NVAPI_UNICODE_STRING_MAX - 1);
  std::memcpy(target, text, len * sizeof(wchar_t));
}

std::wstring CurrentExeBaseName()
{
  wchar_t path[MAX_PATH]{};
  if (GetModuleFileNameW(nullptr, path, MAX_PATH) == 0)
    return L"Nuvio.exe";
  std::wstring s(path);
  const auto slash = s.find_last_of(L"\\/");
  return slash == std::wstring::npos ? s : s.substr(slash + 1);
}

void SaveColour(const NV_COLOR_DATA& colour)
{
  std::ofstream f(SavedColourFile(), std::ios::binary | std::ios::trunc);
  if (!f || !f.write(reinterpret_cast<const char*>(&colour), sizeof(colour)))
    LogMsg(NUVIO_DV_LOG_WARNING, "Dolby Vision output: saving the output colour failed.");
}

std::optional<NV_COLOR_DATA> LoadSavedColour()
{
  std::ifstream f(SavedColourFile(), std::ios::binary);
  NV_COLOR_DATA colour{};
  if (!f || !f.read(reinterpret_cast<char*>(&colour), sizeof(colour)) ||
      colour.version != NV_COLOR_DATA_VER)
    return {};
  return colour;
}

void RestoreColour(NvU32 displayId, NV_COLOR_DATA colour)
{
  if (colour.data.colorSelectionPolicy != NV_COLOR_SELECTION_POLICY_USER)
  {
    colour.data.colorFormat = NV_COLOR_FORMAT_AUTO;
    colour.data.colorimetry = NV_COLOR_COLORIMETRY_AUTO;
    colour.data.dynamicRange = NV_DYNAMIC_RANGE_AUTO;
    colour.data.bpc = NV_BPC_DEFAULT;
  }
  const NvAPI_Status status = SetColour(displayId, colour);
  if (status != NVAPI_OK)
  {
    LogMsg(NUVIO_DV_LOG_WARNING, "Dolby Vision output: restoring the output colour failed (" +
                                     std::to_string(static_cast<int>(status)) + ").");
    return;
  }
  DeleteFileW(SavedColourFile().c_str());
}

bool RunExitHelperProcess(NvU32 displayId)
{
  const std::wstring helper = ExitHelperExePath();
  if (helper.empty() || GetFileAttributesW(helper.c_str()) == INVALID_FILE_ATTRIBUTES)
  {
    LogMsg(NUVIO_DV_LOG_WARNING,
           "Dolby Vision output: nuvio-dv-exit-helper.exe not found next to nuvio_dv_tunnel.dll.");
    return false;
  }
  std::wstring cmd = L"\"" + helper + L"\" " + std::to_wstring(displayId);
  STARTUPINFOW startup{};
  startup.cb = sizeof(startup);
  PROCESS_INFORMATION proc{};
  if (!CreateProcessW(helper.c_str(), cmd.data(), nullptr, nullptr, FALSE, CREATE_NO_WINDOW,
                      nullptr, nullptr, &startup, &proc))
    return false;
  CloseHandle(proc.hThread);
  const bool exited = WaitForSingleObject(proc.hProcess, 5000) == WAIT_OBJECT_0;
  DWORD exitCode = 1;
  if (exited)
    GetExitCodeProcess(proc.hProcess, &exitCode);
  CloseHandle(proc.hProcess);
  return exited && exitCode == 0;
}

bool EndDriverDolbyVision(NvU32 displayId)
{
  if (RunExitHelperProcess(displayId))
  {
    for (unsigned attempt = 0; attempt < 20; ++attempt)
    {
      const auto hdr = GetHdr(displayId);
      if (hdr && hdr->hdrMode == NV_HDR_MODE_OFF)
        return true;
      Sleep(25);
    }
  }
  LogMsg(NUVIO_DV_LOG_WARNING,
         "Dolby Vision output: the driver did not end its Dolby Vision state.");
  return false;
}

bool ReportedSdr(NvU32 displayId)
{
  NV_DISPLAY_OUTPUT_MODE mode{};
  return NvAPI_Disp_GetOutputMode(displayId, &mode) == NVAPI_OK &&
         mode == NV_DISPLAY_OUTPUT_MODE_SDR;
}

std::optional<NV_TIMING> GetTiming(NvU32 displayId,
                                   NV_TIMING_OVERRIDE type,
                                   NvU32 width = 0,
                                   NvU32 height = 0,
                                   float refresh = 0.0f)
{
  NV_TIMING_INPUT input{};
  input.version = NV_TIMING_INPUT_VER;
  input.type = type;
  if (type != NV_TIMING_OVERRIDE_CURRENT)
  {
    input.width = width;
    input.height = height;
    input.rr = refresh;
  }
  NV_TIMING timing{};
  if (NvAPI_DISP_GetTiming(displayId, &input, &timing) != NVAPI_OK)
    return {};
  return timing;
}

bool IsMovieTiming(const NV_TIMING& t, const HdmiVicFormat& format)
{
  const NvU32 exactRrx1k = (format.numerator * 1000 + format.denominator / 2) / format.denominator;
  const auto within1 = [](NvU32 value, NvU32 expected)
  { return value + 1 >= expected && value <= expected + 1; };
  return t.HVisible == format.width && t.VVisible == format.height && t.HBorder == 0 &&
         t.VBorder == 0 && t.HTotal == format.hTotal && t.VTotal == format.vTotal &&
         within1(t.pclk, format.pclk) && t.HFrontPorch == format.hFrontPorch &&
         t.HSyncWidth == format.hSyncWidth && t.VFrontPorch == format.vFrontPorch &&
         t.VSyncWidth == format.vSyncWidth && t.HSyncPol == 0 && t.VSyncPol == 0 &&
         t.interlaced == 0 &&
         (within1(t.etc.rrx1k, format.rrx1k) || within1(t.etc.rrx1k, exactRrx1k));
}

bool HasHdmiVicTiming(NvU32 displayId, const HdmiVicFormat& format)
{
  const auto current = GetTiming(displayId, NV_TIMING_OVERRIDE_CURRENT);
  const bool tagged = current && IsMovieTiming(*current, format) &&
                      (current->etc.status & 0xffff) == DOLBY_VISION_TIMING_STATUS;
  if (!tagged)
  {
    char buf[128];
    std::snprintf(buf, sizeof(buf),
                  "Dolby Vision output: HDMI_VIC 0 timing is missing (status 0x%x).",
                  current ? current->etc.status : 0u);
    LogMsg(NUVIO_DV_LOG_ERROR, buf);
  }
  return tagged;
}

bool ApplyHdmiVicTiming(NvU32 displayId, const HdmiVicFormat& format)
{
  const auto edid = GetTiming(displayId, NV_TIMING_OVERRIDE_EDID, format.width, format.height,
                              static_cast<float>(format.numerator) / format.denominator);
  std::optional<NV_TIMING> timing = edid;
  if (!timing || !IsMovieTiming(*timing, format))
    timing = GetTiming(displayId, NV_TIMING_OVERRIDE_CURRENT);
  if (edid && (!timing || !IsMovieTiming(*timing, format)))
  {
    timing = edid;
    if (std::abs(static_cast<double>(edid->pclk) / format.pclk - 1.0) < 0.002)
    {
      timing->pclk = format.pclk;
      timing->etc.rrx1k = format.rrx1k;
      LogMsg(NUVIO_DV_LOG_INFO, "Dolby Vision output: using EDID timing with pclk " +
                                    std::to_string(format.pclk) + " instead of " +
                                    std::to_string(edid->pclk) + ".");
    }
  }
  if (!timing || !IsMovieTiming(*timing, format))
  {
    char buf[160];
    std::snprintf(buf, sizeof(buf),
                  "Dolby Vision output: EDID %ux%u/%.3f timing is not the expected movie timing.",
                  format.width, format.height,
                  static_cast<double>(format.numerator) / format.denominator);
    LogMsg(NUVIO_DV_LOG_ERROR, buf);
    return false;
  }

  timing->etc.status = (timing->etc.status & 0xffff0000u) | DOLBY_VISION_TIMING_STATUS;
  NV_CUSTOM_DISPLAY custom{};
  custom.version = NV_CUSTOM_DISPLAY_VER;
  custom.width = format.width;
  custom.height = format.height;
  custom.depth = 32;
  custom.colorFormat = NV_FORMAT_A8R8G8B8;
  custom.srcPartition = {0.0f, 0.0f, 1.0f, 1.0f};
  custom.xRatio = 1.0f;
  custom.yRatio = 1.0f;
  custom.timing = *timing;

  NvU32 id = displayId;
  const NvAPI_Status status = NvAPI_DISP_TryCustomDisplay(&id, 1, &custom);
  if (status != NVAPI_OK)
  {
    LogMsg(NUVIO_DV_LOG_ERROR, "Dolby Vision output: HDMI_VIC 0 custom timing rejected (" +
                                   std::to_string(static_cast<int>(status)) + ").");
    return false;
  }

  for (unsigned attempt = 0; attempt < 80; ++attempt)
  {
    const auto current = GetTiming(displayId, NV_TIMING_OVERRIDE_CURRENT);
    if (current && (current->etc.status & 0xffff) == DOLBY_VISION_TIMING_STATUS)
    {
      char buf[192];
      std::snprintf(buf, sizeof(buf),
                    "Dolby Vision output: HDMI_VIC 0 timing applied (status 0x%x, %ux%u %.3f Hz).",
                    current->etc.status, format.width, format.height,
                    static_cast<double>(format.numerator) / format.denominator);
      LogMsg(NUVIO_DV_LOG_INFO, buf);
      return true;
    }
    Sleep(25);
  }
  LogMsg(NUVIO_DV_LOG_ERROR, "Dolby Vision output: HDMI_VIC 0 timing was not applied.");
  return false;
}

void RevertHdmiVicTiming(NvU32 displayId)
{
  NvU32 id = displayId;
  const NvAPI_Status status = NvAPI_DISP_RevertCustomDisplayTrial(&id, 1);
  if (status != NVAPI_OK)
    LogMsg(NUVIO_DV_LOG_WARNING, "Dolby Vision output: reverting HDMI_VIC timing failed (" +
                                     std::to_string(static_cast<int>(status)) + ").");
}

} // namespace

struct CNvDvOutput::Impl
{
  HWND window{};
  NvU32 displayId{};
  DisplayTarget target{};
  NV_HDR_COLOR_DATA originalHdr{};
  std::optional<NV_COLOR_DATA> originalColour;
  NvU32 colourDisplayId{};
  bool fixedRefreshProfileApplied{};
  bool keepFixedRefreshAcrossLeave{};
  bool lastEnterFailedDueToVrrAfterProfileCreate{};
  bool turnedWindowsHdrOff{};
  bool colourCommittedAfterHdrOff{};
  DisplayTarget hdrOffTarget{};
  bool initialized{};
  bool hdmiVicTiming{};
  bool carrierSwapChain{};
  bool active{};
  bool suspended{};
  unsigned activeWidth{0};
  unsigned activeHeight{0};
  double activeFps{0.0};
  std::string mode;
};

CNvDvOutput::CNvDvOutput() : m_impl(std::make_unique<Impl>()) {}

CNvDvOutput::~CNvDvOutput()
{
  Leave(true, {}, {});
}

void CNvDvOutput::SetLogCallback(LogCallback cb)
{
  std::lock_guard<std::mutex> lock(gLogLock);
  gLogCb = std::move(cb);
}

void CNvDvOutput::Log(int level, const std::string& message)
{
  LogMsg(level, message);
}

enum class FixedRefreshEnsureResult
{
  NOT_NEEDED_OR_USER_PROFILE,
  ALREADY_NUVIO_PROFILE,
  CREATED_NUVIO_PROFILE,
  FAILED,
};

FixedRefreshEnsureResult EnsureFixedRefreshProfileForDv()
{
  if (NvAPI_Initialize() != NVAPI_OK)
    return FixedRefreshEnsureResult::FAILED;
  NvDRSSessionHandle session{};
  if (NvAPI_DRS_CreateSession(&session) != NVAPI_OK)
  {
    NvAPI_Unload();
    return FixedRefreshEnsureResult::FAILED;
  }

  const std::wstring exeName = CurrentExeBaseName();
  FixedRefreshEnsureResult result = FixedRefreshEnsureResult::FAILED;
  auto update = [&]() -> NvAPI_Status
  {
    NvAPI_Status status = NvAPI_DRS_LoadSettings(session);
    if (status != NVAPI_OK)
      return status;

    NvAPI_UnicodeString executable;
    CopyDrsString(executable, exeName.c_str());
    NvDRSProfileHandle profile{};
    NVDRS_APPLICATION application{};
    application.version = NVDRS_APPLICATION_VER;
    status = NvAPI_DRS_FindApplicationByName(session, executable, &profile, &application);
    if (status == NVAPI_OK)
    {
      NVDRS_PROFILE info{};
      info.version = NVDRS_PROFILE_VER;
      status = NvAPI_DRS_GetProfileInfo(session, profile, &info);
      if (status != NVAPI_OK)
        return status;
      if (wcscmp(reinterpret_cast<const wchar_t*>(info.profileName), FIXED_REFRESH_PROFILE) == 0)
        result = FixedRefreshEnsureResult::ALREADY_NUVIO_PROFILE;
      else
        result = FixedRefreshEnsureResult::NOT_NEEDED_OR_USER_PROFILE;
      return NVAPI_OK;
    }
    if (status != NVAPI_EXECUTABLE_NOT_FOUND)
      return status;

    NvDRSProfileHandle base{};
    NVDRS_SETTING gsync{};
    gsync.version = NVDRS_SETTING_VER;
    if (NvAPI_DRS_GetBaseProfile(session, &base) == NVAPI_OK &&
        NvAPI_DRS_GetSetting(session, base, VRR_MODE_ID, &gsync) == NVAPI_OK &&
        gsync.u32CurrentValue == VRR_MODE_DISABLED)
    {
      result = FixedRefreshEnsureResult::NOT_NEEDED_OR_USER_PROFILE;
      return NVAPI_OK;
    }

    NVDRS_PROFILE info{};
    info.version = NVDRS_PROFILE_VER;
    CopyDrsString(info.profileName, FIXED_REFRESH_PROFILE);
    info.gpuSupport.geforce = 1;
    info.gpuSupport.quadro = 1;
    status = NvAPI_DRS_CreateProfile(session, &info, &profile);
    if (status != NVAPI_OK)
      return status;
    application = {};
    application.version = NVDRS_APPLICATION_VER;
    CopyDrsString(application.appName, exeName.c_str());
    CopyDrsString(application.userFriendlyName, L"Nuvio");
    status = NvAPI_DRS_CreateApplication(session, profile, &application);
    if (status != NVAPI_OK)
      return status;
    for (const NvU32 id : {VRR_APP_OVERRIDE_ID, VRR_APP_OVERRIDE_REQUEST_STATE_ID})
    {
      NVDRS_SETTING setting{};
      setting.version = NVDRS_SETTING_VER;
      setting.settingId = id;
      setting.settingType = NVDRS_DWORD_TYPE;
      setting.u32CurrentValue = VRR_APP_OVERRIDE_FIXED_REFRESH;
      status = NvAPI_DRS_SetSetting(session, profile, &setting);
      if (status != NVAPI_OK)
        return status;
    }
    status = NvAPI_DRS_SaveSettings(session);
    if (status == NVAPI_OK)
    {
      result = FixedRefreshEnsureResult::CREATED_NUVIO_PROFILE;
      LogMsg(NUVIO_DV_LOG_INFO,
             "Dolby Vision output: set " + NarrowAscii(exeName) +
                 " to Fixed Refresh in NVIDIA settings for DV playback.");
    }
    return status;
  };

  const NvAPI_Status status = update();
  if (status != NVAPI_OK)
    LogMsg(NUVIO_DV_LOG_WARNING, "Dolby Vision output: updating NVIDIA profile failed (" +
                                     std::to_string(static_cast<int>(status)) + ").");
  NvAPI_DRS_DestroySession(session);
  NvAPI_Unload();
  return result;
}

void CNvDvOutput::SetFixedRefreshProfile(bool enable)
{
  if (enable)
  {
    EnsureFixedRefreshProfileForDv();
    return;
  }
  if (NvAPI_Initialize() != NVAPI_OK)
    return;
  NvDRSSessionHandle session{};
  if (NvAPI_DRS_CreateSession(&session) != NVAPI_OK)
  {
    NvAPI_Unload();
    return;
  }

  const std::wstring exeName = CurrentExeBaseName();
  const auto update = [&]() -> NvAPI_Status
  {
    NvAPI_Status status = NvAPI_DRS_LoadSettings(session);
    if (status != NVAPI_OK)
      return status;

    NvAPI_UnicodeString executable;
    CopyDrsString(executable, exeName.c_str());
    NvDRSProfileHandle profile{};
    NVDRS_APPLICATION application{};
    application.version = NVDRS_APPLICATION_VER;
    status = NvAPI_DRS_FindApplicationByName(session, executable, &profile, &application);
    if (status == NVAPI_OK)
    {
      NVDRS_PROFILE info{};
      info.version = NVDRS_PROFILE_VER;
      status = NvAPI_DRS_GetProfileInfo(session, profile, &info);
      if (status != NVAPI_OK ||
          wcscmp(reinterpret_cast<const wchar_t*>(info.profileName), FIXED_REFRESH_PROFILE) != 0)
        return status;
      status = NvAPI_DRS_DeleteProfile(session, profile);
      if (status == NVAPI_OK)
      {
        status = NvAPI_DRS_SaveSettings(session);
        if (status == NVAPI_OK)
          LogMsg(NUVIO_DV_LOG_INFO,
                 "Dolby Vision output: removed Fixed Refresh profile for " + NarrowAscii(exeName) + ".");
      }
      return status;
    }
    if (status != NVAPI_EXECUTABLE_NOT_FOUND)
      return status;
    return NVAPI_OK;
  };

  const NvAPI_Status status = update();
  if (status != NVAPI_OK)
    LogMsg(NUVIO_DV_LOG_WARNING, "Dolby Vision output: removing NVIDIA profile failed (" +
                                     std::to_string(static_cast<int>(status)) + ").");
  NvAPI_DRS_DestroySession(session);
  NvAPI_Unload();
}

void CNvDvOutput::SetHandoffPending(bool pending)
{
  gHandoffPending.store(pending);
}

bool CNvDvOutput::IsHandoffPending()
{
  return gHandoffPending.load();
}

bool CNvDvOutput::HasPendingPreEnterState()
{
  std::lock_guard<std::mutex> lock(gPreEnterHdrLock);
  return gHasPreTurnedOffHdr || gHasPreSwitchedColour || gPreColourCommittedAfterHdrOff ||
         gPreSetFixedRefresh || (gPreColourWorker != nullptr);
}

bool CNvDvOutput::PrepareBeforeVo(HWND hwnd)
{
  if (!hwnd || !IsWindow(hwnd))
    return false;
  CNvDvOutput probe;
  probe.SetWindow(hwnd);
  if (!probe.IsFullscreenUncovered(nullptr, false))
    return false;

  const std::wstring gdiName = DisplayNameForWindow(hwnd);
  if (gdiName.empty())
    return false;
  const auto targetOpt = FindTarget(gdiName);
  if (!targetOpt || !GetActiveDisplay(*targetOpt).hdmi)
    return false;

  // Finish any prior pre-enter colour worker before touching NVAPI.
  WaitForPreEnterColourWorker(true);

  const auto preDisplay = OpenDisplay(gdiName, false);
  if (!preDisplay)
    return false;

  NV_GET_VRR_INFO vrr{};
  vrr.version = NV_GET_VRR_INFO_VER;
  const bool needsFixedRefresh =
      NvAPI_Disp_GetVRRInfo(*preDisplay, &vrr) == NVAPI_OK && vrr.bIsVRRPossible &&
      (vrr.bIsVRREnabled || vrr.bIsDisplayInVRRMode);
  NvAPI_Unload();

  bool turnedHdrOffHere = false;
  if (IsWindowsHdrOn(*targetOpt))
  {
    LogMsg(NUVIO_DV_LOG_INFO,
           "Dolby Vision output: pre-turning Windows HDR off before mpv VO init.");
    if (SetWindowsHdrState(*targetOpt, false))
    {
      {
        std::lock_guard<std::mutex> lock(gPreEnterHdrLock);
        gPreTurnedOffHdrAdapter = targetOpt->adapterId;
        gPreTurnedOffHdrId = targetOpt->id;
        gHasPreTurnedOffHdr = true;
      }
      SaveHdrState(*targetOpt);
      for (unsigned attempt = 0; attempt < 120; ++attempt)
      {
        if (!IsWindowsHdrOn(*targetOpt))
          break;
        Sleep(25);
      }
      turnedHdrOffHere = true;
    }
  }

  bool fixedRefreshSet = false;
  if (needsFixedRefresh)
  {
    const FixedRefreshEnsureResult fr = EnsureFixedRefreshProfileForDv();
    if (fr == FixedRefreshEnsureResult::CREATED_NUVIO_PROFILE ||
        fr == FixedRefreshEnsureResult::ALREADY_NUVIO_PROFILE)
    {
      std::lock_guard<std::mutex> lock(gPreEnterHdrLock);
      gPreSetFixedRefresh = true;
      fixedRefreshSet = true;
    }
  }

  // Run the 350 ms post-HDR-off settle + 8 bpc RGB commit on a detached ref-counted worker so
  // mpv's demuxer/seek and WebView2 initialization overlap with the ~1.3 s NVIDIA colour switch
  // without holding a joinable static std::thread across process exit / DLL unload.
  const DisplayTarget targetCopy = *targetOpt;
  auto workerState = std::make_shared<PreColourWorkerState>();
  {
    std::lock_guard<std::mutex> lock(gPreEnterHdrLock);
    gPreColourWorker = workerState;
  }
  std::thread(
      [workerState, gdiName, targetCopy, turnedHdrOffHere]()
      {
        struct DoneGuard
        {
          std::shared_ptr<PreColourWorkerState> state;
          ~DoneGuard()
          {
            std::lock_guard<std::mutex> lk(state->mutex);
            state->done = true;
            state->cv.notify_all();
          }
        } doneGuard{workerState};

        if (turnedHdrOffHere)
        {
          std::unique_lock<std::mutex> lk(workerState->mutex);
          if (workerState->cv.wait_for(lk, std::chrono::milliseconds(350),
                                       [&] { return workerState->cancel; }))
            return;
        }
        {
          std::lock_guard<std::mutex> lk(workerState->mutex);
          if (workerState->cancel)
            return;
        }
        if (IsWindowsHdrOn(targetCopy))
          return;
        const auto colDisplay = OpenDisplay(gdiName, false);
        if (!colDisplay)
          return;
        const auto colour = GetColour(*colDisplay);
        if (colour && (colour->data.bpc != NV_BPC_8 ||
                       colour->data.colorFormat != NV_COLOR_FORMAT_RGB))
        {
          NV_COLOR_DATA tunnel = *colour;
          tunnel.data.colorSelectionPolicy = NV_COLOR_SELECTION_POLICY_USER;
          tunnel.data.colorFormat = NV_COLOR_FORMAT_RGB;
          tunnel.data.colorimetry = NV_COLOR_COLORIMETRY_RGB;
          tunnel.data.dynamicRange = NV_DYNAMIC_RANGE_VESA;
          tunnel.data.bpc = NV_BPC_8;
          SaveColour(*colour);
          const NvAPI_Status st = SetColourInCurrentMode(gdiName, *colDisplay, tunnel);
          if (st == NVAPI_OK)
          {
            std::lock_guard<std::mutex> lk(gPreEnterHdrLock);
            gHasPreSwitchedColour = true;
            gPreSwitchedOriginalColour = *colour;
            gPreSwitchedColourDisplayId = *colDisplay;
            gPreSwitchedColourWasNon8Bpc = (colour->data.bpc != NV_BPC_8);
            gPreSwitchedColourCommittedAt = std::chrono::steady_clock::now();
            LogMsg(NUVIO_DV_LOG_INFO,
                   "Dolby Vision output: background pre-switch to 8 bpc RGB complete.");
          }
          else
          {
            DeleteFileW(SavedColourFile().c_str());
            LogMsg(NUVIO_DV_LOG_WARNING,
                   "Dolby Vision output: background 8 bpc RGB switch failed (" +
                       std::to_string(static_cast<int>(st)) + "); will retry in Enter().");
          }
        }
        else if (colour && turnedHdrOffHere)
        {
          const bool saveDefaultPolicy =
              (colour->data.colorSelectionPolicy != NV_COLOR_SELECTION_POLICY_USER);
          NV_COLOR_DATA tenBpc = *colour;
          tenBpc.data.colorSelectionPolicy = NV_COLOR_SELECTION_POLICY_USER;
          tenBpc.data.colorFormat = NV_COLOR_FORMAT_RGB;
          tenBpc.data.colorimetry = NV_COLOR_COLORIMETRY_RGB;
          tenBpc.data.dynamicRange = NV_DYNAMIC_RANGE_VESA;
          tenBpc.data.bpc = NV_BPC_10;
          NV_COLOR_DATA eightBpc = tenBpc;
          eightBpc.data.bpc = NV_BPC_8;
          if (saveDefaultPolicy)
            SaveColour(*colour);
          const NvAPI_Status st10 = SetColourInCurrentMode(gdiName, *colDisplay, tenBpc);
          if (st10 == NVAPI_OK)
          {
            {
              std::unique_lock<std::mutex> lk(workerState->mutex);
              workerState->cv.wait_for(lk, std::chrono::milliseconds(200),
                                       [&] { return workerState->cancel; });
            }
            const NvAPI_Status st8 = SetColourInCurrentMode(gdiName, *colDisplay, eightBpc);
            std::lock_guard<std::mutex> lk(gPreEnterHdrLock);
            if (saveDefaultPolicy)
            {
              gHasPreSwitchedColour = true;
              gPreSwitchedOriginalColour = *colour;
              gPreSwitchedColourDisplayId = *colDisplay;
            }
            if (st8 == NVAPI_OK)
            {
              gPreColourCommittedAfterHdrOff = true;
              gPreSwitchedColourWasNon8Bpc = true;
              gPreSwitchedColourCommittedAt = std::chrono::steady_clock::now();
              LogMsg(NUVIO_DV_LOG_INFO,
                     "Dolby Vision output: background 10 bpc -> 8 bpc RGB pulse complete.");
            }
          }
          else if (saveDefaultPolicy)
          {
            DeleteFileW(SavedColourFile().c_str());
          }
        }
        NvAPI_Unload();
      })
      .detach();

  LogMsg(NUVIO_DV_LOG_INFO,
         "Dolby Vision output: pre-prepared before VO (hdrOff=" +
             std::string(turnedHdrOffHere ? "1" : "0") +
             " fixedRefresh=" + std::string(fixedRefreshSet ? "1" : "0") + ").");
  return true;
}

void CNvDvOutput::RestorePendingPreEnterHdr()
{
  if (gHandoffPending.load())
    return;
  WaitForPreEnterColourWorker(true);
  bool restoreHdr = false;
  DisplayTarget target{};
  bool restoreColour = false;
  NV_COLOR_DATA originalColour{};
  NvU32 colourDisplayId = 0;
  bool clearFixedRefresh = false;
  {
    std::lock_guard<std::mutex> lock(gPreEnterHdrLock);
    if (gHasPreTurnedOffHdr)
    {
      restoreHdr = true;
      target.adapterId = gPreTurnedOffHdrAdapter;
      target.id = gPreTurnedOffHdrId;
      gHasPreTurnedOffHdr = false;
    }
    if (gHasPreSwitchedColour)
    {
      restoreColour = true;
      originalColour = gPreSwitchedOriginalColour;
      colourDisplayId = gPreSwitchedColourDisplayId;
      gHasPreSwitchedColour = false;
    }
    if (gPreSetFixedRefresh)
    {
      clearFixedRefresh = true;
      gPreSetFixedRefresh = false;
    }
    gPreColourCommittedAfterHdrOff = false;
    gPreSwitchedColourWasNon8Bpc = false;
  }
  if (clearFixedRefresh)
    SetFixedRefreshProfile(false);
  if (restoreColour)
  {
    LogMsg(NUVIO_DV_LOG_INFO,
           "Dolby Vision output: restoring display colour switched before VO reinit.");
    if (NvAPI_Initialize() == NVAPI_OK)
    {
      RestoreColour(colourDisplayId, originalColour);
      NvAPI_Unload();
    }
  }
  if (!restoreHdr)
    return;
  LogMsg(NUVIO_DV_LOG_INFO, "Dolby Vision output: restoring Windows HDR turned off before VO reinit.");
  if (RestoreWindowsHdrReliably(target))
  {
    LogMsg(NUVIO_DV_LOG_INFO, "Dolby Vision output: Windows HDR restored.");
    DeleteSavedHdrState();
  }
  else
  {
    LogMsg(NUVIO_DV_LOG_WARNING,
           "Dolby Vision output: Windows HDR did not report active after pre-enter restore.");
  }
}

void CNvDvOutput::RemoveLeftoverOutput(HWND hwnd)
{
  const std::wstring gdiName = DisplayNameForWindow(hwnd);
  if (!gdiName.empty())
  {
    const auto display = OpenDisplay(gdiName, false);
    if (display)
    {
      const NvU32 displayId = *display;
      const auto hdr = GetHdr(displayId);
      if (hdr && hdr->hdrMode == NV_HDR_MODE_DOLBY_VISION)
      {
        LogMsg(NUVIO_DV_LOG_WARNING,
               "Dolby Vision output: ending a Dolby Vision state left by a previous session.");
        EndDriverDolbyVision(displayId);
      }
      const auto timing = GetTiming(displayId, NV_TIMING_OVERRIDE_CURRENT);
      if (timing && (timing->etc.status & 0xffff) == DOLBY_VISION_TIMING_STATUS)
      {
        LogMsg(NUVIO_DV_LOG_WARNING,
               "Dolby Vision output: removing a Dolby Vision timing left by a previous session.");
        RevertHdmiVicTiming(displayId);
      }
      if (const auto colour = LoadSavedColour())
      {
        LogMsg(NUVIO_DV_LOG_WARNING,
               "Dolby Vision output: restoring output colour left by a previous session.");
        RestoreColour(displayId, *colour);
      }
      NvAPI_Unload();
    }
  }
  if (const auto savedHdr = LoadSavedHdrState())
  {
    if (!TargetExistsInActivePaths(*savedHdr))
    {
      LogMsg(NUVIO_DV_LOG_INFO,
             "Dolby Vision output: saved Windows HDR target is no longer active (likely after a "
             "reboot or display change); removing stale state file.");
      DeleteSavedHdrState();
    }
    else
    {
      LogMsg(NUVIO_DV_LOG_INFO,
             "Dolby Vision output: restoring Windows HDR left off by a previous session.");
      if (!RestoreWindowsHdrReliably(*savedHdr))
        LogMsg(NUVIO_DV_LOG_WARNING, "Dolby Vision output: could not verify Windows HDR restored.");
      // Always remove the recovery file after attempting restore so an unrecoverable target
      // cannot stall every future launch.
      DeleteSavedHdrState();
    }
  }
  SetFixedRefreshProfile(false);
}

bool CNvDvOutput::IsSupportedDisplay(HWND hwnd)
{
  const std::wstring gdiName = DisplayNameForWindow(hwnd);
  if (gdiName.empty())
    return false;

  auto check = [&gdiName](bool log)
  {
    if (!GetActiveDisplay(gdiName).hdmi)
    {
      if (log)
        LogMsg(NUVIO_DV_LOG_WARNING,
               "Dolby Vision output: " + NarrowAscii(gdiName) + " is not an active HDMI output.");
      return false;
    }
    if (!OpenDisplay(gdiName, log))
      return false;
    NvAPI_Unload();
    return true;
  };

  static std::mutex cacheLock;
  static std::wstring cachedName;
  static int cachedResult = -1;
  static std::chrono::steady_clock::time_point checkedAt;
  std::lock_guard<std::mutex> lock(cacheLock);
  const auto now = std::chrono::steady_clock::now();
  if (gdiName == cachedName && cachedResult >= 0 && now - checkedAt < std::chrono::seconds(10))
    return cachedResult != 0;

  const bool supported = check(false);
  if (gdiName != cachedName || static_cast<int>(supported) != cachedResult)
    check(true);
  cachedName = gdiName;
  cachedResult = supported ? 1 : 0;
  checkedAt = now;
  return supported;
}

std::string CNvDvOutput::LastRefusal()
{
  std::lock_guard<std::mutex> lock(gRefusalLock);
  if (!gLastRefusal.empty() && gLastRefusal.back() == '.')
    return gLastRefusal.substr(0, gLastRefusal.size() - 1);
  return gLastRefusal;
}

void CNvDvOutput::SetWindow(HWND window) { m_impl->window = window; }

std::wstring CNvDvOutput::DisplayName() const { return DisplayNameForWindow(m_impl->window); }

bool CNvDvOutput::IsActive() const { return m_impl->active; }
bool CNvDvOutput::IsSuspended() const { return m_impl->suspended; }
bool CNvDvOutput::UsesCarrierSwapChain() const { return m_impl->carrierSwapChain; }
bool CNvDvOutput::LastEnterFailedDueToVrrAfterProfileCreate() const
{
  return m_impl->lastEnterFailedDueToVrrAfterProfileCreate;
}
std::string CNvDvOutput::ActiveMode() const { return m_impl->active ? m_impl->mode : std::string{}; }
double CNvDvOutput::ActiveFps() const { return m_impl->active ? m_impl->activeFps : 0.0; }
void CNvDvOutput::SetSuspended(bool suspended) { m_impl->suspended = suspended; }

std::optional<unsigned> CNvDvOutput::DisplayPeakPq() const
{
  const std::wstring gdiName = DisplayName();
  if (gdiName.empty())
    return {};
  const auto displayId = OpenDisplay(gdiName, false);
  if (!displayId)
    return {};
  NV_HDR_CAPABILITIES capabilities{};
  capabilities.version = NV_HDR_CAPABILITIES_VER;
  const NvAPI_Status status = NvAPI_Disp_GetHdrCapabilities(*displayId, &capabilities);
  NvAPI_Unload();
  if (status != NVAPI_OK)
    return {};

  const auto& dv = capabilities.dv_static_metadata;
  const unsigned code = dv.target_max_luminance;
  std::optional<unsigned> pq;
  if (dv.VSVDB_version == 0 && code <= 4095)
    pq = code;
  else if (dv.VSVDB_version == 1 && code <= 127)
    pq = DVTUNNEL::NitsToPq(100.0 + 50.0 * code);
  else if (dv.VSVDB_version == 2 && code <= 31)
    pq = 2055 + 65 * code;
  return pq;
}

OutputMode CNvDvOutput::SelectOutputMode(double fps) const
{
  const std::wstring gdiName = DisplayName();
  if (gdiName.empty())
    return {};
  const ActiveDisplay active = GetActiveDisplay(gdiName);
  if (active.width == 0 || active.height == 0)
    return {};
  const HdmiVicFormat* fmt = BestFormatForStream(active.width, active.height, fps);
  if (!fmt)
    return {};
  return {fmt->width, fmt->height, static_cast<double>(fmt->numerator) / fmt->denominator};
}

bool CNvDvOutput::IsFullscreenUncovered(std::string* whyBlocked,
                                        bool requireForeground) const
{
  HWND w = m_impl->window;
  if (!w || !IsWindow(w) || !IsWindowVisible(w))
  {
    if (whyBlocked)
      *whyBlocked = "window invalid or hidden";
    return false;
  }
  HWND topLevel = GetAncestor(w, GA_ROOT);
  if (!topLevel)
    topLevel = w;
  if (IsIconic(topLevel))
  {
    if (whyBlocked)
      *whyBlocked = "window minimized";
    return false;
  }

  HMONITOR monitor = MonitorFromWindow(topLevel, MONITOR_DEFAULTTONEAREST);
  MONITORINFO screen{sizeof(screen)};
  RECT winRect{};
  if (!monitor || !GetMonitorInfoW(monitor, &screen) || !GetWindowRect(w, &winRect))
  {
    if (whyBlocked)
      *whyBlocked = "monitor/window rect query failed";
    return false;
  }

  // The player surface must cover the full monitor so DWM flips it unmodified.
  constexpr LONG kTol = 2;
  const bool coversMonitor =
      std::abs(winRect.left - screen.rcMonitor.left) <= kTol &&
      std::abs(winRect.top - screen.rcMonitor.top) <= kTol &&
      std::abs(winRect.right - screen.rcMonitor.right) <= kTol &&
      std::abs(winRect.bottom - screen.rcMonitor.bottom) <= kTol;
  if (!coversMonitor)
  {
    if (whyBlocked)
    {
      char buf[160];
      std::snprintf(buf, sizeof(buf),
                    "not fullscreen (win=%ld,%ld..%ld,%ld mon=%ld,%ld..%ld,%ld)",
                    winRect.left, winRect.top, winRect.right, winRect.bottom,
                    screen.rcMonitor.left, screen.rcMonitor.top, screen.rcMonitor.right,
                    screen.rcMonitor.bottom);
      *whyBlocked = buf;
    }
    return false;
  }

  const HWND foreground = GetForegroundWindow();
  if (!foreground)
  {
    if (whyBlocked)
      *whyBlocked = "no foreground window";
    return false;
  }

  const bool isOwnForeground =
      (foreground == topLevel || GetAncestor(foreground, GA_ROOT) == topLevel);
  if (!isOwnForeground)
  {
    wchar_t fgCls[64]{};
    GetClassNameW(foreground, fgCls, 64);
    if (requireForeground)
    {
      if (whyBlocked)
        *whyBlocked = "backgrounded (foreground=" + NarrowAscii(fgCls) + ")";
      return false;
    }
    const bool isDesktopShell =
        (std::wcscmp(fgCls, L"Progman") == 0 || std::wcscmp(fgCls, L"WorkerW") == 0);
    if (!isDesktopShell)
    {
      RECT fgRect{};
      if (!GetWindowRect(foreground, &fgRect))
      {
        if (whyBlocked)
          *whyBlocked = "foreground rect query failed";
        return false;
      }
      RECT overlap{};
      if (IntersectRect(&overlap, &fgRect, &screen.rcMonitor) != FALSE)
      {
        if (whyBlocked)
          *whyBlocked = "covered by foreground window (" + NarrowAscii(fgCls) + ")";
        return false;
      }
    }
  }

  // Walk visible, non-cloaked top-level windows ABOVE topLevel in Z-order. This catches
  // Alt+Tab / Win+Tab task switchers and any app window sitting above Nuvio on the same
  // display, while ignoring always-topmost hidden taskbar/shell windows behind fullscreen.
  for (HWND above = GetWindow(topLevel, GW_HWNDPREV); above; above = GetWindow(above, GW_HWNDPREV))
  {
    if (above == topLevel || !IsWindowVisible(above) || IsIconic(above))
      continue;
    if (GetWindow(above, GW_OWNER) == topLevel)
      continue;
    DWORD cloaked = 0;
    if (SUCCEEDED(DwmGetWindowAttribute(above, DWMWA_CLOAKED, &cloaked, sizeof(cloaked))) &&
        cloaked != 0)
      continue;
    const LONG_PTR exStyle = GetWindowLongPtrW(above, GWL_EXSTYLE);
    wchar_t cls[64]{};
    GetClassNameW(above, cls, 64);
    const bool isTaskSwitcher =
        (std::wcscmp(cls, L"XamlExplorerHostIslandWindow") == 0 ||
         std::wcscmp(cls, L"MultitaskingViewFrame") == 0 ||
         std::wcscmp(cls, L"TaskListThumbnailWnd") == 0);
    if (!isTaskSwitcher)
    {
      // Skip hidden/system chrome that stays topmost behind borderless fullscreen apps.
      if (std::wcscmp(cls, L"Shell_TrayWnd") == 0 ||
          std::wcscmp(cls, L"Shell_SecondaryTrayWnd") == 0 ||
          std::wcscmp(cls, L"Progman") == 0 ||
          std::wcscmp(cls, L"WorkerW") == 0 ||
          std::wcscmp(cls, L"Windows.UI.Core.CoreWindow") == 0)
        continue;
      if (exStyle & WS_EX_TOOLWINDOW)
        continue;
      if ((exStyle & WS_EX_TRANSPARENT) && (exStyle & WS_EX_LAYERED))
        continue;
    }
    RECT aboveRect{};
    if (!GetWindowRect(above, &aboveRect))
      continue;
    RECT overlap{};
    if (IntersectRect(&overlap, &aboveRect, &screen.rcMonitor) != FALSE &&
        (overlap.right - overlap.left) >= 2 && (overlap.bottom - overlap.top) >= 2)
    {
      if (whyBlocked)
        *whyBlocked = "covered by window (" + NarrowAscii(cls) + ")";
      return false;
    }
  }

  return true;
}

bool CNvDvOutput::NeedsRateChange(double fps) const
{
  if (!m_impl->active || fps <= 0.0 || m_impl->activeFps <= 0.0 ||
      m_impl->activeWidth == 0 || m_impl->activeHeight == 0)
    return false;
  // Pure in-memory lookup (never call QueryDisplayConfig on the per-frame render hot path!).
  const HdmiVicFormat* fmt = BestFormatForStream(m_impl->activeWidth, m_impl->activeHeight, fps);
  if (!fmt)
    return false;
  unsigned num = fmt->numerator;
  unsigned den = fmt->denominator;
  if (std::abs(static_cast<double>(num) / den - fmt->rrx1k / 1000.0) >= 0.01)
  {
    num = fmt->rrx1k;
    den = 1000;
  }
  const double wantedRefresh = static_cast<double>(num) / den;
  return std::abs(wantedRefresh / m_impl->activeFps - 1.0) >= 0.002;
}

PreEnterFixedRefreshStatus CNvDvOutput::EnsureFixedRefreshBeforeEnter()
{
  const std::wstring gdiName = DisplayName();
  if (gdiName.empty())
    return PreEnterFixedRefreshStatus::READY;
  const auto targetOpt = FindTarget(gdiName);
  if (!targetOpt || !GetActiveDisplay(*targetOpt).hdmi)
    return PreEnterFixedRefreshStatus::READY;
  WaitForPreEnterColourWorker(false);
  {
    std::lock_guard<std::mutex> lock(gPreEnterHdrLock);
    if (gPreSetFixedRefresh && !IsWindowsHdrOn(*targetOpt))
    {
      m_impl->fixedRefreshProfileApplied = true;
      return PreEnterFixedRefreshStatus::READY;
    }
  }
  const auto preDisplay = OpenDisplay(gdiName, false);
  if (!preDisplay)
    return PreEnterFixedRefreshStatus::READY;

  NV_GET_VRR_INFO vrr{};
  vrr.version = NV_GET_VRR_INFO_VER;
  const bool needsFixedRefresh =
      NvAPI_Disp_GetVRRInfo(*preDisplay, &vrr) == NVAPI_OK && vrr.bIsVRRPossible &&
      (vrr.bIsVRREnabled || vrr.bIsDisplayInVRRMode);
  NvAPI_Unload();

  bool needsVoReinit = false;
  bool turnedHdrOffHere = false;

  // Turn Windows HDR off BEFORE recreating mpv's VO so the recreated D3D11 device and DXGI
  // swapchain start cleanly in SDR (required alongside 8 bpc commit + PowerCycleDisplay for
  // >24.5 Hz TV-led DV when launching from a Windows HDR desktop).
  if (IsWindowsHdrOn(*targetOpt))
  {
    LogMsg(NUVIO_DV_LOG_INFO,
           "Dolby Vision output: turning Windows HDR off before VO reinit so swapchain starts in SDR.");
    if (SetWindowsHdrState(*targetOpt, false))
    {
      {
        std::lock_guard<std::mutex> lock(gPreEnterHdrLock);
        gPreTurnedOffHdrAdapter = targetOpt->adapterId;
        gPreTurnedOffHdrId = targetOpt->id;
        gHasPreTurnedOffHdr = true;
      }
      SaveHdrState(*targetOpt);
      for (unsigned attempt = 0; attempt < 120; ++attempt)
      {
        if (!IsWindowsHdrOn(*targetOpt))
          break;
        Sleep(25);
      }
      Sleep(350);
      turnedHdrOffHere = true;
      needsVoReinit = true;
    }
  }

  if (needsFixedRefresh)
  {
    const FixedRefreshEnsureResult fr = EnsureFixedRefreshProfileForDv();
    if (fr == FixedRefreshEnsureResult::CREATED_NUVIO_PROFILE)
    {
      m_impl->lastEnterFailedDueToVrrAfterProfileCreate = true;
      needsVoReinit = true;
    }
    else if (fr == FixedRefreshEnsureResult::ALREADY_NUVIO_PROFILE)
    {
      m_impl->fixedRefreshProfileApplied = true;
    }
  }

  // Commit the 8 bpc RGB colour switch right before VO reinit so the NVIDIA colour settle
  // window overlaps with mpv VO teardown/recreation + WebView2/WGC upgrade instead of
  // running serially afterwards inside Enter().
  if (needsVoReinit && !IsWindowsHdrOn(*targetOpt))
  {
    const auto colDisplay = OpenDisplay(gdiName, false);
    if (colDisplay)
    {
      const auto colour = GetColour(*colDisplay);
      if (colour && (colour->data.bpc != NV_BPC_8 || colour->data.colorFormat != NV_COLOR_FORMAT_RGB))
      {
        NV_COLOR_DATA tunnel = *colour;
        tunnel.data.colorSelectionPolicy = NV_COLOR_SELECTION_POLICY_USER;
        tunnel.data.colorFormat = NV_COLOR_FORMAT_RGB;
        tunnel.data.colorimetry = NV_COLOR_COLORIMETRY_RGB;
        tunnel.data.dynamicRange = NV_DYNAMIC_RANGE_VESA;
        tunnel.data.bpc = NV_BPC_8;
        SaveColour(*colour);
        const NvAPI_Status st = SetColourInCurrentMode(gdiName, *colDisplay, tunnel);
        if (st == NVAPI_OK)
        {
          std::lock_guard<std::mutex> lock(gPreEnterHdrLock);
          gHasPreSwitchedColour = true;
          gPreSwitchedOriginalColour = *colour;
          gPreSwitchedColourDisplayId = *colDisplay;
          gPreSwitchedColourWasNon8Bpc = (colour->data.bpc != NV_BPC_8);
          gPreSwitchedColourCommittedAt = std::chrono::steady_clock::now();
          LogMsg(NUVIO_DV_LOG_INFO,
                 "Dolby Vision output: pre-switched display colour to 8 bpc RGB before VO reinit.");
        }
        else
        {
          DeleteFileW(SavedColourFile().c_str());
          LogMsg(NUVIO_DV_LOG_WARNING,
                 "Dolby Vision output: pre-enter 8 bpc RGB switch failed (" +
                     std::to_string(static_cast<int>(st)) + "); will retry in Enter().");
        }
      }
      else if (colour && turnedHdrOffHere)
      {
        const bool saveDefaultPolicy =
            (colour->data.colorSelectionPolicy != NV_COLOR_SELECTION_POLICY_USER);
        NV_COLOR_DATA tenBpc = *colour;
        tenBpc.data.colorSelectionPolicy = NV_COLOR_SELECTION_POLICY_USER;
        tenBpc.data.colorFormat = NV_COLOR_FORMAT_RGB;
        tenBpc.data.colorimetry = NV_COLOR_COLORIMETRY_RGB;
        tenBpc.data.dynamicRange = NV_DYNAMIC_RANGE_VESA;
        tenBpc.data.bpc = NV_BPC_10;
        NV_COLOR_DATA eightBpc = tenBpc;
        eightBpc.data.bpc = NV_BPC_8;
        if (saveDefaultPolicy)
          SaveColour(*colour);
        const NvAPI_Status st10 = SetColourInCurrentMode(gdiName, *colDisplay, tenBpc);
        if (st10 == NVAPI_OK)
        {
          Sleep(200);
          const NvAPI_Status st8 = SetColourInCurrentMode(gdiName, *colDisplay, eightBpc);
          std::lock_guard<std::mutex> lock(gPreEnterHdrLock);
          if (saveDefaultPolicy)
          {
            gHasPreSwitchedColour = true;
            gPreSwitchedOriginalColour = *colour;
            gPreSwitchedColourDisplayId = *colDisplay;
          }
          if (st8 == NVAPI_OK)
          {
            gPreColourCommittedAfterHdrOff = true;
            gPreSwitchedColourWasNon8Bpc = true;
            gPreSwitchedColourCommittedAt = std::chrono::steady_clock::now();
            LogMsg(NUVIO_DV_LOG_INFO,
                   "Dolby Vision output: pre-pulsed 10 bpc -> 8 bpc RGB before VO reinit.");
          }
        }
        else if (saveDefaultPolicy)
        {
          DeleteFileW(SavedColourFile().c_str());
        }
      }
      NvAPI_Unload();
    }
  }

  if (needsVoReinit)
  {
    LogMsg(NUVIO_DV_LOG_INFO,
           "Dolby Vision output: requesting one-shot VO reinit for SDR/Fixed Refresh swapchain.");
    return PreEnterFixedRefreshStatus::PROFILE_CREATED_NEEDS_VO_REINIT;
  }
  return PreEnterFixedRefreshStatus::READY;
}

bool CNvDvOutput::Enter(unsigned targetWidth,
                        unsigned targetHeight,
                        double fps,
                        const std::function<bool(unsigned, unsigned)>& prepareCarrierSwapChain,
                        const std::function<void()>& presentBlack,
                        const std::function<void()>& restoreSwapChain)
{
  Impl& d = *m_impl;
  d.lastEnterFailedDueToVrrAfterProfileCreate = false;
  d.keepFixedRefreshAcrossLeave = false;
  ClearRefusal();
  const std::wstring gdiName = DisplayName();
  if (gdiName.empty())
  {
    LogRefusal(NUVIO_DV_LOG_WARNING, "no active monitor found for player window.");
    return false;
  }

  const auto targetOpt = FindTarget(gdiName);
  const ActiveDisplay activeDisplay = targetOpt ? GetActiveDisplay(*targetOpt) : ActiveDisplay{};
  if (!targetOpt || !activeDisplay.hdmi)
  {
    LogRefusal(NUVIO_DV_LOG_WARNING, "requires a direct HDMI connection.");
    return false;
  }

  const unsigned modeW = targetWidth ? targetWidth : activeDisplay.width;
  const unsigned modeH = targetHeight ? targetHeight : activeDisplay.height;
  const HdmiVicFormat* format = BestFormatForStream(modeW, modeH, fps);
  if (!format)
  {
    char buf[160];
    std::snprintf(buf, sizeof(buf),
                  "no supported HDMI_VIC mode for %ux%u at %.3f fps (requires 3840x2160 or "
                  "1920x1080 at 23.976/24/25/29.97/50/59.94/60 Hz).",
                  modeW, modeH, fps);
    LogRefusal(NUVIO_DV_LOG_WARNING, buf);
    return false;
  }

  // Wait for any background pre-VO 8 bpc commit to finish before querying or touching NVAPI.
  WaitForPreEnterColourWorker(false);

  // Before touching Windows HDR or display timings, check whether G-SYNC/VRR is active on this
  // display and requires the per-app Fixed Refresh DRS profile. NVIDIA reads VRR_APP_OVERRIDE
  // when the D3D11 device/swapchain is created, so if we just created the profile now, return
  // immediately (zero display switches!) and let player_bridge recreate mpv's VO once.
  const bool winHdrWasOn = IsWindowsHdrOn(*targetOpt);
  {
    const auto preDisplay = OpenDisplay(gdiName, false);
    if (preDisplay)
    {
      NV_GET_VRR_INFO vrr{};
      vrr.version = NV_GET_VRR_INFO_VER;
      const NvAPI_Status vrrSt = NvAPI_Disp_GetVRRInfo(*preDisplay, &vrr);
      const auto preColour = GetColour(*preDisplay);
      {
        char diagBuf[256];
        std::snprintf(
            diagBuf, sizeof(diagBuf),
            "Dolby Vision output: pre-enter %ux%u@%.3fHz winHdr=%d vrr(st=%d pos=%u en=%u act=%u) "
            "colour(ok=%d bpc=%d fmt=%d pol=%d).",
            activeDisplay.width, activeDisplay.height, activeDisplay.refresh, winHdrWasOn ? 1 : 0,
            static_cast<int>(vrrSt), static_cast<unsigned>(vrr.bIsVRRPossible),
            static_cast<unsigned>(vrr.bIsVRREnabled),
            static_cast<unsigned>(vrr.bIsDisplayInVRRMode), preColour ? 1 : 0,
            preColour ? static_cast<int>(preColour->data.bpc) : -1,
            preColour ? static_cast<int>(preColour->data.colorFormat) : -1,
            preColour ? static_cast<int>(preColour->data.colorSelectionPolicy) : -1);
        LogMsg(NUVIO_DV_LOG_INFO, diagBuf);
      }
      const bool needsFixedRefresh =
          vrrSt == NVAPI_OK && vrr.bIsVRRPossible &&
          (vrr.bIsVRREnabled || vrr.bIsDisplayInVRRMode);
      NvAPI_Unload();
      if (needsFixedRefresh)
      {
        const FixedRefreshEnsureResult fr = EnsureFixedRefreshProfileForDv();
        if (fr == FixedRefreshEnsureResult::CREATED_NUVIO_PROFILE)
        {
          d.lastEnterFailedDueToVrrAfterProfileCreate = true;
          LogMsg(NUVIO_DV_LOG_INFO,
                 "Dolby Vision output: created Fixed Refresh profile before mode switch; "
                 "requesting one-shot VO reinit.");
          return false;
        }
        if (fr == FixedRefreshEnsureResult::ALREADY_NUVIO_PROFILE)
        {
          d.fixedRefreshProfileApplied = true;
        }
      }
    }
  }

  // Adopt any Windows HDR and 8 bpc colour state that PrepareBeforeVo() /
  // EnsureFixedRefreshBeforeEnter() applied before VO init so Leave(true) always restores it.
  bool adoptedPreColourSwitch = false;
  bool preColourWasNon8Bpc = false;
  std::chrono::steady_clock::time_point preColourCommittedAt{};
  {
    std::lock_guard<std::mutex> lock(gPreEnterHdrLock);
    if (gPreSetFixedRefresh)
    {
      d.fixedRefreshProfileApplied = true;
      gPreSetFixedRefresh = false;
    }
    if (gHasPreTurnedOffHdr && !d.turnedWindowsHdrOff)
    {
      d.turnedWindowsHdrOff = true;
      d.hdrOffTarget.adapterId = gPreTurnedOffHdrAdapter;
      d.hdrOffTarget.id = gPreTurnedOffHdrId;
      gHasPreTurnedOffHdr = false;
    }
    if (gHasPreSwitchedColour && !d.originalColour)
    {
      d.originalColour = gPreSwitchedOriginalColour;
      d.colourDisplayId = gPreSwitchedColourDisplayId;
      adoptedPreColourSwitch = true;
      preColourWasNon8Bpc = gPreSwitchedColourWasNon8Bpc;
      preColourCommittedAt = gPreSwitchedColourCommittedAt;
      gHasPreSwitchedColour = false;
      gPreSwitchedColourWasNon8Bpc = false;
    }
    if (gPreColourCommittedAfterHdrOff)
    {
      d.colourCommittedAfterHdrOff = true;
      if (!adoptedPreColourSwitch)
      {
        adoptedPreColourSwitch = true;
        preColourWasNon8Bpc = gPreSwitchedColourWasNon8Bpc;
        preColourCommittedAt = gPreSwitchedColourCommittedAt;
      }
      gPreColourCommittedAfterHdrOff = false;
      gPreSwitchedColourWasNon8Bpc = false;
    }
  }

  // Turn Windows HDR off if currently ON (mode 7 requires an SDR desktop).
  bool turnedWindowsHdrOffHere = false;
  if (winHdrWasOn)
  {
    LogMsg(NUVIO_DV_LOG_INFO, "Dolby Vision output: turning Windows HDR off for DV playback.");
    if (SetWindowsHdrState(*targetOpt, false))
    {
      d.turnedWindowsHdrOff = true;
      d.hdrOffTarget = *targetOpt;
      turnedWindowsHdrOffHere = true;
      SaveHdrState(*targetOpt);
      for (unsigned attempt = 0; attempt < 120; ++attempt)
      {
        if (!IsWindowsHdrOn(*targetOpt))
          break;
        Sleep(25);
      }
    }
    else
    {
      LogRefusal(NUVIO_DV_LOG_WARNING, "failed to disable Windows HDR for Dolby Vision output.");
      return false;
    }
  }

  const auto displayIdOpt = OpenDisplay(gdiName);
  if (!displayIdOpt)
  {
    LogRefusal(NUVIO_DV_LOG_WARNING, "display does not advertise TV-led Dolby Vision via NVIDIA.");
    Leave(true, {}, {});
    return false;
  }
  d.initialized = true;
  d.displayId = *displayIdOpt;
  d.target = *targetOpt;

  std::optional<NV_HDR_COLOR_DATA> hdr;
  std::optional<NV_TIMING> timing;
  bool hdrReady = false;
  bool retainedReplay = false;
  for (unsigned attempt = 0; attempt < 100; ++attempt)
  {
    hdr = GetHdr(d.displayId);
    timing = GetTiming(d.displayId, NV_TIMING_OVERRIDE_CURRENT);
    if (hdr && timing)
    {
      const ActiveDisplay cur = GetActiveDisplay(d.target);
      retainedReplay = hdr->hdrMode == NV_HDR_MODE_DOLBY_VISION && ReportedSdr(d.displayId) &&
                       cur.format && IsMovieTiming(*timing, *cur.format) &&
                       (timing->etc.status & 0xffff) != DOLBY_VISION_TIMING_STATUS;
      if ((hdr->hdrMode == NV_HDR_MODE_OFF || retainedReplay) && !IsWindowsHdrOn(d.target))
      {
        hdrReady = true;
        break;
      }
    }
    Sleep(25);
  }
  if (!hdrReady || !hdr)
  {
    LogRefusal(NUVIO_DV_LOG_WARNING,
               "requires an SDR desktop with Windows HDR off (NVAPI mode " +
                   std::to_string(hdr ? static_cast<int>(hdr->hdrMode) : -1) + ").");
    Leave(true, {}, {});
    return false;
  }

  d.originalHdr = *hdr;
  if (retainedReplay)
    d.originalHdr.hdrMode = NV_HDR_MODE_OFF;

  // Give Windows/DWM and the NVIDIA HDMI link a brief moment to settle the HDR -> SDR
  // desktop modeset (10/12 bpc -> 8 bpc) before querying colour or applying HDMI_VIC 0.
  if (turnedWindowsHdrOffHere)
    Sleep(500);

  // If EnsureFixedRefreshBeforeEnter() already committed 8 bpc RGB before VO reinit, verify
  // the link is still 8 bpc RGB and credit the VO reinit elapsed time against the settle wait.
  if (adoptedPreColourSwitch)
  {
    const auto curColour = GetColour(d.displayId);
    const bool still8BitRgb = curColour && curColour->data.bpc == NV_BPC_8 &&
                              curColour->data.colorFormat == NV_COLOR_FORMAT_RGB;
    if (!still8BitRgb)
    {
      LogMsg(NUVIO_DV_LOG_WARNING,
             "Dolby Vision output: display colour changed during VO reinit; re-applying 8 bpc RGB.");
      adoptedPreColourSwitch = false;
      d.originalColour.reset();
      d.colourCommittedAfterHdrOff = false;
    }
    else if (preColourWasNon8Bpc)
    {
      const auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(
                                 std::chrono::steady_clock::now() - preColourCommittedAt)
                                 .count();
      const double targetRate = static_cast<double>(format->numerator) / format->denominator;
      if (targetRate > 24.5)
      {
        const DWORD remainingPre = elapsedMs >= 2000 ? 0u : static_cast<DWORD>(2000 - elapsedMs);
        LogMsg(NUVIO_DV_LOG_INFO,
               "Dolby Vision output: power-cycling display link for >24.5 Hz DV after pre-enter "
               "8 bpc switch (elapsed=" +
                   std::to_string(elapsedMs) + "ms, preDelay=" + std::to_string(remainingPre) +
                   "ms).");
        HWND topLevel = GetAncestor(d.window, GA_ROOT);
        PowerCycleDisplay(topLevel ? topLevel : d.window, d.displayId, d.target, remainingPre);
      }
      else if (elapsedMs < 2500)
      {
        const DWORD remaining = static_cast<DWORD>(2500 - elapsedMs);
        LogMsg(NUVIO_DV_LOG_INFO,
               "Dolby Vision output: waiting " + std::to_string(remaining) +
                   "ms for pre-enter 8 bpc settle (elapsed=" + std::to_string(elapsedMs) + "ms).");
        Sleep(remaining);
      }
      else
      {
        LogMsg(NUVIO_DV_LOG_INFO,
               "Dolby Vision output: pre-enter 8 bpc settle already satisfied (elapsed=" +
                   std::to_string(elapsedMs) + "ms).");
      }
    }
  }

  // Ensure output colour is 8 bpc RGB before applying the HDMI_VIC timing.
  if (!adoptedPreColourSwitch && !d.originalColour)
  {
    const auto colour = GetColour(d.displayId);
    {
      char colBuf[192];
      std::snprintf(colBuf, sizeof(colBuf),
                    "Dolby Vision output: post-HDR-off colour(ok=%d bpc=%d fmt=%d range=%d pol=%d).",
                    colour ? 1 : 0, colour ? static_cast<int>(colour->data.bpc) : -1,
                    colour ? static_cast<int>(colour->data.colorFormat) : -1,
                    colour ? static_cast<int>(colour->data.dynamicRange) : -1,
                    colour ? static_cast<int>(colour->data.colorSelectionPolicy) : -1);
      LogMsg(NUVIO_DV_LOG_INFO, colBuf);
    }
    if (colour && (colour->data.bpc != NV_BPC_8 || colour->data.colorFormat != NV_COLOR_FORMAT_RGB))
    {
      NV_COLOR_DATA tunnel = *colour;
      tunnel.data.colorSelectionPolicy = NV_COLOR_SELECTION_POLICY_USER;
      tunnel.data.colorFormat = NV_COLOR_FORMAT_RGB;
      tunnel.data.colorimetry = NV_COLOR_COLORIMETRY_RGB;
      tunnel.data.dynamicRange = NV_DYNAMIC_RANGE_VESA;
      tunnel.data.bpc = NV_BPC_8;
      SaveColour(*colour);
      const NvAPI_Status st = SetColourInCurrentMode(gdiName, d.displayId, tunnel);
      if (st != NVAPI_OK)
      {
        LogRefusal(NUVIO_DV_LOG_ERROR, "setting 8 bpc RGB output failed (" +
                                           std::to_string(static_cast<int>(st)) + ").");
        DeleteFileW(SavedColourFile().c_str());
        Leave(true, {}, {});
        return false;
      }
      d.originalColour = *colour;
      d.colourDisplayId = d.displayId;
      LogMsg(NUVIO_DV_LOG_INFO, "Dolby Vision output: switched display colour to 8 bpc RGB.");
      const double targetRate = static_cast<double>(format->numerator) / format->denominator;
      if (colour->data.bpc != NV_BPC_8 && targetRate > 24.5)
      {
        // NVIDIA's driver outputs a black screen when transitioning 10/12 bpc -> 8 bpc directly
        // into a > 24.5 Hz (50/59.94/60 Hz) HDMI_VIC DV mode until the display link power-cycles.
        LogMsg(NUVIO_DV_LOG_INFO,
               "Dolby Vision output: power-cycling display link for >24.5 Hz DV after 10/12 bpc -> 8 bpc switch.");
        HWND topLevel = GetAncestor(d.window, GA_ROOT);
        PowerCycleDisplay(topLevel ? topLevel : d.window, d.displayId, d.target);
      }
      else
      {
        Sleep(2500);
      }
    }
    else if (colour && d.turnedWindowsHdrOff && !d.colourCommittedAfterHdrOff)
    {
      // When NVCP SDR is already 8 bpc RGB, turning Windows HDR off transitioned the HDMI link
      // from 10 bpc HDR -> 8 bpc SDR, and calling SetColour(NV_BPC_8) alone is a driver no-op
      // because NVAPI's cached SDR depth is already 8 bpc. Pulse 10 bpc -> 8 bpc to force a
      // genuine NVAPI colour commit (matching the working 10 bpc NVCP path), then wait or
      // power-cycle for >24.5 Hz modes.
      const double targetRate = static_cast<double>(format->numerator) / format->denominator;
      const bool saveDefaultPolicy =
          (colour->data.colorSelectionPolicy != NV_COLOR_SELECTION_POLICY_USER);
      NV_COLOR_DATA tenBpc = *colour;
      tenBpc.data.colorSelectionPolicy = NV_COLOR_SELECTION_POLICY_USER;
      tenBpc.data.colorFormat = NV_COLOR_FORMAT_RGB;
      tenBpc.data.colorimetry = NV_COLOR_COLORIMETRY_RGB;
      tenBpc.data.dynamicRange = NV_DYNAMIC_RANGE_VESA;
      tenBpc.data.bpc = NV_BPC_10;
      NV_COLOR_DATA eightBpc = tenBpc;
      eightBpc.data.bpc = NV_BPC_8;
      if (saveDefaultPolicy)
        SaveColour(*colour);
      const NvAPI_Status st10 = SetColourInCurrentMode(gdiName, d.displayId, tenBpc);
      if (st10 == NVAPI_OK)
      {
        if (saveDefaultPolicy)
        {
          d.originalColour = *colour;
          d.colourDisplayId = d.displayId;
        }
        Sleep(200);
        const NvAPI_Status st8 = SetColourInCurrentMode(gdiName, d.displayId, eightBpc);
        d.colourCommittedAfterHdrOff = true;
        LogMsg(NUVIO_DV_LOG_INFO,
               "Dolby Vision output: pulsed 10 bpc -> 8 bpc RGB after turning Windows HDR off "
               "(st8=" +
                   std::to_string(static_cast<int>(st8)) + ").");
        if (targetRate > 24.5)
        {
          LogMsg(NUVIO_DV_LOG_INFO,
                 "Dolby Vision output: power-cycling display link for >24.5 Hz DV after 10 -> 8 "
                 "bpc pulse.");
          HWND topLevel = GetAncestor(d.window, GA_ROOT);
          PowerCycleDisplay(topLevel ? topLevel : d.window, d.displayId, d.target);
        }
        else
        {
          Sleep(2500);
        }
      }
      else
      {
        if (saveDefaultPolicy)
          DeleteFileW(SavedColourFile().c_str());
        LogMsg(NUVIO_DV_LOG_WARNING,
               "Dolby Vision output: 10 bpc pulse rejected (" +
                   std::to_string(static_cast<int>(st10)) + "); proceeding with 8 bpc RGB.");
      }
    }
  }

  d.hdmiVicTiming = true;
  if (!ApplyHdmiVicTiming(d.displayId, *format))
  {
    LogRefusal(NUVIO_DV_LOG_ERROR, "applying HDMI_VIC 0 timing failed.");
    Leave(true, {}, {});
    return false;
  }

  unsigned numerator = format->numerator;
  unsigned denominator = format->denominator;
  if (std::abs(static_cast<double>(numerator) / denominator - format->rrx1k / 1000.0) >= 0.01)
  {
    numerator = format->rrx1k;
    denominator = 1000;
  }

  d.carrierSwapChain = true;
  if (!prepareCarrierSwapChain || !prepareCarrierSwapChain(format->width, format->height))
  {
    LogRefusal(NUVIO_DV_LOG_ERROR, "preparing 8-bit BGRA carrier swapchain failed.");
    Leave(true, {}, restoreSwapChain);
    return false;
  }

  bool ready = false;
  double refresh = 0.0;
  for (unsigned attempt = 0; attempt < 80 && !ready; ++attempt)
  {
    const ActiveDisplay disp = GetActiveDisplay(d.target);
    refresh = disp.refresh;
    ready = disp.format && std::abs(refresh - static_cast<double>(numerator) / denominator) < 0.01;
    if (!ready)
      Sleep(25);
  }
  if (!ready)
  {
    char buf[128];
    std::snprintf(buf, sizeof(buf), "display timing did not settle (observed %.3f Hz).", refresh);
    LogRefusal(NUVIO_DV_LOG_ERROR, buf);
    Leave(true, {}, restoreSwapChain);
    return false;
  }

  if (!WaitForVrrExit(d.displayId, presentBlack))
  {
    LogRefusal(NUVIO_DV_LOG_ERROR, "G-SYNC VRR kept display out of fixed refresh.");
    Leave(true, {}, restoreSwapChain);
    return false;
  }

  NV_HDR_COLOR_DATA dolbyVision = d.originalHdr;
  dolbyVision.hdrMode = NV_HDR_MODE_DOLBY_VISION;
  dolbyVision.hdrColorFormat = NV_COLOR_FORMAT_RGB;
  dolbyVision.hdrDynamicRange = NV_DYNAMIC_RANGE_VESA;
  dolbyVision.hdrBpc = NV_BPC_8;

  const NvAPI_Status setStatus = SetHdrStatus(d.displayId, dolbyVision);
  const auto observed = GetHdr(d.displayId);
  d.active = true;
  if (setStatus != NVAPI_OK || !observed || observed->hdrMode != NV_HDR_MODE_DOLBY_VISION ||
      observed->hdrColorFormat != NV_COLOR_FORMAT_RGB ||
      observed->hdrDynamicRange != NV_DYNAMIC_RANGE_VESA || observed->hdrBpc != NV_BPC_8)
  {
    char buf[160];
    std::snprintf(buf, sizeof(buf),
                  "NVAPI rejected or did not verify mode 7 (set %d, mode %d).",
                  static_cast<int>(setStatus), observed ? static_cast<int>(observed->hdrMode) : -1);
    LogRefusal(NUVIO_DV_LOG_ERROR, buf);
    Leave(true, presentBlack, restoreSwapChain);
    return false;
  }
  if (!HasHdmiVicTiming(d.displayId, *format))
  {
    LogRefusal(NUVIO_DV_LOG_ERROR, "HDMI_VIC 0 timing disappeared after entering mode 7.");
    Leave(true, presentBlack, restoreSwapChain);
    return false;
  }

  char modeBuf[64];
  std::snprintf(modeBuf, sizeof(modeBuf), "%ux%u %.3f Hz", format->width, format->height,
                static_cast<double>(numerator) / denominator);
  d.mode = modeBuf;
  d.activeWidth = format->width;
  d.activeHeight = format->height;
  d.activeFps = static_cast<double>(numerator) / denominator;
  ClearRefusal();
  LogMsg(NUVIO_DV_LOG_INFO, "Dolby Vision output: entered TV-led DV at " + d.mode + ".");
  return true;
}

void CNvDvOutput::Leave(bool restoreDisplayExtras,
                        const std::function<void()>& presentBlack,
                        const std::function<void()>& restoreSwapChain)
{
  Impl& d = *m_impl;
  if (d.initialized)
  {
    if (d.active)
    {
      if (presentBlack)
        presentBlack();
      const NvAPI_Status off = SetHdrStatus(d.displayId, d.originalHdr);
      if (off != NVAPI_OK)
        LogMsg(NUVIO_DV_LOG_ERROR, "Dolby Vision output: restoring HDR mode failed (" +
                                       std::to_string(static_cast<int>(off)) + ").");
      const auto start = std::chrono::steady_clock::now();
      if (EndDriverDolbyVision(d.displayId))
      {
        const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                            std::chrono::steady_clock::now() - start)
                            .count();
        LogMsg(NUVIO_DV_LOG_INFO,
               "Dolby Vision output: driver ended Dolby Vision state (" + std::to_string(ms) +
                   " ms).");
      }
      d.active = false;
      d.mode.clear();
      d.activeWidth = 0;
      d.activeHeight = 0;
      d.activeFps = 0.0;
    }

    if (d.hdmiVicTiming)
    {
      RevertHdmiVicTiming(d.displayId);
      d.hdmiVicTiming = false;
    }

    NvAPI_Unload();
    d.initialized = false;
  }

  const bool handoffToNextDv = restoreDisplayExtras && gHandoffPending.load();
  if (d.fixedRefreshProfileApplied)
  {
    if (handoffToNextDv)
    {
      std::lock_guard<std::mutex> lock(gPreEnterHdrLock);
      gPreSetFixedRefresh = true;
      d.fixedRefreshProfileApplied = false;
    }
    else if (restoreDisplayExtras && !d.keepFixedRefreshAcrossLeave)
    {
      SetFixedRefreshProfile(false);
      d.fixedRefreshProfileApplied = false;
    }
  }
  d.keepFixedRefreshAcrossLeave = false;

  if (d.carrierSwapChain)
  {
    d.carrierSwapChain = false;
    if (restoreSwapChain)
      restoreSwapChain();
  }

  if (handoffToNextDv)
  {
    bool transferredAny = false;
    {
      std::lock_guard<std::mutex> lock(gPreEnterHdrLock);
      if (d.turnedWindowsHdrOff)
      {
        gPreTurnedOffHdrAdapter = d.hdrOffTarget.adapterId;
        gPreTurnedOffHdrId = d.hdrOffTarget.id;
        gHasPreTurnedOffHdr = true;
        d.turnedWindowsHdrOff = false;
        transferredAny = true;
      }
      if (d.originalColour)
      {
        gPreSwitchedOriginalColour = *d.originalColour;
        gPreSwitchedColourDisplayId = d.colourDisplayId;
        gHasPreSwitchedColour = true;
        // Outgoing DV session was already settled in 8 bpc RGB; avoid forcing a 2 s display
        // power-cycle or settle wait on the incoming session during episode/source handoff.
        gPreSwitchedColourWasNon8Bpc = false;
        gPreSwitchedColourCommittedAt = std::chrono::steady_clock::now();
        d.originalColour.reset();
        transferredAny = true;
      }
      if (d.colourCommittedAfterHdrOff)
      {
        gPreColourCommittedAfterHdrOff = true;
        d.colourCommittedAfterHdrOff = false;
        transferredAny = true;
      }
    }
    if (transferredAny)
    {
      LogMsg(NUVIO_DV_LOG_INFO,
             "Dolby Vision output: handing off display state to next DV session (skipping HDR restore).");
    }
  }
  else if (restoreDisplayExtras)
  {
    if (d.originalColour)
    {
      if (NvAPI_Initialize() == NVAPI_OK)
      {
        RestoreColour(d.colourDisplayId, *d.originalColour);
        NvAPI_Unload();
      }
      d.originalColour.reset();
    }
    if (d.turnedWindowsHdrOff)
    {
      LogMsg(NUVIO_DV_LOG_INFO, "Dolby Vision output: restoring Windows HDR back on.");
      if (RestoreWindowsHdrReliably(d.hdrOffTarget))
      {
        LogMsg(NUVIO_DV_LOG_INFO, "Dolby Vision output: Windows HDR restored.");
        DeleteSavedHdrState();
      }
      else
      {
        LogMsg(NUVIO_DV_LOG_WARNING,
               "Dolby Vision output: Windows HDR did not report active after restore attempt.");
      }
      d.turnedWindowsHdrOff = false;
    }
    d.colourCommittedAfterHdrOff = false;
  }
}

} // namespace NUVIODV
