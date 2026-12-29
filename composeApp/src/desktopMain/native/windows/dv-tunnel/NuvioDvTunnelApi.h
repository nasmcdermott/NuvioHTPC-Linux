/*
 *  Nuvio HTPC TV-led Dolby Vision tunnel C ABI.
 *  Shared by nuvio_dv_tunnel.dll, custom libmpv-2.dll, and player_bridge.dll.
 *
 *  SPDX-License-Identifier: GPL-2.0-or-later
 */
#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef _WIN32
#include <windows.h>
#include <d3d11.h>
#include <dxgi.h>
#endif

#ifdef __cplusplus
extern "C" {
#endif

#ifdef NUVIO_DV_TUNNEL_EXPORTS
#define NUVIO_DV_API __declspec(dllexport)
#else
#define NUVIO_DV_API __declspec(dllimport)
#endif

#define NUVIO_DV_API_VERSION 1

/* Log severity levels matching mpv / Kodi style */
#define NUVIO_DV_LOG_DEBUG   0
#define NUVIO_DV_LOG_INFO    1
#define NUVIO_DV_LOG_WARNING 2
#define NUVIO_DV_LOG_ERROR   3

/* Return codes for nuvio_dv_session_render_frame */
#define NUVIO_DV_FALLBACK  0
#define NUVIO_DV_PRESENTED 1

typedef void (*nuvio_dv_log_fn)(int level, const char *message);
typedef void (*nuvio_dv_candidate_fn)(void);

/*
 * Callback invoked by nuvio_dv_tunnel.dll on the mpv VO render thread when the
 * swapchain needs to be switched into (for_dv=1: BGRA8 + sRGB at width x height)
 * or out of (for_dv=0: restore normal swapchain) the 8-bit DV carrier format.
 * Returns non-zero on success.
 */
typedef int (*nuvio_dv_prepare_swapchain_fn)(void *user_data,
                                             unsigned width,
                                             unsigned height,
                                             int for_dv);

typedef struct NuvioDvSession NuvioDvSession;

typedef struct NuvioDvFrameInput {
    uint32_t struct_size;

    /* Base layer D3D11VA P010 texture + array slice */
    ID3D11Texture2D *bl_tex;
    unsigned bl_slice;
    unsigned width;
    unsigned height;

    /* Optional Profile 7 FEL enhancement layer P010 texture + array slice */
    ID3D11Texture2D *el_tex;
    unsigned el_slice;
    unsigned el_width;
    unsigned el_height;

    /* Raw FFmpeg AVDOVIMetadata side-data blob */
    const void *dovi_raw;
    size_t dovi_raw_size;

    /* Stream Dolby Vision profile & compatibility ID (0 = infer from dovi_raw) */
    int dv_profile;
    int dv_compat_id;

    /* Source frame color/chroma metadata */
    int chroma_top_left;
    int primaries_bt2020;

    /* Timing */
    double pts;
    double fps;

    /* Optional premultiplied BGRA8 OSD/subtitle texture (same canvas size or scaled) */
    ID3D11Texture2D *osd_tex;
    int subs_enabled;
    float gui_peak_nits;
} NuvioDvFrameInput;

NUVIO_DV_API int nuvio_dv_api_version(void);
NUVIO_DV_API void nuvio_dv_set_log_callback(nuvio_dv_log_fn cb);
NUVIO_DV_API void nuvio_dv_set_candidate_callback(nuvio_dv_candidate_fn cb);

/* Global runtime state controlled by Nuvio player_bridge.dll */
NUVIO_DV_API void nuvio_dv_set_enabled(int enabled);
NUVIO_DV_API int nuvio_dv_is_enabled(void);
NUVIO_DV_API void nuvio_dv_set_hud_visible(int visible);
NUVIO_DV_API void nuvio_dv_set_cursor_visible(int visible);
/*
 * Supplies a shared D3D11 BGRA8 premultiplied-alpha texture (with IDXGIKeyedMutex
 * key 0) containing the WebView2 HUD so it can be alpha-blended inside the TV-led
 * DV carrier frame via dovi_gui_ps.hlsl without dropping out of DV mode.
 * Pass shared_handle=NULL to disable in-tunnel HUD compositing.
 */
NUVIO_DV_API void nuvio_dv_set_hud_shared_texture(HANDLE shared_handle,
                                                  int is_nt_handle,
                                                  unsigned width,
                                                  unsigned height,
                                                  int visible);
NUVIO_DV_API void nuvio_dv_set_playback_speed(double speed);
NUVIO_DV_API void nuvio_dv_set_prefer_60hz(int prefer_60hz);
NUVIO_DV_API void nuvio_dv_notify_source_replaced(void);
NUVIO_DV_API void nuvio_dv_set_fixed_refresh_profile(int enable);
NUVIO_DV_API int nuvio_dv_prepare_before_vo(HWND hwnd);
NUVIO_DV_API void nuvio_dv_set_handoff_pending(int pending);
NUVIO_DV_API int nuvio_dv_is_handoff_pending(void);
NUVIO_DV_API void nuvio_dv_restore_pending_pre_enter(void);
NUVIO_DV_API void nuvio_dv_cleanup_leftover(HWND hwnd);

/* Display capability & live diagnostics */
NUVIO_DV_API int nuvio_dv_is_display_supported(HWND hwnd);
NUVIO_DV_API int nuvio_dv_is_active(void);
NUVIO_DV_API int nuvio_dv_is_candidate(void);
NUVIO_DV_API int nuvio_dv_is_entering(void);
NUVIO_DV_API int nuvio_dv_is_vo_reinit_pending(void);
NUVIO_DV_API int nuvio_dv_consume_vo_reinit_request(void);
NUVIO_DV_API uint32_t nuvio_dv_enter_generation(void);
NUVIO_DV_API double nuvio_dv_active_fps(void);
NUVIO_DV_API void nuvio_dv_get_status_json(char *buf, size_t buf_size);

/*
 * On-demand SDR RGBA_8888 frame capture from the active DV carrier texture (used by
 * pause-frame X-Ray since vo_gpu_next screenshot-raw is bypassed during TV-led DV).
 * begin returns a non-zero request token; caller wakes mpv VO (InvalidateRect), then
 * calls take_frame_capture: returns 1 on copy, -1 if buf_size is too small (*out_w/*out_h
 * set so caller can retry), or 0 on timeout/failure.
 */
NUVIO_DV_API uint64_t nuvio_dv_begin_frame_capture(int max_side);
NUVIO_DV_API int nuvio_dv_take_frame_capture(uint64_t token,
                                             int timeout_ms,
                                             uint8_t *out_rgba,
                                             size_t buf_size,
                                             int *out_w,
                                             int *out_h);

/* Per-VO render session (called from libmpv-2.dll vo_gpu_next) */
NUVIO_DV_API NuvioDvSession *nuvio_dv_session_create(ID3D11Device *device,
                                                     IDXGISwapChain *swapchain,
                                                     HWND hwnd);
NUVIO_DV_API void nuvio_dv_session_set_swapchain(NuvioDvSession *session,
                                                 IDXGISwapChain *swapchain);
NUVIO_DV_API int nuvio_dv_session_render_frame(NuvioDvSession *session,
                                               const NuvioDvFrameInput *frame,
                                               nuvio_dv_prepare_swapchain_fn prepare_cb,
                                               void *prepare_user_data);
NUVIO_DV_API void nuvio_dv_session_end_stream(NuvioDvSession *session,
                                              nuvio_dv_prepare_swapchain_fn prepare_cb,
                                              void *prepare_user_data);
NUVIO_DV_API void nuvio_dv_session_destroy(NuvioDvSession *session);

#ifdef __cplusplus
}
#endif
