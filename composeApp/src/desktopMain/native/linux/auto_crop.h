#pragma once

// Auto crop (PlayerResizeMode.AutoCrop, resize modes 3 and 4) for the Linux bridge: the black bars baked
// into a frame are measured from screenshot-raw grabs and trimmed with video-crop; panscan and
// video-zoom then place what is left in the window (see updatePanscan). Ported from the Windows
// bridge (native/windows/player_bridge.cpp, "Auto crop"): detectAutoCropBars is copied as is, and
// the learning, edge-strip and fit rules are the same; only mpv access goes through Host so the
// rules can be tested without a player. Callers serialise every call (the Linux bridge holds
// Player::operations).

#include <mpv/client.h>
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <deque>
#include <string>
#include <vector>

// Auto crop: how much of each edge of one captured frame is black bar, as fractions of the frame.
struct AutoCropBars {
    double top = 0.0, bottom = 0.0, left = 0.0, right = 0.0;
};

// Bars smaller than this are treated as none. The hero trailer's quick decision uses half of it: a
// YouTube trailer commonly carries a one- or two-row black line from its title card, which the
// 1.2% floor (about 13 rows of 1080) would leave on screen for the whole two minutes.
inline constexpr double kDefaultMinimumBar = 0.012;
inline constexpr double kQuickMinimumBar = 0.006;

// Finds the black bars baked into one packed frame from screenshot-raw (bytesPerPixel 4 for
// bgr0/rgb0-style formats, 8 for rgba64). Each edge is walked inwards until a row/column has
// more than a couple of bright samples (logos and noise are tolerated). Bars are made symmetric
// (only what both sides agree on is trimmed) and hairlines are dropped. Returns false when the
// frame cannot be judged, e.g. a fade to black. raw gets the same bars before hairlines are
// dropped, so a strip of bar only a few rows tall can still be told from picture.
inline bool detectAutoCropBars(const uint8_t *data, int64_t width, int64_t height, int64_t stride,
                               int bytesPerPixel, AutoCropBars &out, AutoCropBars &raw,
                               double minimumBar = kDefaultMinimumBar) {
    constexpr int threshold = 16;  // 0-255; at or below counts as black
    constexpr int samples = 64;    // probes per row/column, across the middle 90% of the other axis
    constexpr int stray = 2;       // bright probes tolerated per row/column
    if (!data || width < 64 || height < 64 || stride < width * bytesPerPixel) return false;

    auto bright = [&](int64_t x, int64_t y) {
        const uint8_t *pixel = data + y * stride + x * bytesPerPixel;
        if (bytesPerPixel == 8) {
            // 16-bit little-endian channels: the high byte is enough at this threshold.
            return pixel[1] > threshold || pixel[3] > threshold || pixel[5] > threshold;
        }
        // Channel order doesn't matter: any of the three colour bytes being bright is picture.
        return pixel[0] > threshold || pixel[1] > threshold || pixel[2] > threshold;
    };
    auto probe = [](int64_t span, int index) {
        return (int64_t)(span * (0.05 + 0.90 * (index + 0.5) / samples));
    };
    auto rowHasPicture = [&](int64_t y) {
        int hits = 0;
        for (int i = 0; i < samples; ++i) {
            if (bright(probe(width, i), y) && ++hits > stray) return true;
        }
        return false;
    };
    auto columnHasPicture = [&](int64_t x, int64_t top, int64_t bottom) {
        int hits = 0;
        const int64_t span = bottom - top;
        for (int i = 0; i < samples; ++i) {
            const int64_t y = top + (int64_t)(span * (i + 0.5) / samples);
            if (bright(x, y) && ++hits > stray) return true;
        }
        return false;
    };

    int64_t top = 0;
    while (top < height && !rowHasPicture(top)) ++top;
    if (top >= height) return false;
    int64_t bottom = height;
    while (bottom > top && !rowHasPicture(bottom - 1)) --bottom;
    int64_t left = 0;
    while (left < width && !columnHasPicture(left, top, bottom)) ++left;
    if (left >= width) return false;
    int64_t right = width;
    while (right > left && !columnHasPicture(right - 1, top, bottom)) --right;

    double vertical = std::min((double)top / height, (double)(height - bottom) / height);
    double horizontal = std::min((double)left / width, (double)(width - right) / width);
    raw.top = raw.bottom = vertical;
    raw.left = raw.right = horizontal;
    if (vertical < minimumBar) vertical = 0.0;
    if (horizontal < minimumBar) horizontal = 0.0;
    out.top = out.bottom = vertical;
    out.left = out.right = horizontal;
    return true;
}

// Grabs the current video frame (screenshot-raw "video": no OSD/subtitles, after filters) and
// measures its bars. The caller owns mpv's lifetime for the duration of the call.
inline bool captureAutoCropBars(mpv_handle *mpv, AutoCropBars &bars, AutoCropBars &raw,
                                int64_t &grabWidth, int64_t &grabHeight,
                                double minimumBar = kDefaultMinimumBar) {
    char commandName[] = "screenshot-raw";
    char commandFlags[] = "video";
    mpv_node items[2];
    items[0].format = MPV_FORMAT_STRING;
    items[0].u.string = commandName;
    items[1].format = MPV_FORMAT_STRING;
    items[1].u.string = commandFlags;
    mpv_node_list list{2, items, nullptr};
    mpv_node args;
    args.format = MPV_FORMAT_NODE_ARRAY;
    args.u.list = &list;
    mpv_node result{};
    const int error = mpv_command_node(mpv, &args, &result);
    if (error < 0) {
        std::fprintf(stderr, "Linux auto crop: screenshot-raw failed: %s\n", mpv_error_string(error));
        return false;
    }
    int64_t width = 0, height = 0, stride = 0;
    std::string format;
    const uint8_t *data = nullptr;
    if (result.format == MPV_FORMAT_NODE_MAP && result.u.list) {
        for (int i = 0; i < result.u.list->num; ++i) {
            const std::string key = result.u.list->keys[i];
            const mpv_node &value = result.u.list->values[i];
            if (key == "w" && value.format == MPV_FORMAT_INT64) width = value.u.int64;
            else if (key == "h" && value.format == MPV_FORMAT_INT64) height = value.u.int64;
            else if (key == "stride" && value.format == MPV_FORMAT_INT64) stride = value.u.int64;
            else if (key == "format" && value.format == MPV_FORMAT_STRING && value.u.string) format = value.u.string;
            else if (key == "data" && value.format == MPV_FORMAT_BYTE_ARRAY && value.u.ba)
                data = static_cast<const uint8_t *>(value.u.ba->data);
        }
    }
    const int bytesPerPixel = format == "rgba64" ? 8
        : (format == "bgr0" || format == "bgra" || format == "rgb0" || format == "rgba") ? 4 : 0;
    bool judged = false;
    if (bytesPerPixel > 0) {
        judged = detectAutoCropBars(data, width, height, stride, bytesPerPixel, bars, raw, minimumBar);
    }
    else std::fprintf(stderr, "Linux auto crop: unsupported screenshot format \"%s\"\n", format.c_str());
    mpv_free_node_contents(&result);
    grabWidth = width;
    grabHeight = height;
    return judged;
}

// video-crop; an empty value is mpv's "no crop", and the zero rect only covers builds without it.
inline void setAutoCropVideoCrop(mpv_handle *mpv, const std::string &crop) {
    int error = mpv_set_property_string(mpv, "video-crop", crop.c_str());
    if (error < 0 && crop.empty()) error = mpv_set_property_string(mpv, "video-crop", "0x0+0+0");
    if (error < 0) std::fprintf(stderr, "Linux auto crop: setting video-crop failed: %s\n", mpv_error_string(error));
}

class LinuxAutoCrop {
public:
    using Clock = std::chrono::steady_clock;

    // What the rules need from the player.
    struct Host {
        virtual ~Host() = default;
        virtual bool pausedOrSeeking() = 0;
        // The decoder's display size (video-params/dw, dh): unlike dwidth/dheight it isn't
        // changed by video-crop.
        virtual double displayWidth() = 0;
        virtual double displayHeight() = 0;
        // The frame video-crop applies to (video-out-params/w, h, else video-params/w, h).
        virtual int64_t frameWidth() = 0;
        virtual int64_t frameHeight() = 0;
        // The window the picture is placed in (osd-width, osd-height). Hosts that cannot say
        // answer 0, which only disables the window cross-check.
        virtual double windowWidth() { return 0.0; }
        virtual double windowHeight() { return 0.0; }
        // Grabs the current video frame (no OSD/subtitles, after filters) and measures its bars;
        // raw is the same before hairlines are dropped (detectAutoCropBars).
        virtual bool capture(AutoCropBars &bars, AutoCropBars &raw, int64_t &grabWidth, int64_t &grabHeight,
                             double minimumBar = kDefaultMinimumBar) = 0;
        // video-crop; empty means no crop.
        virtual void setCrop(const std::string &crop) = 0;
        // panscan and video-zoom.
        virtual void setProperty(const char *name, const std::string &value) = 0;
        virtual bool titleTaggedImax() = 0;
        virtual void log(const std::string &line) = 0;
    };

    explicit LinuxAutoCrop(Host &host) : host(host) {}

    bool enabled() const { return isEnabled; }
    bool locked() const { return isLocked; }
    bool variable() const { return variableAspect; }
    const std::string &appliedCrop() const { return applied; }
    double appliedPanscan() const { return panscan; }
    double appliedZoom() const { return zoom; }
    // fork:linux - Windows' isAutoCropSettled (93ddc8c4): true when Auto Crop is off or not the
    // trailer's (nothing to wait for), or once its quick crop has locked and is on screen. The hero
    // trailer keeps its artwork up until then, so the video appears already cropped.
    bool settled() const { return !isEnabled || !quick || isSettled; }
    // fork:linux - whether checks are due every kQuickFastInterval now (see check), so the caller's
    // event loop can tick that often; the bridge's idle wait is longer.
    bool wantsFastTicks(Clock::time_point now) const {
        return isEnabled && quick && !isSettled && (quickFastUntil == Clock::time_point{} || now < quickFastUntil);
    }

    // Resize mode 3 or 4 selected (true) or any other mode (false). `quick` is mode 4, the hero
    // trailer's: same crop, decided in about two seconds. Mode 3 starts as Fit and updatePanscan
    // raises panscan once video-crop has trimmed the bars, and only as far as this window needs to
    // hide what is left of them; mode 4 always fills its region. Leaving auto crop, the caller
    // sets panscan for the new mode itself.
    void setEnabled(bool enable, Clock::time_point now, bool quickDecision = false) {
        if (enable) {
            const bool wasQuick = quick;
            quick = quickDecision;
            if (isEnabled) {
                // Already cropping: asking for Auto Crop again keeps the zoom it has (resetting
                // panscan here flashed the bars until the next re-fit); only a change between the
                // main player's and the trailer's rule re-fits now.
                if (wasQuick != quick) updatePanscan(now);
                return;
            }
            panscan = quick ? 1.0 : 0.0;
            host.setProperty("panscan", quick ? "1.0" : "0.0");
            isEnabled = true;
            reset();
            nextCheckAt = now + (quick ? std::chrono::milliseconds(0) : std::chrono::milliseconds(500));
            host.log(quick ? "auto crop enabled (quick)" : "auto crop enabled");
            return;
        }
        quick = false;
        if (!isEnabled) return;
        isEnabled = false;
        reset();
        host.log("auto crop disabled");
    }

    // A new file starts learning from scratch (video-crop is a global option, so a crop learned
    // for the previous file would otherwise carry over).
    void fileLoaded(Clock::time_point now) {
        reset();
        // Quick: start as soon as there is a frame (a check without one just waits for the next).
        nextCheckAt = now + (quick ? kQuickFastInterval : std::chrono::milliseconds(2000));
    }

    // After a seek the scene (and, while still learning, the bars) may differ. Also the first frame
    // of a file, which is when a quick crop starts looking.
    void playbackRestart(Clock::time_point now) {
        if (!isEnabled) return;
        const auto soon = now + (quick ? std::chrono::milliseconds(0) : std::chrono::milliseconds(700));
        if (soon < nextCheckAt) nextCheckAt = soon;
    }

    // MPV_EVENT_VIDEO_RECONFIG: the crop just set is on screen now, so panscan may follow it down
    // (see updatePanscan). video-crop is in pixels of the frames reaching the VO, so when those
    // change size the bars (kept as fractions) are re-applied in the new frame's pixels.
    void videoReconfig(Clock::time_point now) {
        if (!isEnabled) return;
        if (panscanHoldUntil != Clock::time_point{}) {
            panscanHoldUntil = Clock::time_point{};
            updatePanscan(now);
        }
        // fork:linux - the quick crop check asked to settle once its crop is on screen (see check).
        if (quick && settleWanted) isSettled = true;
        if (applied.empty()) return;
        const int64_t frameWidth = host.frameWidth();
        const int64_t frameHeight = host.frameHeight();
        if (frameWidth <= 0 || frameHeight <= 0) return;
        if (frameWidth == appliedFrameWidth && frameHeight == appliedFrameHeight) return;
        host.log("auto crop: frame resized " + std::to_string(appliedFrameWidth) + "x" +
            std::to_string(appliedFrameHeight) + " -> " + std::to_string(frameWidth) + "x" +
            std::to_string(frameHeight) + ", re-applying crop");
        applied.clear();
        apply(appliedBars, now);
    }

    // Runs a check once one is due, and re-fits the window a few times a second, so resizing the
    // window or toggling fullscreen re-fits it without waiting for a frame grab. Cheap enough for
    // every event-loop tick.
    void tick(Clock::time_point now) {
        if (!isEnabled) return;
        if (now >= panscanNextAt) {
            panscanNextAt = now + std::chrono::milliseconds(250);
            updatePanscan(now);
        }
        if (now < nextCheckAt) return;
        check(now);
    }

private:
    struct Sample {
        Clock::time_point at;
        AutoCropBars bars;
    };

    static constexpr std::chrono::milliseconds kQuickInterval{400};
    // fork:linux - Windows 93ddc8c4. Quick, until settled: a grab every 100 ms for at most
    // kQuickFastWindow from the first check of a file that has a frame; then kQuickInterval.
    static constexpr std::chrono::milliseconds kQuickFastInterval{100};
    static constexpr std::chrono::milliseconds kQuickFastWindow{3000};
    static constexpr size_t kQuickSamples = 4;
    static constexpr double kQuickTolerance = 0.015;
    // Learning: this many consecutive checks agreeing on larger bars replace older, smaller ones.
    static constexpr size_t kStableSamples = 4;
    // Learning: full-frame samples older than this (a studio logo) may be forgotten, see check.
    static constexpr std::chrono::seconds kOpeningWindow{20};
    // Variable-aspect films: a grab every second, and shapes the film has already held steady
    // (2.39 between IMAX scenes) that two agreeing grabs can zoom back into. Bars this close
    // (fraction of the frame, ~16 rows at 2160) are the same shape.
    static constexpr std::chrono::milliseconds kVariableInterval{1000};
    static constexpr double kSameShape = 0.0075;
    // Window this close to the picture's shape: fill it (see updatePanscan).
    static constexpr double kFillTolerance = 0.03;
    // Part of each bar left inside the crop so a cropped grab can see the picture open up.
    static constexpr double kEdgeStrip = 0.006;
    // Common film shapes. A picture within kRatioTolerance of one of these, or the full frame, is
    // a known shape; see where ready is decided in check.
    static constexpr double kKnownRatios[] = {
        2.76, 2.55, 2.40, 2.35, 2.20, 2.00, 1.90, 1.85, 16.0 / 9.0, 1.66, 1.50, 1.43, 1.37, 4.0 / 3.0, 1.25,
    };
    static constexpr double kRatioTolerance = 0.015;

    Host &host;
    bool isEnabled = false;
    bool quick = false;
    // fork:linux - quick only: the crop has locked (or two grabs agree there are no bars) and the
    // frame showing it is on screen; settleWanted waits for that frame (videoReconfig).
    bool isSettled = false;
    bool settleWanted = false;
    Clock::time_point quickFastUntil{}; // Zero until the first check of a file that has a frame.
    Clock::time_point nextCheckAt{};
    std::deque<Sample> history;
    AutoCropBars appliedBars; // the bars as measured
    AutoCropBars appliedTrim; // what video-crop actually removes (bars minus the edge strip)
    std::string applied; // video-crop value, empty = none
    int64_t appliedFrameWidth = 0;
    int64_t appliedFrameHeight = 0;
    int learnChecks = 0;
    int attempts = 0;
    bool isLocked = false;
    bool variableAspect = false;
    double referenceAspect = 0.0;
    int aspectChanges = 0;
    std::vector<AutoCropBars> trustedShapes;
    // One grab saw picture in the edge strip; the next must agree.
    bool openSuspect = false;
    // Zoomed out after the picture opened up; the next grab decides between an IMAX-style change
    // (variable aspect) and a crop that was a few rows tight (loosen, keep the lock).
    bool reopenPending = false;
    AutoCropBars reopenFrom;
    // How far the cropped picture is zoomed into the window, see updatePanscan.
    double panscan = 0.0;
    double zoom = 0.0; // video-zoom hiding the edge strips (log2 scale)
    Clock::time_point panscanNextAt{};
    // panscan may not go down before this (a video-crop change is in flight).
    Clock::time_point panscanHoldUntil{};

    void reset() {
        isSettled = false; // fork:linux
        settleWanted = false;
        quickFastUntil = Clock::time_point{};
        history.clear();
        appliedBars = AutoCropBars{};
        appliedTrim = AutoCropBars{};
        panscanHoldUntil = Clock::time_point{};
        trustedShapes.clear();
        openSuspect = false;
        reopenPending = false;
        // The crop goes (below), so its zoom goes too: a new file or a mode change must not start
        // zoomed in for the previous file's bars. The trailer's rule always fills.
        if (zoom != 0.0) {
            zoom = 0.0;
            host.setProperty("video-zoom", "0");
        }
        if (isEnabled && !quick && panscan != 0.0) {
            panscan = 0.0;
            host.setProperty("panscan", "0.0");
        }
        learnChecks = 0;
        attempts = 0;
        isLocked = false;
        referenceAspect = 0.0;
        aspectChanges = 0;
        variableAspect = isEnabled && host.titleTaggedImax();
        if (variableAspect) host.log("auto crop: IMAX tag in title, checking continuously");
        if (!applied.empty()) {
            applied.clear();
            host.setCrop(std::string());
        }
        appliedFrameWidth = 0;
        appliedFrameHeight = 0;
    }

    // video-crop has already removed the bars; this decides how far to zoom the cropped picture
    // into the window.
    //  - window at least as wide as the picture (e.g. 21:9 screen, 2:1 film): Fit. Nothing is cut
    //    and no bar is left above or below the picture.
    //  - window narrower than the picture (e.g. 16:9 screen, 2:1 film): Fit would leave bars
    //    above and below, so zoom until they are gone (panscan=1), which trims the sides.
    // Mode 4 (hero trailers) always fills (panscan=1).
    //
    // The crop keeps a strip of each bar (kEdgeStrip, see apply), which Fit or Fill alone would
    // show as a thin black line along the picture's edge. video-zoom then scales the cropped
    // frame so the picture itself is placed as Fit or Fill would place it if the crop were flush,
    // which pushes the strips just off screen.
    void updatePanscan(Clock::time_point now) {
        if (!isEnabled) return;
        double target = quick ? 1.0 : 0.0;
        double wantedZoom = 0.0;
        const double windowWidth = host.windowWidth();
        const double windowHeight = host.windowHeight();
        if (!applied.empty()) {
            const double frameWidth = host.displayWidth();
            const double frameHeight = host.displayHeight();
            if (frameWidth <= 0.0 || frameHeight <= 0.0 || windowWidth <= 0.0 || windowHeight <= 0.0) return;
            // fork:linux - Windows 93ddc8c4: a hero trailer parked at 1-2 px before its reveal got a
            // zoom fitted to a square speck, undone 300-800 ms after the reveal (a visible hop). The
            // 250 ms re-fit (tick) fits it once the window has its real size.
            if (windowWidth < 16.0 || windowHeight < 16.0) return;
            const double pictureWidth = frameWidth * (1.0 - appliedBars.left - appliedBars.right);
            const double pictureHeight = frameHeight * (1.0 - appliedBars.top - appliedBars.bottom);
            const double cropWidth = frameWidth * (1.0 - appliedTrim.left - appliedTrim.right);
            const double cropHeight = frameHeight * (1.0 - appliedTrim.top - appliedTrim.bottom);
            if (pictureWidth <= 0.0 || pictureHeight <= 0.0 || cropWidth <= 0.0 || cropHeight <= 0.0) return;
            if (!quick) {
                const double pictureAspect = pictureWidth / pictureHeight;
                const double windowAspect = windowWidth / windowHeight;
                target = windowAspect < pictureAspect * (1.0 + kFillTolerance) ? 1.0 : 0.0;
            }
            // panscan is 0 (fit) or 1 (fill), so mpv's scale of the cropped frame is known.
            const bool fill = target >= 1.0;
            const auto scaleOf = [&](double width, double height) {
                const double x = windowWidth / width, y = windowHeight / height;
                return fill ? std::max(x, y) : std::min(x, y);
            };
            const double mpvScale = scaleOf(cropWidth, cropHeight);
            const double wanted = scaleOf(pictureWidth, pictureHeight);
            if (mpvScale > 0.0 && wanted > mpvScale) wantedZoom = std::log2(wanted / mpvScale);
        }
        const bool panscanChanged = std::fabs(target - panscan) >= 0.005;
        const bool zoomChanged = std::fabs(wantedZoom - zoom) >= 0.0005;
        if (!panscanChanged && !zoomChanged) return;
        // A new video-crop only reaches the screen at the next video reconfig (~100 ms later).
        // Zooming out before then shows the old, still-cropped frame un-zoomed - a flash of bars
        // when an IMAX scene zooms out on a 16:9 screen - so it waits for the reconfig
        // (videoReconfig). Zooming in early is harmless: it only happens sooner.
        const bool lowering = (panscanChanged && target < panscan) || (zoomChanged && wantedZoom < zoom);
        if (lowering && now < panscanHoldUntil) return;
        char text[48];
        if (panscanChanged) {
            panscan = target;
            std::snprintf(text, sizeof(text), "%.3f", target);
            host.setProperty("panscan", text);
        }
        if (zoomChanged) {
            zoom = wantedZoom;
            std::snprintf(text, sizeof(text), "%.4f", wantedZoom);
            host.setProperty("video-zoom", text);
        }
        std::snprintf(text, sizeof(text), "panscan=%.3f video-zoom=%.4f", panscan, zoom);
        host.log(std::string("auto crop: ") + text + " (window " +
            std::to_string((int64_t)std::llround(windowWidth)) + "x" +
            std::to_string((int64_t)std::llround(windowHeight)) + ")");
    }

    static double pictureAspect(const AutoCropBars &bars, double frameAspect) {
        const double height = 1.0 - bars.top - bars.bottom;
        return height > 0.0 ? frameAspect * (1.0 - bars.left - bars.right) / height : 0.0;
    }

    static bool knownShape(const AutoCropBars &bars, double frameAspect) {
        if (bars.top <= 0.0 && bars.left <= 0.0) return true;
        const double aspect = pictureAspect(bars, frameAspect);
        for (double ratio : kKnownRatios) {
            if (std::fabs(aspect / ratio - 1.0) <= kRatioTolerance) return true;
        }
        return false;
    }

    static bool sameShape(const AutoCropBars &a, const AutoCropBars &b) {
        return std::fabs(a.top - b.top) <= kSameShape && std::fabs(a.left - b.left) <= kSameShape;
    }

    void rememberShape(const AutoCropBars &shape, double frameAspect) {
        for (const AutoCropBars &known : trustedShapes) {
            if (sameShape(known, shape)) return;
        }
        if (trustedShapes.size() >= 6) trustedShapes.erase(trustedShapes.begin());
        trustedShapes.push_back(shape);
        host.log("auto crop: trusting picture " + std::to_string(pictureAspect(shape, frameAspect)) +
            ":1 for quick returns");
    }

    void check(Clock::time_point now) {
        // Once locked, a grab every 30 s that can only loosen the crop: a film that opens up to a
        // taller picture after the learning minute (IMAX sequences) gets those scenes back uncut,
        // while a dark or black frame can't tighten anything.
        const bool loosenOnly = isLocked && !variableAspect;
        // fork:linux - Windows 93ddc8c4. The fast window starts with the file's first frame (set
        // below), not with the request.
        const bool quickFast = quick && !isSettled &&
            (quickFastUntil == Clock::time_point{} || now < quickFastUntil);
        // Variable-aspect films are checked every second, so a return to a shape already trusted
        // (two agreeing grabs, see below) takes about two seconds.
        nextCheckAt = now + (loosenOnly ? std::chrono::milliseconds(30000)
            : quickFast ? kQuickFastInterval
            : quick ? kQuickInterval
            : variableAspect ? kVariableInterval : std::chrono::milliseconds(3000));
        // The re-measure after zooming out for an IMAX scene: a dark or unjudgeable grab tries again
        // in a second rather than leaving the opened-up crop on screen for the locked film's 30 s.
        if (reopenPending) nextCheckAt = now + kVariableInterval;
        if (host.pausedOrSeeking()) {
            nextCheckAt = now + (quickFast ? kQuickFastInterval
                : quick ? kQuickInterval : std::chrono::milliseconds(1000));
            return;
        }
        const double frameWidth = host.displayWidth();
        const double frameHeight = host.displayHeight();
        if (frameWidth <= 0.0 || frameHeight <= 0.0) return;
        if (quick && quickFastUntil == Clock::time_point{}) quickFastUntil = now + kQuickFastWindow;

        // A film too dark to ever give 20 usable frames still stops grabbing after ~2 minutes,
        // keeping whatever it has applied by then.
        // fork:linux - the 100 ms grabs of a quick start don't count: they would spend the budget in
        // four seconds.
        if (!loosenOnly && !variableAspect && !quickFast && ++attempts > 40) {
            isLocked = true;
            host.log("auto crop: too few usable frames, locked as applied");
            return;
        }
        AutoCropBars measured, raw;
        int64_t grabWidth = 0, grabHeight = 0;
        if (!host.capture(measured, raw, grabWidth, grabHeight, quick ? kQuickMinimumBar : kDefaultMinimumBar)) {
            return; // unjudgeable frame: keep whatever is applied
        }
        bool openedUpTopBottom = false, openedUpSides = false;
        const AutoCropBars bars = barsOfFullFrame(measured, raw, grabWidth, grabHeight,
            openedUpTopBottom, openedUpSides);
        if (openedUpTopBottom || openedUpSides) {
            // Picture has filled the strip of bar left inside the crop: the frame opened up past
            // what is cropped (an IMAX scene), and a cropped grab can't say how far. The strip is
            // only a few rows, so one frame of compression ringing can look the same: a second
            // grab a moment later has to agree before anything changes.
            if (!openSuspect) {
                openSuspect = true;
                nextCheckAt = now + std::chrono::milliseconds(250);
                return;
            }
            openSuspect = false;
            // Zoom out on that axis now; the next grab sees the whole frame and measures the new
            // bars (see reopenPending for what it decides).
            AutoCropBars opened = appliedBars;
            if (openedUpTopBottom) opened.top = opened.bottom = 0.0;
            if (openedUpSides) opened.left = opened.right = 0.0;
            host.log(std::string("auto crop: picture opened up past the crop (") +
                (openedUpTopBottom && openedUpSides ? "all edges" : openedUpTopBottom ? "top/bottom" : "sides") +
                "), zooming out to re-measure");
            reopenPending = !variableAspect;
            reopenFrom = appliedBars;
            apply(opened, now);
            nextCheckAt = now + std::chrono::milliseconds(500);
            return;
        }
        openSuspect = false;
        const double frameAspect = frameWidth / frameHeight;
        const double visibleWidth = 1.0 - bars.left - bars.right;
        const double visibleHeight = 1.0 - bars.top - bars.bottom;
        const double visibleAspect = frameAspect * visibleWidth / visibleHeight;
        // Too little picture, or wider than any film: a dark scene rather than bars.
        if (visibleWidth * visibleHeight < 0.40 || visibleAspect > 2.9) {
            host.log("auto crop: check " + std::to_string(attempts) + " ignored as a dark scene (picture " +
                std::to_string(visibleAspect) + ":1)");
            return;
        }
        if (reopenPending) {
            // The first whole-frame grab after the picture opened up past the crop. A clearly
            // taller picture (an IMAX scene) makes the film variable-aspect: checked every second
            // from now on. Bars within a couple of percent of the old crop mean that crop was a
            // few rows too tight: it is loosened to what this grab shows and the film keeps its
            // lock, instead of paying for a grab a second for the rest of it.
            reopenPending = false;
            const AutoCropBars &from = reopenFrom;
            if (bars.top + 0.02 < from.top || bars.left + 0.02 < from.left) {
                variableAspect = true;
                isLocked = false;
                // loosenOnly and the next check's time were decided for the locked film above.
                nextCheckAt = now + kVariableInterval;
                host.log("auto crop: variable aspect ratio (picture " + std::to_string(visibleAspect) +
                    ":1 past the crop), checking continuously");
            } else {
                AutoCropBars loosened = from;
                loosened.top = loosened.bottom = std::min(from.top, bars.top);
                loosened.left = loosened.right = std::min(from.left, bars.left);
                host.log("auto crop: crop was slightly tight, loosened to top/bottom " +
                    std::to_string(loosened.top * 100.0) + "% sides " + std::to_string(loosened.left * 100.0) + "%");
                history.clear();
                history.push_back({now, loosened});
                apply(loosened, now);
                return;
            }
        }
        if (loosenOnly && !variableAspect) {
            // A clear margin, so a frame that differs by a row or two doesn't nudge the crop.
            if (bars.top + 0.01 < appliedBars.top || bars.left + 0.01 < appliedBars.left) {
                AutoCropBars loosened = appliedBars;
                loosened.top = loosened.bottom = std::min(loosened.top, bars.top);
                loosened.left = loosened.right = std::min(loosened.left, bars.left);
                host.log("auto crop: taller picture seen after lock (" + std::to_string(visibleAspect) +
                    ":1), loosening crop");
                apply(loosened, now);
            }
            return;
        }

        // A film whose picture keeps changing shape while learning is variable-aspect (IMAX).
        if (!isLocked && !variableAspect) {
            if (referenceAspect <= 0.0) {
                referenceAspect = visibleAspect;
            } else if (std::fabs(visibleAspect / referenceAspect - 1.0) > 0.15 && ++aspectChanges >= 3) {
                variableAspect = true;
                host.log("auto crop: variable aspect ratio (" + std::to_string(visibleAspect) + " vs " +
                    std::to_string(referenceAspect) + "), checking continuously");
            }
        }

        host.log("auto crop: check " + std::to_string(attempts) + " bars top/bottom " +
            std::to_string(bars.top * 100.0) + "% sides " + std::to_string(bars.left * 100.0) +
            "% (picture " + std::to_string(visibleAspect) + ":1" +
            (knownShape(bars, frameAspect) ? "" : ", unusual shape") + ")");
        history.push_back({now, bars});
        // A logo or intro shown full frame before the film (0% bars) would otherwise stay in the
        // history and, through the smallest-bars rule below, hold the crop at nothing for the
        // whole film. When the latest kStableSamples checks agree with each other on bars clearly
        // larger than anything older, the picture has settled into a new shape: the older samples
        // belong to something else and are forgotten. Bars shrinking (a taller picture appearing)
        // never does this, so the protection for opening-up scenes stays. Bars are symmetric, so
        // top/left stand for all four edges.
        // Only for the opening: the samples forgotten must all come from the first kOpeningWindow
        // of learning, and the new shape must be a usual film shape. Otherwise a long dark scene in
        // a 16:9 show (four agreeing checks of dark edges) would throw away the full-frame samples
        // that keep it uncropped.
        if (!variableAspect && history.size() > kStableSamples &&
            history[history.size() - kStableSamples - 1].at - history.front().at <= kOpeningWindow &&
            knownShape(bars, frameAspect)) {
            const size_t firstRecent = history.size() - kStableSamples;
            double recentTopMin = 1.0, recentTopMax = 0.0, recentLeftMin = 1.0, recentLeftMax = 0.0;
            double olderTopMin = 1.0, olderLeftMin = 1.0;
            for (size_t i = 0; i < history.size(); ++i) {
                const AutoCropBars &b = history[i].bars;
                if (i >= firstRecent) {
                    recentTopMin = std::min(recentTopMin, b.top);
                    recentTopMax = std::max(recentTopMax, b.top);
                    recentLeftMin = std::min(recentLeftMin, b.left);
                    recentLeftMax = std::max(recentLeftMax, b.left);
                } else {
                    olderTopMin = std::min(olderTopMin, b.top);
                    olderLeftMin = std::min(olderLeftMin, b.left);
                }
            }
            const bool settled = recentTopMax - recentTopMin <= kQuickTolerance &&
                recentLeftMax - recentLeftMin <= kQuickTolerance;
            const bool larger = recentTopMin > olderTopMin + 0.01 || recentLeftMin > olderLeftMin + 0.01;
            if (settled && larger) {
                host.log("auto crop: picture settled on larger bars, forgetting " + std::to_string(firstRecent) +
                    " earlier check(s)");
                history.erase(history.begin(), history.begin() + (std::ptrdiff_t)firstRecent);
            }
        }
        // Learning keeps every sample; continuous checking trusts only the last few seconds.
        if (variableAspect) {
            while (!history.empty() && now - history.front().at > std::chrono::seconds(8)) history.pop_front();
            // Back to a shape this film has already held (the 2.39 scenes between IMAX ones): two
            // agreeing grabs are enough to zoom back in, instead of five seconds of history. Only
            // zooming in goes through here; zooming out is never held back anyway.
            if (history.size() >= 2) {
                const AutoCropBars &previous = history[history.size() - 2].bars;
                for (const AutoCropBars &shape : trustedShapes) {
                    const bool zoomsIn = shape.top > appliedBars.top + kSameShape ||
                        shape.left > appliedBars.left + kSameShape;
                    if (!zoomsIn || !sameShape(bars, shape) || !sameShape(previous, shape)) continue;
                    host.log("auto crop: back to a shape seen before (picture " +
                        std::to_string(pictureAspect(shape, frameAspect)) + ":1), zooming in");
                    // Older samples (the taller scene) would otherwise pull the crop straight back out.
                    history.erase(history.begin(), history.end() - 2);
                    apply(shape, now);
                    return;
                }
            }
        }
        // The smallest bars seen are the safe estimate: bright pixels prove picture is there,
        // while a dark scene can only ever make bars look bigger.
        AutoCropBars smallest{1.0, 1.0, 1.0, 1.0};
        for (const Sample &sample : history) {
            smallest.top = std::min(smallest.top, sample.bars.top);
            smallest.bottom = std::min(smallest.bottom, sample.bars.bottom);
            smallest.left = std::min(smallest.left, sample.bars.left);
            smallest.right = std::min(smallest.right, sample.bars.right);
        }
        // A film shape (see kKnownRatios) is trusted after three samples over five seconds;
        // anything else is more likely a scene that happens to be dark at the edges, so it needs
        // twice the samples over seven seconds (variable-aspect history only keeps eight).
        const bool knownTarget = knownShape(smallest, frameAspect);
        bool ready = knownTarget
            ? history.size() >= 3 && now - history.front().at >= std::chrono::seconds(5)
            : history.size() >= 6 && now - history.front().at >= std::chrono::seconds(7);
        if (quick && !variableAspect) {
            // The trailer rule: the last four samples agree to within 1.5% of the frame, and the
            // crop is the smallest of those four. A trailer is two minutes long; five seconds of
            // learning was most of what someone watched of it zoomed out.
            ready = false;
            smallest = AutoCropBars{1.0, 1.0, 1.0, 1.0};
            // fork:linux - Windows 93ddc8c4. Faster still, since the hero keeps its artwork up until
            // this settles: the first grab of a trailer already measures its bars exactly, so two
            // grabs ~100 ms apart that agree on a usual film shape with bars are enough. An odd
            // shape, more likely a dark scene, still waits for the four. No bars never locks this
            // way (see below), as a full-frame studio card often comes before a scope trailer.
            const size_t count = history.size();
            if (count >= 2) {
                const AutoCropBars &last = history[count - 1].bars;
                const AutoCropBars &previous = history[count - 2].bars;
                if (sameShape(last, previous) && (last.top > 0.0 || last.left > 0.0) &&
                    knownShape(last, frameAspect)) {
                    smallest.top = smallest.bottom = std::min(last.top, previous.top);
                    smallest.left = smallest.right = std::min(last.left, previous.left);
                    ready = true;
                }
            }
            if (!ready && history.size() >= kQuickSamples) {
                AutoCropBars largest{};
                for (auto it = history.end() - (std::ptrdiff_t)kQuickSamples; it != history.end(); ++it) {
                    smallest.top = std::min(smallest.top, it->bars.top);
                    smallest.left = std::min(smallest.left, it->bars.left);
                    largest.top = std::max(largest.top, it->bars.top);
                    largest.left = std::max(largest.left, it->bars.left);
                }
                smallest.bottom = smallest.top;
                smallest.right = smallest.left;
                ready = largest.top - smallest.top <= kQuickTolerance && largest.left - smallest.left <= kQuickTolerance;
            }
            // Not settled: the newest sample may still zoom out (the block below never zooms in).
            if (!ready) smallest = history.back().bars;
        }
        // The trailer rule above may have replaced smallest: judge the shape actually applied.
        const bool knownApplied = knownShape(smallest, frameAspect);
        AutoCropBars target = smallest;
        if (!ready) {
            // Too little history to zoom in yet, but zooming out is always allowed.
            target.top = std::min(target.top, appliedBars.top);
            target.bottom = std::min(target.bottom, appliedBars.bottom);
            target.left = std::min(target.left, appliedBars.left);
            target.right = std::min(target.right, appliedBars.right);
        }
        // Quick decides once; the 30 s loosen-only checks still give a trailer that opens up to a
        // taller picture its scenes back.
        if (!variableAspect && (++learnChecks >= 20 || quick) && ready) {
            isLocked = true;
            host.log("auto crop: bars locked top/bottom " + std::to_string(smallest.top * 100.0) + "% sides " +
                std::to_string(smallest.left * 100.0) + "%, frame checks stopped");
        }
        // A film shape that passed the full wait becomes one the fast path above can return to.
        if (ready && knownApplied && (target.top > 0.0 || target.left > 0.0)) rememberShape(target, frameAspect);
        apply(target, now);
        // fork:linux - Windows 93ddc8c4. The hero may show the trailer once the crop is locked, or
        // once two grabs agree there are no bars: that one isn't locked (a scope picture may follow a
        // full-frame card, and the four-sample rule above can still crop it), but there is nothing
        // to wait for now.
        if (quick && !settleWanted) {
            const size_t count = history.size();
            const bool noBars = count >= 2 && target.top <= 0.0 && target.left <= 0.0 &&
                history[count - 1].bars.top <= 0.0 && history[count - 1].bars.left <= 0.0 &&
                history[count - 2].bars.top <= 0.0 && history[count - 2].bars.left <= 0.0;
            settleWanted = isLocked || noBars;
        }
        // A crop that changed is only on screen at the next reconfig, which settles it instead
        // (videoReconfig); one that didn't (no bars, or already applied) is there now.
        if (settleWanted && panscanHoldUntil == Clock::time_point{}) isSettled = true;
    }

    // Trims the bars off the frame itself with video-crop; updatePanscan then places what is left
    // in the window. Cropping (rather than video-zoom alone) keeps the video rectangle on screen,
    // which is what subtitles are placed in, and lets mpv re-fit on window resizes by itself.
    //
    // screenshot-raw returns the frame after video-crop, so a crop flush with the picture would
    // leave no way to see it open up (an IMAX scene). kEdgeStrip of each bar is therefore left
    // inside the crop: it is black while the bars are there, and picture appearing in it is what
    // barsOfFullFrame reports as opened up. On screen it would be a thin black line along the
    // picture; updatePanscan's video-zoom pushes it just off screen.
    void apply(const AutoCropBars &bars, Clock::time_point now) {
        const int64_t frameWidth = host.frameWidth();
        const int64_t frameHeight = host.frameHeight();
        if (frameWidth <= 0 || frameHeight <= 0) return;
        AutoCropBars trim;
        trim.top = trim.bottom = std::max(0.0, bars.top - kEdgeStrip);
        trim.left = trim.right = std::max(0.0, bars.left - kEdgeStrip);
        const int64_t x = (int64_t)std::llround(frameWidth * trim.left);
        const int64_t y = (int64_t)std::llround(frameHeight * trim.top);
        const int64_t width = frameWidth - 2 * x;
        const int64_t height = frameHeight - 2 * y;
        if (width <= 0 || height <= 0) return;
        const std::string crop = (x == 0 && y == 0) ? std::string()
            : std::to_string(width) + "x" + std::to_string(height) + "+" + std::to_string(x) + "+" + std::to_string(y);
        appliedBars = bars;
        appliedTrim = trim;
        if (crop == applied) return;
        applied = crop;
        appliedFrameWidth = frameWidth;
        appliedFrameHeight = frameHeight;
        // Until the reconfig that puts this crop on screen; the timeout covers one that never comes.
        panscanHoldUntil = now + std::chrono::milliseconds(1000);
        host.setCrop(crop);
        host.log("auto crop: video-crop=" + (crop.empty() ? std::string("none") : crop) + " for bars top/bottom " +
            std::to_string(bars.top * 100.0) + "% sides " + std::to_string(bars.left * 100.0) + "% of " +
            std::to_string(frameWidth) + "x" + std::to_string(frameHeight));
    }

    // Bars measured on a grab, as fractions of the full frame. Whether screenshot-raw returns
    // the frame before or after video-crop isn't something to rely on, so it is told apart by
    // size: a grab the size of the applied crop shows only what is left, and its bars are added
    // to the ones already trimmed. In a cropped grab the strip of bar left inside the crop (see
    // apply) is too thin to count as a bar, so it reads as no bar and maps back to the applied
    // bars; when picture fills it instead, the axis is reported as opened up.
    AutoCropBars barsOfFullFrame(const AutoCropBars &measured, const AutoCropBars &raw,
                                 int64_t grabWidth, int64_t grabHeight,
                                 bool &openedUpTopBottom, bool &openedUpSides) const {
        openedUpTopBottom = openedUpSides = false;
        if (applied.empty() || appliedFrameWidth <= 0 || appliedFrameHeight <= 0) return measured;
        const AutoCropBars &trim = appliedTrim;
        const double croppedWidth = appliedFrameWidth * (1.0 - 2.0 * trim.left);
        const double croppedHeight = appliedFrameHeight * (1.0 - 2.0 * trim.top);
        const bool grabIsCropped = std::llabs(grabWidth - (int64_t)std::llround(croppedWidth)) <= 2 &&
            std::llabs(grabHeight - (int64_t)std::llround(croppedHeight)) <= 2 &&
            (grabWidth != appliedFrameWidth || grabHeight != appliedFrameHeight);
        if (!grabIsCropped) return measured;
        const double keptHeight = 1.0 - 2.0 * trim.top;
        const double keptWidth = 1.0 - 2.0 * trim.left;
        // Each strip is about kEdgeStrip of the frame; under half of it still black means picture
        // has moved into it.
        const double stripTop = appliedBars.top - trim.top;
        const double stripLeft = appliedBars.left - trim.left;
        if (trim.top > 0.0 && raw.top * keptHeight < stripTop * 0.5) openedUpTopBottom = true;
        if (trim.left > 0.0 && raw.left * keptWidth < stripLeft * 0.5) openedUpSides = true;
        AutoCropBars full;
        full.top = full.bottom = trim.top + std::max(measured.top * keptHeight, stripTop);
        full.left = full.right = trim.left + std::max(measured.left * keptWidth, stripLeft);
        return full;
    }
};
