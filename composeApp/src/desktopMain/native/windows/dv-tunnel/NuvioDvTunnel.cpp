/*
 *  Nuvio HTPC TV-led Dolby Vision tunnel DLL implementation.
 *  Combines dane-9's D3D11 DV tunnel packer (CDvGpuCarrier / DvMappingTables /
 *  DvRpuTransport) with NVAPI TV-led output signaling (CNvDvOutput).
 *
 *  SPDX-License-Identifier: GPL-2.0-or-later
 */
#define NUVIO_DV_TUNNEL_EXPORTS
#include "NuvioDvTunnelApi.h"

#include "DvBlob.h"
#include "DvGpuCarrier.h"
#include "DvMappingTables.h"
#include "DvRpuTransport.h"
#include "DvTunnelStats.h"
#include "NvDvOutput.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <optional>
#include <sstream>
#include <string>
#include <vector>

#include <d3d11_1.h>
#include <dxgi1_2.h>
#include <wrl/client.h>

using Microsoft::WRL::ComPtr;
using namespace DVTUNNEL;
using namespace NUVIODV;

namespace
{

// ITU-R BT.2087 linear BT.709 -> BT.2020 matrix (row-major).
constexpr double kBt709ToBt2020[3][3] = {
    {0.6274038959, 0.3292830384, 0.0433130657},
    {0.0690972894, 0.9195403951, 0.0113623156},
    {0.0163914389, 0.0880133079, 0.8955952532},
};

std::atomic<bool> gEnabled{false};
std::atomic<bool> gHudVisible{true};
std::atomic<bool> gCursorVisible{true};
std::atomic<double> gPlaybackSpeed{1.0};
std::atomic<bool> gPrefer60Hz{false};
std::atomic<bool> gActive{false};
std::atomic<bool> gCandidate{false};
std::atomic<bool> gEntering{false};
std::atomic<bool> gVoReinitRequested{false};
std::atomic<uint64_t> gVoReinitAttemptedStreamGen{UINT64_MAX};
std::atomic<uint32_t> gEnterGeneration{0};
std::atomic<uint64_t> gStreamGeneration{0};
std::atomic<double> gActiveFps{0.0};
std::mutex gCandidateCbMutex;
nuvio_dv_candidate_fn gCandidateCb{nullptr};

void NotifyCandidateStateChanged()
{
  nuvio_dv_candidate_fn cb = nullptr;
  {
    std::lock_guard<std::mutex> lock(gCandidateCbMutex);
    cb = gCandidateCb;
  }
  if (cb)
    cb();
}

struct SharedHudDesc
{
  HANDLE sourceHandle{nullptr};
  // For NT shared handles, a process-local DuplicateHandle owned via shared_ptr so
  // render_frame snapshots stay valid even if the producer resizes or closes its handle.
  std::shared_ptr<void> ownedHandle;
  bool isNtHandle{false};
  unsigned width{0};
  unsigned height{0};
  bool visible{false};
  uint64_t generation{0};

  HANDLE EffectiveHandle() const
  {
    return isNtHandle ? static_cast<HANDLE>(ownedHandle.get()) : sourceHandle;
  }
};

std::mutex gSharedHudMutex;
SharedHudDesc gSharedHud;

struct LiveStatus
{
  bool supported{false};
  bool active{false};
  std::string mode;
  std::string profile;
  std::string cmVersion;
  std::string master;
  std::string activeArea;
  bool felUsed{false};
};

std::mutex gStatusMutex;
LiveStatus gLiveStatus;

// On-demand pause-frame SDR capture handshake (requested from Kotlin/bridge worker thread,
// fulfilled on mpv's VO render thread inside nuvio_dv_session_render_frame before HUD blend).
std::mutex gCaptureMutex;
std::condition_variable gCaptureCv;
std::atomic<bool> gCapturePending{false};
uint64_t gCaptureReqGen{0};
uint64_t gCaptureCompletedGen{0};
unsigned gCaptureMaxSide{1280};
bool gCaptureResultOk{false};
unsigned gCaptureW{0};
unsigned gCaptureH{0};
std::vector<std::uint8_t> gCaptureRgba;

void CancelPendingFrameCapture()
{
  std::lock_guard<std::mutex> lock(gCaptureMutex);
  if (gCapturePending.exchange(false) || gCaptureCompletedGen != gCaptureReqGen)
  {
    gCaptureResultOk = false;
    gCaptureW = gCaptureH = 0;
    gCaptureRgba.clear();
    gCaptureCompletedGen = gCaptureReqGen;
    gCaptureCv.notify_all();
  }
}

std::string JsonEscape(const std::string& s)
{
  std::string out;
  out.reserve(s.size() + 8);
  for (unsigned char c : s)
  {
    switch (c)
    {
      case '"':
        out += "\\\"";
        break;
      case '\\':
        out += "\\\\";
        break;
      case '\n':
        out += "\\n";
        break;
      case '\r':
        out += "\\r";
        break;
      case '\t':
        out += "\\t";
        break;
      default:
        if (c >= 0x20)
          out.push_back(static_cast<char>(c));
        break;
    }
  }
  return out;
}

DvRect FitPicture(unsigned width, unsigned height, unsigned canvasWidth, unsigned canvasHeight)
{
  unsigned w = canvasWidth;
  unsigned h = canvasHeight;
  if (std::uint64_t{width} * canvasHeight >= std::uint64_t{height} * canvasWidth)
    h = std::min(canvasHeight,
                 static_cast<unsigned>(
                     std::lround(static_cast<double>(height) * canvasWidth / width / 2.0)) *
                     2);
  else
    w = std::min(canvasWidth,
                 static_cast<unsigned>(
                     std::lround(static_cast<double>(width) * canvasHeight / height / 2.0)) *
                     2);
  const unsigned left = ((canvasWidth - w) / 2) & ~1u;
  const unsigned top = ((canvasHeight - h) / 2) & ~1u;
  return {left, top, left + w, top + h};
}

// Infers (profile, compatibilityId) when the caller did not supply container dvcC/dvvC.
void InferProfileFromBlob(const void* blobData,
                          std::size_t blobSize,
                          bool hasEl,
                          int& profile,
                          int& compatId)
{
  if (profile > 0)
    return;
  const CDvBlob blob(blobData, blobSize);
  const auto header = blob.Header();
  const auto colour = blob.Color();
  if (!header || !colour)
    return;

  if (colour->signal_color_space == 2)
  {
    profile = 5;
    compatId = 0;
  }
  else if (!header->disable_residual_flag || hasEl)
  {
    profile = 7;
    compatId = 6;
  }
  else
  {
    // Default single-layer YCbCr DV stream -> Profile 8.1 (HDR10-compatible).
    profile = 8;
    compatId = 1;
  }
}

void StatsLogBridge(DvLogLevel level, const std::string& line)
{
  int mapped = NUVIO_DV_LOG_INFO;
  switch (level)
  {
    case DvLogLevel::DEBUG:
      mapped = NUVIO_DV_LOG_DEBUG;
      break;
    case DvLogLevel::INFO:
      mapped = NUVIO_DV_LOG_INFO;
      break;
    case DvLogLevel::WARNING:
      mapped = NUVIO_DV_LOG_WARNING;
      break;
  }
  CNvDvOutput::Log(mapped, line);
}

// Ensures a decoded D3D11VA P010 texture has D3D11_BIND_SHADER_RESOURCE; if the
// decoder texture lacks it, copies the requested slice into a cached 1-slice P010 SRV texture.
struct SrvCopyCache
{
  ComPtr<ID3D11Texture2D> tex;
  unsigned width{0};
  unsigned height{0};

  DvPicture Resolve(ID3D11Device* device,
                    ID3D11DeviceContext* ctx,
                    ID3D11Texture2D* src,
                    unsigned slice,
                    unsigned picW,
                    unsigned picH)
  {
    if (!src || !device || !ctx)
      return {};
    D3D11_TEXTURE2D_DESC desc{};
    src->GetDesc(&desc);
    if (desc.Format != DXGI_FORMAT_P010 || desc.Width < picW || desc.Height < picH)
      return {};
    if (desc.BindFlags & D3D11_BIND_SHADER_RESOURCE)
      return DvPicture{src, slice, picW, picH};

    const unsigned alignedW = (picW + 1u) & ~1u;
    const unsigned alignedH = (picH + 1u) & ~1u;
    if (!tex || width != alignedW || height != alignedH)
    {
      tex.Reset();
      D3D11_TEXTURE2D_DESC dstDesc{};
      dstDesc.Width = alignedW;
      dstDesc.Height = alignedH;
      dstDesc.MipLevels = 1;
      dstDesc.ArraySize = 1;
      dstDesc.Format = DXGI_FORMAT_P010;
      dstDesc.SampleDesc.Count = 1;
      dstDesc.Usage = D3D11_USAGE_DEFAULT;
      dstDesc.BindFlags = D3D11_BIND_SHADER_RESOURCE;
      if (FAILED(device->CreateTexture2D(&dstDesc, nullptr, &tex)))
        return {};
      width = alignedW;
      height = alignedH;
    }
    const D3D11_BOX box{0, 0, 0, alignedW, alignedH, 1};
    ctx->CopySubresourceRegion(tex.Get(), 0, 0, 0, 0, src, slice, &box);
    return DvPicture{tex.Get(), 0, picW, picH};
  }

  void Reset()
  {
    tex.Reset();
    width = height = 0;
  }
};

} // namespace

struct NuvioDvSession
{
  ComPtr<ID3D11Device> device;
  ComPtr<ID3D11DeviceContext> immediate;
  ComPtr<IDXGISwapChain> swapchain;
  HWND hwnd{};

  CDvGpuCarrier carrier;
  CNvDvOutput output;
  CDvTunnelStats stats{StatsLogBridge};

  SrvCopyCache blCopy;
  SrvCopyCache elCopy;
  ComPtr<ID3D11Texture2D> carrierFrame;
  ComPtr<ID3D11Texture2D> carrierScratch;
  unsigned carrierW{0};
  unsigned carrierH{0};

  // Opened shared WebView2 HUD texture (on mpv's D3D11 device).
  ComPtr<ID3D11Texture2D> openedHudTex;
  ComPtr<IDXGIKeyedMutex> openedHudMutex;
  HANDLE openedHudHandle{nullptr};
  uint64_t openedHudGen{0};

  DvMapping mapping{};
  DvTables tables{};
  DvReshapeLut lut{};
  std::vector<DvPacket> packets;
  std::vector<std::uint8_t> previousMetadata;
  unsigned metadataId{0};
  DvCmv40Policy cmv40{};
  CDvSceneTracker scene;
  bool carrierInitAttempted{false};
  bool carrierReady{false};
  bool enterFailedForStream{false};
  bool loggedCmv40{false};
  bool candidateValidated{false};
  uint64_t streamGeneration{0};
  std::string lastWaitReason;
  std::chrono::steady_clock::time_point resumeClearSince{};

  std::optional<DvGuiTransform> lastGuiTransform;
  std::optional<DvCaptureTransform> lastCaptureTransform;
  DvRect lastPicture{};
  std::size_t lastPacketCount{0};
  UINT savedMaxFrameLatency{0};
  bool lowLatencyApplied{false};

  void ApplyLowFrameLatency()
  {
    if (lowLatencyApplied || !device)
      return;
    ComPtr<IDXGIDevice1> dxgiDev;
    if (SUCCEEDED(device.As(&dxgiDev)) && dxgiDev)
    {
      UINT prev = 0;
      if (SUCCEEDED(dxgiDev->GetMaximumFrameLatency(&prev)))
        savedMaxFrameLatency = prev;
      if (SUCCEEDED(dxgiDev->SetMaximumFrameLatency(1)))
        lowLatencyApplied = true;
    }
  }

  void RestoreFrameLatency()
  {
    if (!lowLatencyApplied || !device)
      return;
    ComPtr<IDXGIDevice1> dxgiDev;
    if (SUCCEEDED(device.As(&dxgiDev)) && dxgiDev)
    {
      dxgiDev->SetMaximumFrameLatency(savedMaxFrameLatency > 0 ? savedMaxFrameLatency : 3);
    }
    lowLatencyApplied = false;
  }

  // Cached last packed frame identity so paused HUD/subtitle redraws reuse carrierFrame
  // without re-running P010 copies, mapping tables, or FEL/reshape GPU packing.
  bool hasPackedCarrier{false};
  ID3D11Texture2D* lastBlTex{nullptr};
  unsigned lastBlSlice{0};
  double lastPts{0.0};
  unsigned lastWidth{0};
  unsigned lastHeight{0};
  bool lastWholeCanvas{false};

  // Per-5-second perf telemetry for diagnosing any DV frame-pacing stalls.
  struct PerfWindow
  {
    std::chrono::steady_clock::time_point windowStart{};
    std::chrono::steady_clock::time_point lastFrameEnd{};
    unsigned frames{0};
    unsigned reusedFrames{0};
    unsigned osdFrames{0};
    unsigned hudFrames{0};
    unsigned hudLockMisses{0};
    double sumResolveMs{0.0};
    double sumPrepMs{0.0};
    double sumPackMs{0.0};
    double sumGuiMs{0.0};
    double sumTotalMs{0.0};
    double maxTotalMs{0.0};
    double sumGapMs{0.0};
    double maxGapMs{0.0};
    unsigned gapSamples{0};

    void Reset()
    {
      windowStart = {};
      lastFrameEnd = {};
      frames = reusedFrames = osdFrames = hudFrames = hudLockMisses = gapSamples = 0;
      sumResolveMs = sumPrepMs = sumPackMs = sumGuiMs = sumTotalMs = maxTotalMs = 0.0;
      sumGapMs = maxGapMs = 0.0;
    }
  } perf;

  void InvalidatePackedCarrier()
  {
    hasPackedCarrier = false;
    lastBlTex = nullptr;
    lastBlSlice = 0;
    lastPts = 0.0;
    lastWidth = 0;
    lastHeight = 0;
    lastWholeCanvas = false;
    lastPicture = {};
    lastCaptureTransform.reset();
  }

  bool EnsureCarrierTexture(unsigned w, unsigned h)
  {
    if (carrierFrame && carrierW == w && carrierH == h)
      return true;
    InvalidatePackedCarrier();
    carrierFrame.Reset();
    carrierScratch.Reset();
    D3D11_TEXTURE2D_DESC desc{};
    desc.Width = w;
    desc.Height = h;
    desc.MipLevels = 1;
    desc.ArraySize = 1;
    desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    desc.SampleDesc.Count = 1;
    desc.Usage = D3D11_USAGE_DEFAULT;
    desc.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
    if (FAILED(device->CreateTexture2D(&desc, nullptr, &carrierFrame)))
      return false;
    carrierW = w;
    carrierH = h;
    return true;
  }

  bool EnsureCarrierScratch(unsigned w, unsigned h)
  {
    if (carrierScratch && carrierW == w && carrierH == h)
      return true;
    carrierScratch.Reset();
    D3D11_TEXTURE2D_DESC desc{};
    desc.Width = w;
    desc.Height = h;
    desc.MipLevels = 1;
    desc.ArraySize = 1;
    desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    desc.SampleDesc.Count = 1;
    desc.Usage = D3D11_USAGE_DEFAULT;
    desc.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
    return SUCCEEDED(device->CreateTexture2D(&desc, nullptr, &carrierScratch));
  }

  void ReleaseOpenedHud()
  {
    openedHudMutex.Reset();
    openedHudTex.Reset();
    openedHudHandle = nullptr;
    openedHudGen = 0;
  }

  ID3D11Texture2D* ResolveSharedHud(const SharedHudDesc& desc)
  {
    HANDLE effectiveHandle = desc.EffectiveHandle();
    if (!effectiveHandle || !desc.visible || !device)
      return nullptr;
    if (openedHudTex && openedHudHandle == effectiveHandle && openedHudGen == desc.generation)
      return openedHudTex.Get();

    ReleaseOpenedHud();
    HRESULT hr = E_FAIL;
    if (desc.isNtHandle)
    {
      ComPtr<ID3D11Device1> dev1;
      if (SUCCEEDED(device.As(&dev1)) && dev1)
        hr = dev1->OpenSharedResource1(effectiveHandle, IID_PPV_ARGS(&openedHudTex));
    }
    else
    {
      hr = device->OpenSharedResource(effectiveHandle, IID_PPV_ARGS(&openedHudTex));
    }
    if (FAILED(hr) || !openedHudTex)
    {
      char buf[128];
      std::snprintf(buf, sizeof(buf),
                    "Dolby Vision tunnel: OpenSharedResource for HUD texture failed (0x%08lx).",
                    static_cast<unsigned long>(hr));
      CNvDvOutput::Log(NUVIO_DV_LOG_WARNING, buf);
      ReleaseOpenedHud();
      return nullptr;
    }
    openedHudTex.As(&openedHudMutex);
    openedHudHandle = effectiveHandle;
    openedHudGen = desc.generation;
    return openedHudTex.Get();
  }

  void PresentBlack()
  {
    if (!swapchain || !device || !immediate)
      return;
    ComPtr<ID3D11Texture2D> backBuffer;
    if (FAILED(swapchain->GetBuffer(0, IID_PPV_ARGS(&backBuffer))) || !backBuffer)
      return;
    ComPtr<ID3D11RenderTargetView> rtv;
    if (FAILED(device->CreateRenderTargetView(backBuffer.Get(), nullptr, &rtv)) || !rtv)
      return;
    constexpr float black[4] = {0.0f, 0.0f, 0.0f, 1.0f};
    immediate->ClearRenderTargetView(rtv.Get(), black);
    swapchain->Present(0, 0);
  }

  void ClearLiveStatus()
  {
    gActive.store(false);
    gCandidate.store(false);
    gActiveFps.store(0.0);
    std::lock_guard<std::mutex> lock(gStatusMutex);
    gLiveStatus.active = false;
    gLiveStatus.mode.clear();
    gLiveStatus.profile.clear();
    gLiveStatus.cmVersion.clear();
    gLiveStatus.master.clear();
    gLiveStatus.activeArea.clear();
    gLiveStatus.felUsed = false;
  }

  bool EnsureCarrierInitialized()
  {
    if (!device)
      return false;
    if (carrierInitAttempted)
      return carrierReady;
    carrierInitAttempted = true;
    HRESULT hr = S_OK;
    std::string message;
    carrierReady = carrier.Initialize(device.Get(), hr, message);
    if (!carrierReady)
    {
      char buf[256];
      std::snprintf(buf, sizeof(buf),
                    "Dolby Vision tunnel: D3D11 carrier init failed (0x%08lx): %s",
                    static_cast<unsigned long>(hr), message.c_str());
      CNvDvOutput::Log(NUVIO_DV_LOG_WARNING, buf);
    }
    else
    {
      if (carrier.ComposerAvailable())
        CNvDvOutput::Log(NUVIO_DV_LOG_INFO,
                         "Dolby Vision tunnel: D3D11 compute packing + FEL composer initialized.");
      else
        CNvDvOutput::Log(NUVIO_DV_LOG_WARNING,
                         "Dolby Vision tunnel: packing initialized (FEL composer unavailable: " +
                             carrier.ComposerStatus() + ").");
    }
    return carrierReady;
  }
};

extern "C" {

NUVIO_DV_API int nuvio_dv_api_version(void) { return NUVIO_DV_API_VERSION; }

NUVIO_DV_API void nuvio_dv_set_log_callback(nuvio_dv_log_fn cb)
{
  if (cb)
  {
    CNvDvOutput::SetLogCallback([cb](int level, const std::string& msg) { cb(level, msg.c_str()); });
  }
  else
  {
    CNvDvOutput::SetLogCallback({});
  }
}

NUVIO_DV_API void nuvio_dv_set_candidate_callback(nuvio_dv_candidate_fn cb)
{
  std::lock_guard<std::mutex> lock(gCandidateCbMutex);
  gCandidateCb = cb;
}

NUVIO_DV_API void nuvio_dv_set_enabled(int enabled)
{
  gEnabled.store(enabled != 0);
  if (enabled == 0)
  {
    gVoReinitRequested.store(false);
    gVoReinitAttemptedStreamGen.store(UINT64_MAX);
    CNvDvOutput::RestorePendingPreEnterHdr();
  }
}

NUVIO_DV_API int nuvio_dv_is_enabled(void)
{
  return gEnabled.load() ? 1 : 0;
}

NUVIO_DV_API void nuvio_dv_set_hud_visible(int visible)
{
  gHudVisible.store(visible != 0);
}

NUVIO_DV_API void nuvio_dv_set_cursor_visible(int visible)
{
  gCursorVisible.store(visible != 0);
}

NUVIO_DV_API void nuvio_dv_set_hud_shared_texture(HANDLE shared_handle,
                                                  int is_nt_handle,
                                                  unsigned width,
                                                  unsigned height,
                                                  int visible)
{
  std::lock_guard<std::mutex> lock(gSharedHudMutex);
  const bool nt = (is_nt_handle != 0);
  const bool handleChanged = (gSharedHud.sourceHandle != shared_handle) ||
                             (gSharedHud.isNtHandle != nt) ||
                             (gSharedHud.width != width) ||
                             (gSharedHud.height != height);
  if (handleChanged)
  {
    gSharedHud.ownedHandle.reset();
    if (shared_handle && nt)
    {
      HANDLE dup = nullptr;
      if (DuplicateHandle(GetCurrentProcess(), shared_handle, GetCurrentProcess(), &dup, 0, FALSE,
                          DUPLICATE_SAME_ACCESS) &&
          dup)
      {
        gSharedHud.ownedHandle =
            std::shared_ptr<void>(dup, [](void* h) {
              if (h)
                CloseHandle(static_cast<HANDLE>(h));
            });
      }
    }
    ++gSharedHud.generation;
  }
  gSharedHud.sourceHandle = shared_handle;
  gSharedHud.isNtHandle = nt;
  gSharedHud.width = width;
  gSharedHud.height = height;
  gSharedHud.visible = (visible != 0);
}

NUVIO_DV_API void nuvio_dv_set_playback_speed(double speed)
{
  if (std::isfinite(speed) && speed >= 0.25 && speed <= 4.0)
    gPlaybackSpeed.store(speed);
  else
    gPlaybackSpeed.store(1.0);
}

NUVIO_DV_API void nuvio_dv_set_prefer_60hz(int prefer_60hz)
{
  gPrefer60Hz.store(prefer_60hz != 0);
}

NUVIO_DV_API void nuvio_dv_notify_source_replaced(void)
{
  gCandidate.store(false);
  gVoReinitRequested.store(false);
  gStreamGeneration.fetch_add(1);
}

NUVIO_DV_API void nuvio_dv_set_fixed_refresh_profile(int enable)
{
  CNvDvOutput::SetFixedRefreshProfile(enable != 0);
}

NUVIO_DV_API int nuvio_dv_prepare_before_vo(HWND hwnd)
{
  if (!gEnabled.load())
    return 0;
  return CNvDvOutput::PrepareBeforeVo(hwnd) ? 1 : 0;
}

NUVIO_DV_API void nuvio_dv_set_handoff_pending(int pending)
{
  CNvDvOutput::SetHandoffPending(pending != 0);
}

NUVIO_DV_API int nuvio_dv_is_handoff_pending(void)
{
  return CNvDvOutput::IsHandoffPending() ? 1 : 0;
}

NUVIO_DV_API void nuvio_dv_restore_pending_pre_enter(void)
{
  CNvDvOutput::RestorePendingPreEnterHdr();
}

NUVIO_DV_API void nuvio_dv_cleanup_leftover(HWND hwnd)
{
  CNvDvOutput::RemoveLeftoverOutput(hwnd);
}

NUVIO_DV_API int nuvio_dv_is_display_supported(HWND hwnd)
{
  const bool sup = CNvDvOutput::IsSupportedDisplay(hwnd);
  {
    std::lock_guard<std::mutex> lock(gStatusMutex);
    gLiveStatus.supported = sup;
  }
  return sup ? 1 : 0;
}

NUVIO_DV_API int nuvio_dv_is_active(void) { return gActive.load() ? 1 : 0; }
NUVIO_DV_API int nuvio_dv_is_candidate(void) { return gCandidate.load() ? 1 : 0; }
NUVIO_DV_API int nuvio_dv_is_entering(void) { return gEntering.load() ? 1 : 0; }
NUVIO_DV_API int nuvio_dv_is_vo_reinit_pending(void) { return gVoReinitRequested.load() ? 1 : 0; }
NUVIO_DV_API int nuvio_dv_consume_vo_reinit_request(void)
{
  return gVoReinitRequested.exchange(false) ? 1 : 0;
}
NUVIO_DV_API uint32_t nuvio_dv_enter_generation(void) { return gEnterGeneration.load(); }
NUVIO_DV_API double nuvio_dv_active_fps(void) { return gActiveFps.load(); }

NUVIO_DV_API void nuvio_dv_get_status_json(char *buf, size_t buf_size)
{
  if (!buf || buf_size == 0)
    return;
  LiveStatus st;
  {
    std::lock_guard<std::mutex> lock(gStatusMutex);
    st = gLiveStatus;
  }
  const std::string refusal = CNvDvOutput::LastRefusal();
  std::ostringstream oss;
  oss << "{"
      << "\"supported\":" << (st.supported ? "true" : "false") << ","
      << "\"active\":" << (st.active ? "true" : "false") << ","
      << "\"candidate\":" << (gCandidate.load() ? "true" : "false") << ","
      << "\"mode\":\"" << JsonEscape(st.mode) << "\","
      << "\"profile\":\"" << JsonEscape(st.profile) << "\","
      << "\"cmVersion\":\"" << JsonEscape(st.cmVersion) << "\","
      << "\"master\":\"" << JsonEscape(st.master) << "\","
      << "\"activeArea\":\"" << JsonEscape(st.activeArea) << "\","
      << "\"felUsed\":" << (st.felUsed ? "true" : "false") << ","
      << "\"lastRefusal\":\"" << JsonEscape(refusal) << "\""
      << "}";
  const std::string json = oss.str();
  const size_t copyLen = std::min(json.size(), buf_size - 1);
  std::memcpy(buf, json.data(), copyLen);
  buf[copyLen] = '\0';
}

NUVIO_DV_API NuvioDvSession *nuvio_dv_session_create(ID3D11Device *device,
                                                     IDXGISwapChain *swapchain,
                                                     HWND hwnd)
{
  if (!device || !swapchain)
    return nullptr;
  auto* s = new NuvioDvSession();
  s->device = device;
  device->GetImmediateContext(&s->immediate);
  s->swapchain = swapchain;
  s->hwnd = hwnd;
  s->output.SetWindow(hwnd);
  return s;
}

NUVIO_DV_API void nuvio_dv_session_set_swapchain(NuvioDvSession *session,
                                                 IDXGISwapChain *swapchain)
{
  if (!session)
    return;
  session->swapchain = swapchain;
}

NUVIO_DV_API int nuvio_dv_session_render_frame(NuvioDvSession *s,
                                               const NuvioDvFrameInput *f,
                                               nuvio_dv_prepare_swapchain_fn prepare_cb,
                                               void *prepare_user_data)
{
  if (!s || !f || !s->swapchain)
    return NUVIO_DV_FALLBACK;

  // Reset per-stream latches when player_bridge replaces the live source (e.g. episode change
  // or source switch) so a prior enter failure or stale metadata does not carry over.
  const uint64_t curStreamGen = gStreamGeneration.load();
  if (s->streamGeneration != curStreamGen)
  {
    s->streamGeneration = curStreamGen;
    s->enterFailedForStream = false;
    s->candidateValidated = false;
    s->lastWaitReason.clear();
    s->previousMetadata.clear();
    s->metadataId = 0;
    s->scene = {};
    s->InvalidatePackedCarrier();
  }

  // Quick check: globally enabled and valid DV raw metadata + D3D11 BL texture?
  if (!gEnabled.load() || !f->bl_tex || !f->dovi_raw || f->dovi_raw_size == 0 ||
      f->width < 2 || f->height < 2)
  {
    if (s->output.IsActive() || s->output.UsesCarrierSwapChain())
    {
      s->output.Leave(
          true,
          [s] { s->PresentBlack(); },
          [prepare_cb, prepare_user_data]
          {
            if (prepare_cb)
              prepare_cb(prepare_user_data, 0, 0, 0);
          });
      s->output.SetSuspended(false);
      s->RestoreFrameLatency();
      s->InvalidatePackedCarrier();
      s->perf.Reset();
      s->ClearLiveStatus();
      CancelPendingFrameCapture();
    }
    if (CNvDvOutput::HasPendingPreEnterState())
    {
      CNvDvOutput::Log(NUVIO_DV_LOG_INFO,
                       "Dolby Vision output: non-DV frame received after pre-VO prepare; restoring display state.");
      CNvDvOutput::RestorePendingPreEnterHdr();
    }
    if (gCandidate.exchange(false))
      NotifyCandidateStateChanged();
    s->enterFailedForStream = false;
    return NUVIO_DV_FALLBACK;
  }

  if (s->enterFailedForStream)
  {
    if (gCandidate.exchange(false))
      NotifyCandidateStateChanged();
    return NUVIO_DV_FALLBACK;
  }

  SharedHudDesc hudDesc;
  {
    std::lock_guard<std::mutex> lock(gSharedHudMutex);
    hudDesc = gSharedHud;
  }
  const bool hudCompositeActive = (hudDesc.EffectiveHandle() != nullptr);
  if (!hudCompositeActive && s->openedHudTex)
    s->ReleaseOpenedHud();

  // If we already confirmed this stream is a valid DV candidate and HUD is blocking DV
  // (only when in-tunnel HUD compositing is NOT active), skip repeated ClassifyMetadata work.
  const bool hudVisible = gHudVisible.load();
  const bool hudBlocksDv = hudVisible && !hudCompositeActive;
  int profile = f->dv_profile;
  int compatId = f->dv_compat_id;
  if (!s->candidateValidated || !hudBlocksDv)
  {
    InferProfileFromBlob(f->dovi_raw, f->dovi_raw_size, f->el_tex != nullptr, profile, compatId);
    if (ClassifyMetadata(f->dovi_raw, f->dovi_raw_size, profile, compatId) != DvVerdict::ACCEPTED)
    {
      s->stats.Skip(DvSkip::UNSUPPORTED_PROFILE);
      if (CNvDvOutput::HasPendingPreEnterState())
      {
        CNvDvOutput::Log(NUVIO_DV_LOG_INFO,
                         "Dolby Vision output: unsupported DV profile after pre-VO prepare; restoring display state.");
        CNvDvOutput::RestorePendingPreEnterHdr();
      }
      return NUVIO_DV_FALLBACK;
    }
    s->candidateValidated = true;
  }

  // If this stream is fullscreen and needs a newly-created NVIDIA Fixed Refresh DRS profile,
  // create it and request the one-shot VO reinit BEFORE setting gCandidate or upgrading
  // WebView2/WGC so the new VO starts cleanly with zero HUD/DesktopWindowTarget churn.
  if (!s->output.IsActive() && !s->output.IsSuspended() &&
      gVoReinitAttemptedStreamGen.load() != curStreamGen &&
      s->output.IsFullscreenUncovered(nullptr, false))
  {
    if (s->output.EnsureFixedRefreshBeforeEnter() ==
        PreEnterFixedRefreshStatus::PROFILE_CREATED_NEEDS_VO_REINIT)
    {
      s->enterFailedForStream = true;
      gVoReinitAttemptedStreamGen.store(curStreamGen);
      gVoReinitRequested.store(true);
      NotifyCandidateStateChanged();
      return NUVIO_DV_FALLBACK;
    }
  }

  // Mark candidate so player_bridge knows this stream wants TV-led DV immediately
  // (triggers in-tunnel WGC HUD capture within milliseconds instead of waiting for a timer).
  if (!gCandidate.exchange(true))
    NotifyCandidateStateChanged();

  // If another window covers the monitor, we're not fullscreen, or (without in-tunnel HUD
  // compositing) the WebView2 HUD is open: suspend DV cleanly. While suspended, require
  // Nuvio to actually be the foreground window before re-entering so task-switching in the
  // background can never trigger a spurious DV flash.
  std::string blockReason;
  const bool canPresentDirect =
      !hudBlocksDv && s->output.IsFullscreenUncovered(&blockReason, s->output.IsSuspended());
  if (!canPresentDirect)
  {
    s->resumeClearSince = {};
    const std::string waitReason = hudBlocksDv ? "HUD visible" : blockReason;
    if (s->output.IsActive())
    {
      CNvDvOutput::Log(NUVIO_DV_LOG_INFO,
                       "Dolby Vision output: suspending (" + waitReason + ").");
      s->output.Leave(
          false,
          [s] { s->PresentBlack(); },
          [prepare_cb, prepare_user_data]
          {
            if (prepare_cb)
              prepare_cb(prepare_user_data, 0, 0, 0);
          });
      s->output.SetSuspended(true);
      s->RestoreFrameLatency();
      s->InvalidatePackedCarrier();
      s->perf.Reset();
      gActive.store(false);
      gActiveFps.store(0.0);
      CancelPendingFrameCapture();
      std::lock_guard<std::mutex> lock(gStatusMutex);
      gLiveStatus.active = false;
    }
    else if (waitReason != s->lastWaitReason)
    {
      s->lastWaitReason = waitReason;
      CNvDvOutput::Log(NUVIO_DV_LOG_INFO,
                       "Dolby Vision output: waiting (" + waitReason + ").");
    }
    return NUVIO_DV_FALLBACK;
  }
  s->lastWaitReason.clear();

  if (s->output.IsSuspended())
  {
    // Debounce re-entry after being covered/backgrounded so transient Alt+Tab / Task Switcher
    // focus glimpses never trigger a spurious DV mode switch while Nuvio is in the background.
    const auto now = std::chrono::steady_clock::now();
    if (s->resumeClearSince.time_since_epoch().count() == 0)
    {
      s->resumeClearSince = now;
      return NUVIO_DV_FALLBACK;
    }
    if (now - s->resumeClearSince < std::chrono::milliseconds(500))
      return NUVIO_DV_FALLBACK;
    s->resumeClearSince = {};
    s->output.SetSuspended(false);
    s->enterFailedForStream = false;
  }

  const double speed = gPlaybackSpeed.load();
  const bool prefer60Hz = gPrefer60Hz.load();
  // Target 59.94/60 Hz (or 50 Hz for PAL 25/50p at 1x) when either Prefer 60 Hz DV is enabled
  // or playback is sped up (> 1.05x), giving smooth 60 Hz UI/cursor response and avoiding
  // repeated HDMI handshakes across speed steps.
  double effectiveFps = f->fps;
  if (f->fps > 0.0 && (speed > 1.05 || prefer60Hz))
  {
    const bool isPal = speed <= 1.05 &&
                       (std::abs(f->fps - 25.0) < 0.05 || std::abs(f->fps - 50.0) < 0.05);
    if (isPal)
    {
      effectiveFps = 50.0;
    }
    else
    {
      const bool fractional = std::abs(f->fps - std::round(f->fps)) > 0.01;
      effectiveFps = fractional ? (60000.0 / 1001.0) : 60.0;
    }
  }

  if (s->output.IsActive() && s->output.NeedsRateChange(effectiveFps))
  {
    char rateBuf[128];
    std::snprintf(rateBuf, sizeof(rateBuf),
                  "Dolby Vision output: refresh change for %.2fx speed (target %.3f Hz); re-entering.",
                  speed, effectiveFps);
    CNvDvOutput::Log(NUVIO_DV_LOG_INFO, rateBuf);
    s->output.Leave(
        false,
        [s] { s->PresentBlack(); },
        [prepare_cb, prepare_user_data]
        {
          if (prepare_cb)
            prepare_cb(prepare_user_data, 0, 0, 0);
        });
    s->InvalidatePackedCarrier();
    s->perf.Reset();
    gActive.store(false);
    gActiveFps.store(0.0);
    CancelPendingFrameCapture();
    s->enterFailedForStream = false;
  }

  if (!s->output.IsActive())
  {
    if (s->enterFailedForStream)
      return NUVIO_DV_FALLBACK;

    if (!s->EnsureCarrierInitialized())
    {
      s->enterFailedForStream = true;
      if (CNvDvOutput::HasPendingPreEnterState())
        CNvDvOutput::RestorePendingPreEnterHdr();
      if (gCandidate.exchange(false))
        NotifyCandidateStateChanged();
      return NUVIO_DV_FALLBACK;
    }

    const OutputMode selected = s->output.SelectOutputMode(effectiveFps);
    if (selected.width == 0 || selected.height == 0)
    {
      char buf[160];
      std::snprintf(buf, sizeof(buf),
                    "Dolby Vision output: no HDMI_VIC timing for effective %.3f fps (stream %.3f fps, speed %.2fx).",
                    effectiveFps, f->fps, speed);
      CNvDvOutput::Log(NUVIO_DV_LOG_WARNING, buf);
      s->enterFailedForStream = true;
      if (CNvDvOutput::HasPendingPreEnterState())
        CNvDvOutput::RestorePendingPreEnterHdr();
      if (gCandidate.exchange(false))
        NotifyCandidateStateChanged();
      return NUVIO_DV_FALLBACK;
    }

    // Configure CMv4.0 append policy from the display's VSVDB peak luminance (matching Kodi).
    s->cmv40.append = DvCmv40Append::AUTO;
    if (const auto peakPq = s->output.DisplayPeakPq())
      s->cmv40.maxSourcePq = *peakPq;

    gEntering.store(true);
    NotifyCandidateStateChanged();
    const bool entered = s->output.Enter(
        selected.width, selected.height, effectiveFps,
        [prepare_cb, prepare_user_data](unsigned w, unsigned h) -> bool
        { return prepare_cb ? (prepare_cb(prepare_user_data, w, h, 1) != 0) : false; },
        [s] { s->PresentBlack(); },
        [prepare_cb, prepare_user_data]
        {
          if (prepare_cb)
            prepare_cb(prepare_user_data, 0, 0, 0);
        });
    gEntering.store(false);
    NotifyCandidateStateChanged();
    if (!entered)
    {
      s->enterFailedForStream = true;
      if (s->output.LastEnterFailedDueToVrrAfterProfileCreate() &&
          gVoReinitAttemptedStreamGen.exchange(curStreamGen) != curStreamGen)
      {
        gVoReinitRequested.store(true);
        NotifyCandidateStateChanged();
        return NUVIO_DV_FALLBACK;
      }
      CNvDvOutput::SetFixedRefreshProfile(false);
      CNvDvOutput::RestorePendingPreEnterHdr();
      if (gCandidate.exchange(false))
        NotifyCandidateStateChanged();
      return NUVIO_DV_FALLBACK;
    }
    s->ApplyLowFrameLatency();
    s->InvalidatePackedCarrier();
    s->perf.Reset();
    gActiveFps.store(s->output.ActiveFps());
    gActive.store(true);
    gVoReinitAttemptedStreamGen.store(UINT64_MAX);
    gEnterGeneration.fetch_add(1);
    {
      std::lock_guard<std::mutex> lock(gStatusMutex);
      gLiveStatus.supported = true;
      gLiveStatus.active = true;
      gLiveStatus.mode = s->output.ActiveMode();
    }
  }

  using PerfClock = std::chrono::steady_clock;
  const auto tFrameStart = PerfClock::now();
  const auto elapsedMs = [](PerfClock::time_point a, PerfClock::time_point b) -> double
  {
    return std::chrono::duration<double, std::milli>(b - a).count();
  };

  // Acquire swapchain backbuffer (must be BGRA8 matching canvas).
  // If mpv/libplacebo resized or reconfigured the swapchain away from BGRA8 while DV is
  // active (e.g. during startup profile apply or redraw), restore BGRA8 immediately in-place.
  ComPtr<ID3D11Texture2D> backBuffer;
  if (FAILED(s->swapchain->GetBuffer(0, IID_PPV_ARGS(&backBuffer))) || !backBuffer)
    return NUVIO_DV_FALLBACK;
  D3D11_TEXTURE2D_DESC bbDesc{};
  backBuffer->GetDesc(&bbDesc);
  if (bbDesc.Format != DXGI_FORMAT_B8G8R8A8_UNORM && prepare_cb && bbDesc.Width >= 2 &&
      bbDesc.Height >= 2)
  {
    backBuffer.Reset();
    if (prepare_cb(prepare_user_data, bbDesc.Width, bbDesc.Height, 1) != 0 &&
        SUCCEEDED(s->swapchain->GetBuffer(0, IID_PPV_ARGS(&backBuffer))) && backBuffer)
    {
      backBuffer->GetDesc(&bbDesc);
    }
  }
  if (!backBuffer || bbDesc.Format != DXGI_FORMAT_B8G8R8A8_UNORM || bbDesc.Width < 2 ||
      bbDesc.Height < 2)
  {
    CNvDvOutput::Log(NUVIO_DV_LOG_ERROR,
                     "Dolby Vision tunnel: swapchain backbuffer is not BGRA8 (fmt=" +
                         std::to_string(static_cast<int>(bbDesc.Format)) + ").");
    return NUVIO_DV_FALLBACK;
  }

  const unsigned canvasW = bbDesc.Width;
  const unsigned canvasH = bbDesc.Height;
  if (!s->EnsureCarrierTexture(canvasW, canvasH))
    return NUVIO_DV_FALLBACK;

  // Sample live Win32 cursor position right before compositing (0 ms Chromium/WGC lag).
  CDvGpuCarrier::CursorOverlay cursor{};
  if (hudCompositeActive && gCursorVisible.load() && s->hwnd && IsWindow(s->hwnd))
  {
    POINT pt{};
    if (GetCursorPos(&pt) && ScreenToClient(s->hwnd, &pt) &&
        pt.x >= 0 && pt.y >= 0 && pt.x < static_cast<LONG>(canvasW) &&
        pt.y < static_cast<LONG>(canvasH))
    {
      cursor.x = pt.x;
      cursor.y = pt.y;
      cursor.size = std::max(20u, (canvasH * 44u + 1080u) / 2160u);
    }
  }

  const bool hasHudOverlay = hudCompositeActive && hudDesc.visible;
  const bool drawCursor = (cursor.size > 0);
  const bool wholeCanvasActive =
      (f->subs_enabled != 0) || (f->osd_tex != nullptr) || hasHudOverlay || drawCursor;

  // Fast path for paused HUD / cursor / subtitle redraws of the exact same video frame:
  // carrierFrame already holds the packed DV carrier + RPU packets, so skip Resolve/Tables/Pack.
  // Guard against mpv's MP_NOPTS_VALUE (-0x1p63) or non-finite PTS so frames lacking timestamps
  // that reuse a decoder texture slice never alias the previous frame.
  const bool hasValidPts = std::isfinite(f->pts) && f->pts > -1e18;
  const bool canReuseCarrier =
      hasValidPts && s->hasPackedCarrier && f->bl_tex == s->lastBlTex &&
      f->bl_slice == s->lastBlSlice && f->pts == s->lastPts && f->width == s->lastWidth &&
      f->height == s->lastHeight && wholeCanvasActive == s->lastWholeCanvas &&
      s->lastPacketCount > 0;

  double resolveMs = 0.0;
  double prepMs = 0.0;
  double packMs = 0.0;

  if (!canReuseCarrier)
  {
    const auto tResolveStart = PerfClock::now();
    // Resolve SRV-capable BL (and optional EL) P010 textures.
    const DvPicture bl =
        s->blCopy.Resolve(s->device.Get(), s->immediate.Get(), f->bl_tex, f->bl_slice, f->width, f->height);
    if (!bl.texture)
    {
      s->stats.Skip(DvSkip::PICTURE_UNAVAILABLE);
      return NUVIO_DV_FALLBACK;
    }

    const DvRect picture = FitPicture(f->width, f->height, canvasW, canvasH);
    const unsigned pictureW = picture.right - picture.left;
    const unsigned pictureH = picture.bottom - picture.top;

    std::optional<DvMapping> mapping = ReadSingleLayerMapping(f->dovi_raw, f->dovi_raw_size);
    const bool reshape = mapping.has_value();
    bool residual = false;
    DvPicture elPic{};
    const DvPicture* elPtr = nullptr;

    const bool scaled = pictureW != f->width || pictureH != f->height ||
                        (!reshape && (f->width != canvasW || f->height != canvasH));

    if (reshape)
    {
      resolveMs = elapsedMs(tResolveStart, PerfClock::now());
      const auto tPrepStart = PerfClock::now();
      s->mapping = *mapping;
      s->stats.Mode({});
      if (!BuildTables(s->mapping, s->tables) || !BuildReshapeLut(s->tables, s->lut))
      {
        s->stats.Skip(DvSkip::COEFFICIENTS_OUT_OF_RANGE);
        return NUVIO_DV_FALLBACK;
      }
      prepMs += elapsedMs(tPrepStart, PerfClock::now());
    }
    else
    {
      mapping = ReadComposerMapping(f->dovi_raw, f->dovi_raw_size);
      if (!mapping)
      {
        s->stats.Skip(DvSkip::METADATA_UNREADABLE);
        return NUVIO_DV_FALLBACK;
      }
      s->mapping = *mapping;
      residual = s->mapping.residual;
      if (residual && profile != 7)
      {
        s->stats.Skip(DvSkip::ENHANCEMENT_OUTSIDE_PROFILE7);
        return NUVIO_DV_FALLBACK;
      }
      if (residual)
      {
        if (f->el_tex && f->el_width == f->width / 2 && f->el_height == f->height / 2)
        {
          elPic = s->elCopy.Resolve(s->device.Get(), s->immediate.Get(), f->el_tex, f->el_slice,
                                    f->el_width, f->el_height);
          if (elPic.texture)
            elPtr = &elPic;
        }
        if (!elPtr)
        {
          s->stats.EnhancementMiss();
          s->mapping.residual = false;
        }
      }
      resolveMs = elapsedMs(tResolveStart, PerfClock::now());
      const auto tPrepStart = PerfClock::now();
      if (!BuildTables(s->mapping, s->tables))
      {
        s->stats.Skip(DvSkip::COEFFICIENTS_OUT_OF_RANGE);
        return NUVIO_DV_FALLBACK;
      }
      s->stats.Mode({false, residual, s->tables.AnyChromaMmr()});
      prepMs += elapsedMs(tPrepStart, PerfClock::now());
    }

    const auto tMetaStart = PerfClock::now();
    std::optional<DvDisplayMetadata> metadata =
        SerializeDisplayMetadata(f->dovi_raw, f->dovi_raw_size, s->cmv40);
    const DvPlacement placement{f->width, f->height, canvasW, canvasH, picture};
    if (!metadata || !SetLevel5ActiveArea(metadata->bytes, wholeCanvasActive ? nullptr : &placement))
    {
      s->stats.Skip(DvSkip::TRANSPORT_REJECTED);
      return NUVIO_DV_FALLBACK;
    }
    if (metadata->cmv40Appended && !s->loggedCmv40)
    {
      CNvDvOutput::Log(NUVIO_DV_LOG_INFO,
                       "Dolby Vision tunnel: sending content mapping v2.9 as v4.0.");
      s->loggedCmv40 = true;
    }

    if (s->scene.Update(f->pts))
      SetSceneRefresh(metadata->bytes);

    const bool metadataChanged = metadata->bytes != s->previousMetadata;
    if (!s->previousMetadata.empty() && metadataChanged)
      s->metadataId = (s->metadataId + 1) & 15;
    s->previousMetadata = metadata->bytes;

    if (metadataChanged)
    {
      std::string profStr = std::to_string(profile);
      if (profile == 8)
        profStr += "." + std::to_string(compatId);
      else if (profile == 7)
        profStr += !residual ? " MEL" : (elPtr ? " FEL" : " FEL (EL missing)");

      const std::string cmStr = metadata->cmv40           ? "v4.0"
                                : metadata->cmv40Appended ? "v2.9 as v4.0"
                                                          : "v2.9";
      const long masterNits = std::lround(PqToNits(metadata->sourceMaxPq) / 10.0) * 10;
      const auto offsets = Level5Offsets(metadata->bytes).value_or(std::array<std::uint16_t, 4>{});
      std::string area;
      static constexpr const char* kSides[] = {"left", "right", "top", "bottom"};
      for (int i = 0; i < 4; ++i)
      {
        if (offsets[i])
        {
          if (!area.empty())
            area += ", ";
          area += std::string(kSides[i]) + " " + std::to_string(offsets[i]);
        }
      }
      if (area.empty())
        area = "full picture";

      std::lock_guard<std::mutex> lock(gStatusMutex);
      gLiveStatus.profile = profStr;
      gLiveStatus.cmVersion = cmStr;
      gLiveStatus.master = std::to_string(masterNits) + " nits";
      gLiveStatus.activeArea = area;
      gLiveStatus.felUsed = (elPtr != nullptr);
    }

    auto packets = Packetize(metadata->bytes, s->metadataId);
    if (!packets)
    {
      s->stats.Skip(DvSkip::PACKETIZATION_FAILED);
      return NUVIO_DV_FALLBACK;
    }
    s->packets = std::move(*packets);
    prepMs += elapsedMs(tMetaStart, PerfClock::now());

    const auto tPackStart = PerfClock::now();
    const DvCarrierParams params{picture, &s->packets, scaled ? picture : DvRect{},
                                 !scaled && (f->chroma_top_left != 0)};
    const unsigned padLeft = scaled ? 0 : picture.left;
    const unsigned padTop = scaled ? 0 : picture.top;
    const bool packed = reshape
                            ? s->carrier.PackReshape(bl, padLeft, padTop, s->lut, params,
                                                     s->carrierFrame.Get())
                            : s->carrier.PackCompose(bl, elPtr, s->tables, params,
                                                     s->carrierFrame.Get());
    packMs = elapsedMs(tPackStart, PerfClock::now());
    if (!packed)
    {
      s->stats.Skip(DvSkip::GPU_PACKING_FAILED);
      return NUVIO_DV_FALLBACK;
    }

    s->stats.Packed();
    s->lastPacketCount = s->packets.size();
    s->lastPicture = picture;
    s->lastGuiTransform.reset();
    if (metadata->colour.colorSpace == 2 || f->primaries_bt2020 != 0)
      s->lastGuiTransform = BuildGuiTransform(metadata->colour, kBt709ToBt2020);
    s->lastCaptureTransform =
        BuildCaptureTransform(metadata->colour, f->primaries_bt2020 != 0, kBt709ToBt2020);

    s->hasPackedCarrier = true;
    s->lastBlTex = f->bl_tex;
    s->lastBlSlice = f->bl_slice;
    s->lastPts = f->pts;
    s->lastWidth = f->width;
    s->lastHeight = f->height;
    s->lastWholeCanvas = wholeCanvasActive;
  }

  // Fulfill any on-demand pause-frame SDR capture from the clean packed carrier (zero HUD/subs).
  if (gCapturePending.load(std::memory_order_acquire))
  {
    uint64_t reqGen = 0;
    unsigned maxSide = 1280;
    {
      std::lock_guard<std::mutex> lock(gCaptureMutex);
      if (gCapturePending.exchange(false, std::memory_order_acq_rel))
      {
        reqGen = gCaptureReqGen;
        maxSide = gCaptureMaxSide;
      }
    }
    if (reqGen != 0)
    {
      std::vector<std::uint8_t> rgba;
      unsigned outW = 0, outH = 0;
      const bool ok = s->hasPackedCarrier && s->lastCaptureTransform.has_value() &&
                      s->carrier.CaptureSdrRgba(s->carrierFrame.Get(), s->lastPicture,
                                                *s->lastCaptureTransform, maxSide, rgba, outW,
                                                outH);
      std::lock_guard<std::mutex> lock(gCaptureMutex);
      if (reqGen == gCaptureReqGen)
      {
        gCaptureResultOk = ok;
        gCaptureW = ok ? outW : 0;
        gCaptureH = ok ? outH : 0;
        gCaptureRgba = ok ? std::move(rgba) : std::vector<std::uint8_t>{};
        gCaptureCompletedGen = reqGen;
        gCaptureCv.notify_all();
      }
    }
  }

  // Copy packed carrier to swapchain backbuffer, then blend mpv subtitles/OSD and/or
  // captured WebView2 HUD in DV source space via dovi_gui_ps.hlsl.
  const auto tGuiStart = PerfClock::now();
  s->immediate->OMSetRenderTargets(0, nullptr, nullptr);
  ID3D11Texture2D* hudTex = hasHudOverlay ? s->ResolveSharedHud(hudDesc) : nullptr;
  const bool drawOsd = (f->osd_tex != nullptr) && s->lastGuiTransform.has_value();
  const bool drawHud = (hudTex != nullptr) && s->lastGuiTransform.has_value();
  const float peak = (f->gui_peak_nits > 10.0f && f->gui_peak_nits <= 1000.0f)
                         ? f->gui_peak_nits
                         : 200.0f;
  bool hudLockMissed = false;

  if (!drawOsd && !drawHud && !drawCursor)
  {
    s->immediate->CopyResource(backBuffer.Get(), s->carrierFrame.Get());
  }
  else if (!drawOsd && !drawHud && drawCursor)
  {
    if (!s->lastGuiTransform.has_value() ||
        !s->carrier.CompositeGui(s->carrierFrame.Get(), s->lastPacketCount, nullptr,
                                 backBuffer.Get(), *s->lastGuiTransform, peak, cursor))
    {
      s->immediate->CopyResource(backBuffer.Get(), s->carrierFrame.Get());
    }
  }
  else if (drawOsd && !drawHud)
  {
    if (!s->carrier.CompositeGui(s->carrierFrame.Get(), s->lastPacketCount, f->osd_tex,
                                 backBuffer.Get(), *s->lastGuiTransform, peak, cursor))
    {
      s->immediate->CopyResource(backBuffer.Get(), s->carrierFrame.Get());
    }
  }
  else if (!drawOsd && drawHud)
  {
    bool composited = false;
    bool locked = !s->openedHudMutex || SUCCEEDED(s->openedHudMutex->AcquireSync(0, 5));
    if (locked)
    {
      composited = s->carrier.CompositeGui(s->carrierFrame.Get(), s->lastPacketCount, hudTex,
                                           backBuffer.Get(), *s->lastGuiTransform, peak, cursor);
      if (s->openedHudMutex)
        s->openedHudMutex->ReleaseSync(0);
    }
    else
    {
      hudLockMissed = true;
    }
    if (!composited)
      s->immediate->CopyResource(backBuffer.Get(), s->carrierFrame.Get());
  }
  else
  {
    // Both mpv subtitles and WebView2 HUD active: blend OSD first, then HUD + cursor over it.
    ID3D11Texture2D* baseForHud = s->carrierFrame.Get();
    if (s->EnsureCarrierScratch(canvasW, canvasH) &&
        s->carrier.CompositeGui(s->carrierFrame.Get(), s->lastPacketCount, f->osd_tex,
                                s->carrierScratch.Get(), *s->lastGuiTransform, peak))
    {
      baseForHud = s->carrierScratch.Get();
    }
    bool composited = false;
    bool locked = !s->openedHudMutex || SUCCEEDED(s->openedHudMutex->AcquireSync(0, 5));
    if (locked)
    {
      composited = s->carrier.CompositeGui(baseForHud, s->lastPacketCount, hudTex,
                                           backBuffer.Get(), *s->lastGuiTransform, peak, cursor);
      if (s->openedHudMutex)
        s->openedHudMutex->ReleaseSync(0);
    }
    else
    {
      hudLockMissed = true;
    }
    if (!composited)
      s->immediate->CopyResource(backBuffer.Get(), baseForHud);
  }

  const auto tFrameEnd = PerfClock::now();
  const double guiMs = elapsedMs(tGuiStart, tFrameEnd);
  const double totalMs = elapsedMs(tFrameStart, tFrameEnd);
  auto& pw = s->perf;
  if (pw.frames == 0)
    pw.windowStart = tFrameStart;
  else
  {
    const double gapMs = elapsedMs(pw.lastFrameEnd, tFrameStart);
    if (gapMs < 500.0)
    {
      pw.sumGapMs += gapMs;
      if (gapMs > pw.maxGapMs)
        pw.maxGapMs = gapMs;
      ++pw.gapSamples;
    }
  }
  pw.lastFrameEnd = tFrameEnd;
  ++pw.frames;
  if (canReuseCarrier)
    ++pw.reusedFrames;
  if (drawOsd)
    ++pw.osdFrames;
  if (drawHud)
    ++pw.hudFrames;
  if (hudLockMissed)
    ++pw.hudLockMisses;
  pw.sumResolveMs += resolveMs;
  pw.sumPrepMs += prepMs;
  pw.sumPackMs += packMs;
  pw.sumGuiMs += guiMs;
  pw.sumTotalMs += totalMs;
  if (totalMs > pw.maxTotalMs)
    pw.maxTotalMs = totalMs;

  const double windowSec = std::chrono::duration<double>(tFrameEnd - pw.windowStart).count();
  if (windowSec >= 5.0)
  {
    if (pw.frames >= 3)
    {
      const double n = static_cast<double>(pw.frames);
      const double fpsObserved = n / windowSec;
      const double targetHz = s->output.ActiveFps();
      const bool anomalous = pw.maxTotalMs > 15.0 || pw.hudLockMisses > 0 ||
                             (targetHz > 1.0 && fpsObserved < targetHz * 0.8);
      if (anomalous)
      {
        const double avgGap = pw.gapSamples ? (pw.sumGapMs / pw.gapSamples) : 0.0;
        char perfBuf[256];
        std::snprintf(
            perfBuf, sizeof(perfBuf),
            "Dolby Vision perf: %u frames in %.2fs (%.1f fps, reused=%u) "
            "avg/max=%.2f/%.2fms [res=%.2f prep=%.2f pack=%.2f gui=%.2f] "
            "gap=%.1f/%.1fms osd=%u hud=%u hudMiss=%u",
            pw.frames, windowSec, fpsObserved, pw.reusedFrames,
            pw.sumTotalMs / n, pw.maxTotalMs,
            pw.sumResolveMs / n, pw.sumPrepMs / n, pw.sumPackMs / n, pw.sumGuiMs / n,
            avgGap, pw.maxGapMs, pw.osdFrames, pw.hudFrames, pw.hudLockMisses);
        CNvDvOutput::Log(NUVIO_DV_LOG_WARNING, perfBuf);
      }
    }
    pw.Reset();
  }

  return NUVIO_DV_PRESENTED;
}

NUVIO_DV_API void nuvio_dv_session_end_stream(NuvioDvSession *s,
                                              nuvio_dv_prepare_swapchain_fn prepare_cb,
                                              void *prepare_user_data)
{
  if (!s)
    return;
  s->stats.Finish();
  s->output.Leave(
      true,
      [s] { s->PresentBlack(); },
      [prepare_cb, prepare_user_data]
      {
        if (prepare_cb)
          prepare_cb(prepare_user_data, 0, 0, 0);
      });
  s->output.SetSuspended(false);
  s->RestoreFrameLatency();
  s->InvalidatePackedCarrier();
  CancelPendingFrameCapture();
  s->perf.Reset();
  s->enterFailedForStream = false;
  s->candidateValidated = false;
  s->lastWaitReason.clear();
  s->resumeClearSince = {};
  s->previousMetadata.clear();
  s->metadataId = 0;
  s->scene = {};
  s->ClearLiveStatus();
}

NUVIO_DV_API void nuvio_dv_session_destroy(NuvioDvSession *s)
{
  if (!s)
    return;
  nuvio_dv_session_end_stream(s, nullptr, nullptr);
  s->carrier.Release();
  s->ReleaseOpenedHud();
  s->blCopy.Reset();
  s->elCopy.Reset();
  s->carrierFrame.Reset();
  s->carrierScratch.Reset();
  delete s;
}

NUVIO_DV_API uint64_t nuvio_dv_begin_frame_capture(int max_side)
{
  if (!gActive.load())
    return 0;
  std::lock_guard<std::mutex> lock(gCaptureMutex);
  const uint64_t token = ++gCaptureReqGen;
  gCaptureMaxSide = static_cast<unsigned>(std::clamp(max_side, 32, 1920));
  gCaptureResultOk = false;
  gCaptureW = gCaptureH = 0;
  gCaptureRgba.clear();
  gCapturePending.store(true, std::memory_order_release);
  return token;
}

NUVIO_DV_API int nuvio_dv_take_frame_capture(uint64_t token,
                                             int timeout_ms,
                                             uint8_t *out_rgba,
                                             size_t buf_size,
                                             int *out_w,
                                             int *out_h)
{
  if (token == 0 || !out_w || !out_h)
    return 0;
  std::unique_lock<std::mutex> lock(gCaptureMutex);
  const auto deadline = std::chrono::steady_clock::now() +
                        std::chrono::milliseconds(std::clamp(timeout_ms, 10, 2000));
  const bool ready = gCaptureCv.wait_until(lock, deadline, [token] {
    return gCaptureCompletedGen == token || gCaptureReqGen != token || !gActive.load();
  });
  if (!ready || gCaptureCompletedGen != token || gCaptureReqGen != token || !gCaptureResultOk ||
      gCaptureW == 0 || gCaptureH == 0 || gCaptureRgba.empty())
  {
    if (gCaptureReqGen == token)
      gCapturePending.store(false, std::memory_order_release);
    return 0;
  }
  *out_w = static_cast<int>(gCaptureW);
  *out_h = static_cast<int>(gCaptureH);
  if (!out_rgba || buf_size < gCaptureRgba.size())
    return -1;
  std::memcpy(out_rgba, gCaptureRgba.data(), gCaptureRgba.size());
  gCaptureRgba.clear();
  gCaptureRgba.shrink_to_fit();
  return 1;
}

} // extern "C"
