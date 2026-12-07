// Auto crop (auto_crop.h): the learning, edge-strip and fit rules against a scripted host, then the production capture
// and video-crop helpers with real libmpv on a letterboxed still image. Null outputs: never
// creates a window, initializes GTK/JNI, accesses the network, or opens an audio device.
#include "auto_crop.h"
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <functional>
#include <iostream>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
using Clock = LinuxAutoCrop::Clock;
using namespace std::chrono_literals;

void require(bool condition, const std::string &message) {
    if (!condition) throw std::runtime_error(message);
}

// A packed 4-byte frame: grey picture between rows/columns, black bars elsewhere.
std::vector<uint8_t> frame(int width, int height, int top, int bottom, int left, int right, uint8_t picture = 128) {
    std::vector<uint8_t> data(size_t(width) * height * 4, 0);
    for (int y = top; y < height - bottom; ++y)
        for (int x = left; x < width - right; ++x)
            std::memset(&data[(size_t(y) * width + x) * 4], picture, 3);
    return data;
}

void testDetection() {
    AutoCropBars bars, raw;
    auto scope = frame(1920, 1080, 140, 140, 0, 0);
    require(detectAutoCropBars(scope.data(), 1920, 1080, 1920 * 4, 4, bars, raw), "letterbox judged");
    require(std::abs(bars.top - 140.0 / 1080) < 1e-9 && bars.bottom == bars.top && bars.left == 0.0, "letterbox bars");

    // A channel logo in the bottom bar is tolerated; uneven bars keep only what both sides share.
    auto logo = frame(1920, 1080, 140, 160, 0, 0);
    for (int x = 1700; x < 1720; ++x) std::memset(&logo[(size_t(1050) * 1920 + x) * 4], 255, 3);
    require(detectAutoCropBars(logo.data(), 1920, 1080, 1920 * 4, 4, bars, raw), "logo frame judged");
    require(std::abs(bars.top - 140.0 / 1080) < 1e-9 && bars.bottom == bars.top, "symmetric bars, logo ignored");

    auto pillar = frame(1920, 1080, 0, 0, 240, 240);
    require(detectAutoCropBars(pillar.data(), 1920, 1080, 1920 * 4, 4, bars, raw), "pillarbox judged");
    require(bars.top == 0.0 && std::abs(bars.left - 240.0 / 1920) < 1e-9, "pillarbox bars");

    auto hairline = frame(1920, 1080, 4, 4, 0, 0);
    require(detectAutoCropBars(hairline.data(), 1920, 1080, 1920 * 4, 4, bars, raw) && bars.top == 0.0, "hairlines dropped");
    require(std::abs(raw.top - 4.0 / 1080) < 1e-9, "raw keeps the hairline (the edge strip)");

    // A bar the default floor drops but the quick decision keeps: 10 rows of 1080 is 0.93% - over
    // kQuickMinimumBar, under kDefaultMinimumBar - the title-card line a YouTube trailer bakes in.
    auto thin = frame(1920, 1080, 10, 10, 0, 0);
    require(detectAutoCropBars(thin.data(), 1920, 1080, 1920 * 4, 4, bars, raw) && bars.top == 0.0,
        "the default floor still drops a 0.9% bar");
    require(detectAutoCropBars(thin.data(), 1920, 1080, 1920 * 4, 4, bars, raw, kQuickMinimumBar) &&
        std::abs(bars.top - 10.0 / 1080) < 1e-9, "the quick floor trims it");

    auto black = frame(1920, 1080, 0, 0, 0, 0, 0);
    require(!detectAutoCropBars(black.data(), 1920, 1080, 1920 * 4, 4, bars, raw), "a black frame is not judged");
}

// Scripted host. `scene` is what the full frame shows; a grab is cut down to the last video-crop
// set, as screenshot-raw does, so the strip of bar left inside the crop is seen as mpv would.
struct FakeHost : LinuxAutoCrop::Host {
    AutoCropBars scene;
    bool judged = true;
    bool paused = false;
    std::string title = "film.mkv";
    double window[2] = {1920, 1080};
    std::vector<std::string> crops;
    std::vector<std::pair<std::string, std::string>> properties;
    int captures = 0;
    bool pausedOrSeeking() override { return paused; }
    double displayWidth() override { return 1920; }
    double displayHeight() override { return 1080; }
    int64_t frameWidth() override { return 1920; }
    int64_t frameHeight() override { return 1080; }
    double windowWidth() override { return window[0]; }
    double windowHeight() override { return window[1]; }
    bool capture(AutoCropBars &out, AutoCropBars &raw, int64_t &width, int64_t &height,
                 double minimumBar = kDefaultMinimumBar) override {
        ++captures;
        int64_t x = 0, y = 0;
        width = 1920;
        height = 1080;
        if (!crops.empty() && !crops.back().empty()) {
            long long w = 0, h = 0, cx = 0, cy = 0;
            std::sscanf(crops.back().c_str(), "%lldx%lld+%lld+%lld", &w, &h, &cx, &cy);
            width = w;
            height = h;
            x = cx;
            y = cy;
        }
        // Rows/columns of bar left inside the grab, as fractions of the grab.
        raw.top = raw.bottom = std::max(0.0, scene.top * 1080 - double(y)) / double(height);
        raw.left = raw.right = std::max(0.0, scene.left * 1920 - double(x)) / double(width);
        out = raw;
        if (out.top < minimumBar) out.top = out.bottom = 0.0;
        if (out.left < minimumBar) out.left = out.right = 0.0;
        return judged;
    }
    void setCrop(const std::string &crop) override { crops.push_back(crop); }
    void setProperty(const char *name, const std::string &value) override { properties.emplace_back(name, value); }
    std::string last(const std::string &name) const {
        for (auto it = properties.rbegin(); it != properties.rend(); ++it)
            if (it->first == name) return it->second;
        return {};
    }
    bool titleTaggedImax() override { return title.find("imax") != std::string::npos; }
    void log(const std::string &) override {}
};

AutoCropBars letterbox(double fraction) {
    AutoCropBars bars;
    bars.top = bars.bottom = fraction;
    return bars;
}

// Ticks every 100 ms like the bridge's event loop, for `duration`. A new crop reaches the screen
// at the next tick, as mpv's video reconfig does.
void run(LinuxAutoCrop &crop, Clock::time_point &now, Clock::duration duration,
         const std::function<void()> &each = {}) {
    std::string shown = crop.appliedCrop();
    for (const auto end = now + duration; now < end; now += 100ms) {
        if (each) each();
        if (crop.appliedCrop() != shown) {
            shown = crop.appliedCrop();
            crop.videoReconfig(now);
        }
        crop.tick(now);
    }
}

// 140-row bars on 1080 (a 2.40:1 film) keep a 0.6% strip of each bar inside the crop.
const std::string kScope = "1920x812+0+134";

void testLearningAppliesThenLocks() {
    FakeHost host;
    host.scene = letterbox(140.0 / 1080);
    LinuxAutoCrop crop(host);
    Clock::time_point now{};
    crop.setEnabled(true, now);
    require(host.last("panscan") == "0.0", "mode 3 starts as Fit");
    run(crop, now, 4s);
    require(host.crops.empty(), "no zoom before 3 samples over 5 s");
    run(crop, now, 4s);
    require(host.crops == std::vector<std::string>{kScope}, "crop applied once learned: " +
        (host.crops.empty() ? std::string("none") : host.crops.back()));
    run(crop, now, 60s);
    require(crop.locked(), "locked after 20 learning checks");
    const int captures = host.captures;
    run(crop, now, 61s);
    require(host.captures == captures + 2, "a locked crop is only re-checked every 30 s: " +
        std::to_string(host.captures - captures) + " grabs in 61 s");
    require(host.crops.size() == 1, "the same crop is not set again");
}

// Mode 4, the hero trailer's: decided once, from grabs 100 ms apart while it is new.
// fork:linux - Windows 93ddc8c4: two agreeing grabs on a usual film shape with bars lock it; the
// crop counts as settled once the frame showing it is on screen (the next video reconfig).
void testQuickDecision() {
    FakeHost host;
    host.scene = letterbox(140.0 / 1080);
    LinuxAutoCrop crop(host);
    Clock::time_point now{};
    crop.setEnabled(true, now, true);
    require(host.last("panscan") == "1.0", "mode 4 always fills");
    require(!crop.settled(), "a quick crop starts unsettled");
    run(crop, now, 200ms); // grabs at 0 and 100 ms
    require(host.captures == 2, "a grab every 100 ms: " + std::to_string(host.captures));
    require(host.crops == std::vector<std::string>{kScope}, "two agreeing 2.40 grabs crop at once");
    require(crop.locked(), "quick decides once");
    require(!crop.settled(), "not settled before the cropped frame is on screen");
    crop.videoReconfig(now); // the cropped frame reaches the screen
    require(crop.settled(), "settled once the crop is on screen");
    const int captures = host.captures;
    run(crop, now, 2s);
    require(host.captures == captures + 1, "a locked quick crop is only re-checked every 30 s: " +
        std::to_string(host.captures - captures) + " grabs in 2 s");
    require(host.crops.size() == 1 && crop.settled(), "and keeps its crop");

    // Samples that disagree by more than 1.5% of the frame (both odd shapes, so the two-grab rule
    // never applies) do not zoom in until they settle; four agreeing ones then decide.
    FakeHost shifting;
    LinuxAutoCrop unsettled(shifting);
    Clock::time_point later{};
    unsettled.setEnabled(true, later, true);
    int ticks = 0;
    run(unsettled, later, 3s, [&] { shifting.scene = letterbox(ticks++ % 2 ? 0.065 : 0.085); });
    require(shifting.crops.empty() && !unsettled.locked() && !unsettled.settled(), "unsettled samples never zoom in");
    shifting.scene = letterbox(0.075);
    run(unsettled, later, 2s);
    require(!shifting.crops.empty() && unsettled.locked(), "settled samples decide");

    // Leaving the mode forgets it: the next plain Auto Crop takes its usual five seconds.
    FakeHost plain;
    plain.scene = letterbox(140.0 / 1080);
    LinuxAutoCrop again(plain);
    Clock::time_point start{};
    again.setEnabled(true, start, true);
    again.setEnabled(false, start);
    again.setEnabled(true, start);
    run(again, start, 4s);
    require(plain.crops.empty(), "mode 3 keeps its learning time after mode 4");
    require(again.settled(), "mode 3 has nothing to wait for");
}

// fork:linux - Windows 93ddc8c4. An odd shape (2.09:1, more likely a dark scene than bars) is not
// trusted on two grabs: it still needs the four agreeing samples.
void testQuickOddShapeNeedsFourSamples() {
    FakeHost host;
    host.scene = letterbox(0.075);
    LinuxAutoCrop crop(host);
    Clock::time_point now{};
    crop.setEnabled(true, now, true);
    run(crop, now, 300ms); // grabs at 0, 100 and 200 ms
    require(host.captures == 3 && host.crops.empty() && !crop.settled(), "no crop on three grabs of an odd shape");
    run(crop, now, 100ms); // the fourth
    require(host.crops.size() == 1 && crop.locked(), "four agreeing samples decide: " +
        (host.crops.empty() ? std::string("none") : host.crops.back()));
    require(!crop.settled(), "not before the cropped frame is on screen");
    crop.videoReconfig(now);
    require(crop.settled(), "settled once the crop is on screen");
}

// fork:linux - Windows 93ddc8c4. Two grabs agreeing there are no bars settle at once without locking
// (a full-frame studio card often comes before a scope trailer), and the scope picture after it is
// still cropped.
void testQuickNoBarsSettlesWithoutLocking() {
    FakeHost host;
    host.scene = AutoCropBars{};
    LinuxAutoCrop crop(host);
    Clock::time_point now{};
    crop.setEnabled(true, now, true);
    run(crop, now, 100ms);
    require(!crop.settled(), "one grab is not enough");
    run(crop, now, 100ms);
    require(crop.settled() && !crop.locked() && host.crops.empty(), "two no-bar grabs settle, unlocked");
    host.scene = letterbox(140.0 / 1080);
    run(crop, now, 1s);
    require(crop.appliedCrop() == kScope && crop.locked(), "a scope picture after the card is still cropped: " +
        crop.appliedCrop());
    require(crop.settled(), "stays settled");
}

// fork:linux - Windows 93ddc8c4. The 100 ms grabs last 3 s from the first frame, then 400 ms; they
// don't count toward the 40-grab budget of a film too dark to judge.
void testQuickFastWindowEnds() {
    FakeHost host;
    LinuxAutoCrop crop(host);
    Clock::time_point now{};
    crop.setEnabled(true, now, true);
    // Three odd shapes in turn: no two grabs in a row agree, and any four span 2% of the frame,
    // whether the grabs are one tick or four apart.
    const double odd[] = {0.065, 0.075, 0.085};
    int ticks = 0;
    const auto shifting = [&] { host.scene = letterbox(odd[ticks++ % 3]); };
    run(crop, now, 3s, shifting);
    require(host.captures == 30, "a grab every 100 ms for 3 s: " + std::to_string(host.captures));
    run(crop, now, 2s, shifting);
    require(host.captures == 35, "then every 400 ms: " + std::to_string(host.captures - 30) + " grabs in 2 s");
    // 25 more counted grabs: past 40 had the fast ones counted.
    run(crop, now, 10s, shifting);
    require(!crop.locked(), "the fast grabs did not spend the budget");
    require(!crop.settled() && host.crops.empty(), "never settled on disagreeing samples");

    // Paused before the first frame: the window has not started yet.
    FakeHost paused;
    paused.scene = letterbox(140.0 / 1080);
    paused.paused = true;
    LinuxAutoCrop waiting(paused);
    Clock::time_point start{};
    waiting.setEnabled(true, start, true);
    run(waiting, start, 5s);
    require(paused.captures == 0, "no grabs while paused");
    paused.paused = false;
    run(waiting, start, 300ms);
    require(waiting.settled() && paused.crops == std::vector<std::string>{kScope}, "fast after a late start");
}

void testDarkScenesNeverTighten() {
    FakeHost host;
    host.scene = letterbox(140.0 / 1080);
    LinuxAutoCrop crop(host);
    Clock::time_point now{};
    crop.setEnabled(true, now);
    run(crop, now, 8s);
    require(crop.appliedCrop() == kScope, "learned crop");
    host.scene = letterbox(0.35); // mostly black: under 40% picture
    run(crop, now, 10s);
    require(crop.appliedCrop() == kScope, "a dark scene is not taken for bars");
    host.judged = false; // fade to black
    run(crop, now, 10s);
    require(crop.appliedCrop() == kScope, "an unjudgeable frame keeps the crop");
}

// Cropped grabs keep the learned crop; an IMAX scene after the lock fills the strip of bar left
// inside the crop, which zooms out, re-measures, makes the film variable-aspect, and the return
// to 2.40 zooms back in within about two seconds.
void testImaxSceneOpensUpAndReturns() {
    FakeHost host;
    host.scene = letterbox(140.0 / 1080);
    LinuxAutoCrop crop(host);
    Clock::time_point now{};
    crop.setEnabled(true, now);
    run(crop, now, 70s);
    require(crop.locked() && crop.appliedCrop() == kScope, "cropped grabs keep the learned crop");
    host.scene = letterbox(60.0 / 1080); // 2.00:1
    run(crop, now, 32s);
    require(crop.variable() && !crop.locked(), "the IMAX scene makes the film variable-aspect");
    require(crop.appliedCrop() == "1920x972+0+54", "opened up to the taller picture: " + crop.appliedCrop());
    host.scene = letterbox(140.0 / 1080);
    const auto back = now;
    bool quickReturn = false;
    run(crop, now, 10s, [&] {
        if (crop.appliedCrop() == kScope && now - back <= 3s) quickReturn = true;
    });
    require(quickReturn, "a trusted shape zooms back in within about two seconds");
    // A grab through the IMAX crop measures the bars a fraction of a row off (whole pixels), and the
    // history then settles on that: within a row of the 2.40 crop (CI run 47646304852 saw +0+133).
    long long width = 0, height = 0, x = 0, y = 0;
    std::sscanf(crop.appliedCrop().c_str(), "%lldx%lld+%lld+%lld", &width, &height, &x, &y);
    require(width == 1920 && y >= 133 && y <= 135, "back on the 2.40 crop: " + crop.appliedCrop());
}

// A crop a few rows too tight is loosened once and the film keeps its lock.
void testSlightlyTightCropLoosens() {
    FakeHost host;
    host.scene = letterbox(140.0 / 1080);
    LinuxAutoCrop crop(host);
    Clock::time_point now{};
    crop.setEnabled(true, now);
    run(crop, now, 70s);
    require(crop.locked(), "locked");
    host.scene = letterbox(125.0 / 1080);
    run(crop, now, 32s);
    require(crop.locked() && !crop.variable(), "still locked, not variable-aspect");
    require(crop.appliedCrop() == "1920x842+0+119", "loosened to the bars seen: " + crop.appliedCrop());
}

// A studio logo shown full frame before the film no longer holds the crop at nothing.
void testOpeningLogoIsForgotten() {
    FakeHost host;
    host.scene = AutoCropBars{};
    LinuxAutoCrop crop(host);
    Clock::time_point now{};
    crop.setEnabled(true, now);
    run(crop, now, 8s);
    require(host.crops.empty(), "the logo is not cropped");
    host.scene = letterbox(140.0 / 1080);
    run(crop, now, 14s);
    require(crop.appliedCrop() == kScope, "the film's bars replace the logo's samples: " + crop.appliedCrop());
}

// Fill on a window narrower than the picture, Fit on a wider one; video-zoom hides the strips.
void testPanscanFitsWindow() {
    FakeHost host;
    host.scene = letterbox(140.0 / 1080);
    LinuxAutoCrop crop(host);
    Clock::time_point now{};
    crop.setEnabled(true, now);
    run(crop, now, 8s);
    require(crop.appliedCrop() == kScope, "learned crop");
    // The crop keeps 0.6% of each bar: mpv scales the cropped frame by its height, and the picture
    // wants to be scaled by its own (both limit here), so video-zoom is their ratio (log2).
    const double cropped = 1.0 - 2.0 * (140.0 / 1080 - 0.006);
    const double picture = 1.0 - 2.0 * (140.0 / 1080);
    const double stripZoom = std::log2(cropped / picture);
    // 16:9 window, 2.40 picture: fill.
    require(crop.appliedPanscan() == 1.0 && host.last("panscan") == "1.000", "16:9 window fills");
    require(std::abs(crop.appliedZoom() - stripZoom) < 1e-4,
        "video-zoom hides the strips: " + host.last("video-zoom"));
    // A window wider than the picture (2.76): Fit, nothing cut.
    host.window[0] = 2760;
    host.window[1] = 1000;
    run(crop, now, 1s);
    require(crop.appliedPanscan() == 0.0 && host.last("panscan") == "0.000", "a wider window fits");
    require(std::abs(crop.appliedZoom() - stripZoom) < 1e-4, "fit zoom: " + host.last("video-zoom"));
    // Another resize mode takes the zoom away.
    crop.setEnabled(false, now);
    require(crop.appliedZoom() == 0.0 && host.last("video-zoom") == "0", "zoom cleared");
}

void testDisableAndNewFileClearTheCrop() {
    FakeHost host;
    host.scene = letterbox(140.0 / 1080);
    LinuxAutoCrop crop(host);
    Clock::time_point now{};
    crop.setEnabled(true, now);
    run(crop, now, 8s);
    require(!crop.appliedCrop().empty(), "learned crop");
    crop.fileLoaded(now);
    require(crop.appliedCrop().empty() && host.crops.back().empty(), "a new file starts uncropped");
    require(crop.appliedPanscan() == 0.0 && crop.appliedZoom() == 0.0, "and un-zoomed");
    run(crop, now, 10s);
    require(!crop.appliedCrop().empty(), "relearned on the new file");
    crop.setEnabled(false, now);
    require(!crop.enabled() && host.crops.back().empty(), "another resize mode removes the crop");
    const int captures = host.captures;
    run(crop, now, 10s);
    require(host.captures == captures, "no grabs while disabled");
}

void testPausedAndImax() {
    FakeHost host;
    host.scene = letterbox(140.0 / 1080);
    host.paused = true;
    LinuxAutoCrop crop(host);
    Clock::time_point now{};
    crop.setEnabled(true, now);
    run(crop, now, 10s);
    require(host.captures == 0, "no grabs while paused or seeking");

    FakeHost imax;
    imax.title = "film.imax.mkv";
    imax.scene = letterbox(140.0 / 1080);
    LinuxAutoCrop variable(imax);
    now = {};
    variable.setEnabled(true, now);
    run(variable, now, 120s);
    require(!variable.locked() && imax.captures > 100, "an IMAX title is checked every second");
}

// --- real libmpv ---------------------------------------------------------------------------

void check(int result, const char *operation) {
    require(result >= 0, std::string(operation) + ": " + mpv_error_string(result));
}

std::string property(mpv_handle *mpv, const char *name) {
    char *value = mpv_get_property_string(mpv, name);
    if (!value) return {};
    std::string result(value);
    mpv_free(value);
    return result;
}

// The bridge's host, minus the Player: same production capture and video-crop helpers.
struct MpvHost : LinuxAutoCrop::Host {
    mpv_handle *mpv;
    explicit MpvHost(mpv_handle *handle) : mpv(handle) {}
    int64_t integer(const char *name, int64_t fallback) {
        int64_t value = fallback;
        return mpv_get_property(mpv, name, MPV_FORMAT_INT64, &value) < 0 ? fallback : value;
    }
    double number(const char *name) {
        double value = 0.0;
        return mpv_get_property(mpv, name, MPV_FORMAT_DOUBLE, &value) < 0 ? 0.0 : value;
    }
    bool pausedOrSeeking() override { return property(mpv, "pause") == "yes" || property(mpv, "seeking") == "yes"; }
    double displayWidth() override { return number("video-params/dw"); }
    double displayHeight() override { return number("video-params/dh"); }
    int64_t frameWidth() override { return integer("video-out-params/w", integer("video-params/w", 0)); }
    int64_t frameHeight() override { return integer("video-out-params/h", integer("video-params/h", 0)); }
    double windowWidth() override { return number("osd-width"); }
    double windowHeight() override { return number("osd-height"); }
    bool capture(AutoCropBars &bars, AutoCropBars &raw, int64_t &width, int64_t &height,
                 double minimumBar = kDefaultMinimumBar) override {
        return captureAutoCropBars(mpv, bars, raw, width, height, minimumBar);
    }
    void setCrop(const std::string &crop) override { setAutoCropVideoCrop(mpv, crop); }
    void setProperty(const char *name, const std::string &value) override {
        mpv_set_property_string(mpv, name, value.c_str());
    }
    bool titleTaggedImax() override { return false; }
    void log(const std::string &line) override { std::cerr << line << '\n'; }
};

void testRealMpv() {
    std::unique_ptr<mpv_handle, decltype(&mpv_terminate_destroy)> owner(mpv_create(), mpv_terminate_destroy);
    mpv_handle *mpv = owner.get();
    require(mpv != nullptr, "mpv_create");
    for (const auto &[name, value] : std::vector<std::pair<const char *, const char *>>{
             {"config", "no"}, {"load-scripts", "no"}, {"ytdl", "no"}, {"vo", "null"}, {"ao", "null"},
             {"audio", "no"}, {"hwdec", "no"}, {"terminal", "no"}, {"idle", "yes"},
             {"image-display-duration", "inf"}}) {
        check(mpv_set_option_string(mpv, name, value), name);
    }
    check(mpv_initialize(mpv), "mpv_initialize");
    // A 2.40:1 grey picture letterboxed into 1920x1080 (140-row black bars), as a binary PPM.
    const auto image = std::filesystem::temp_directory_path() / "nuvio-auto-crop-test.ppm";
    {
        const auto pixels = frame(1920, 1080, 140, 140, 0, 0);
        std::ofstream out(image, std::ios::binary);
        out << "P6\n1920 1080\n255\n";
        for (size_t i = 0; i < pixels.size(); i += 4) out.write(reinterpret_cast<const char *>(&pixels[i]), 3);
        require(bool(out), "write test image");
    }
    const std::string path = image.string();
    const char *load[] = {"loadfile", path.c_str(), nullptr};
    check(mpv_command(mpv, load), "loadfile");
    MpvHost host(mpv);
    LinuxAutoCrop crop(host);
    bool loaded = false;
    const auto deadline = Clock::now() + 30s;
    while (Clock::now() < deadline && crop.appliedCrop().empty()) {
        mpv_event *event = mpv_wait_event(mpv, 0.1);
        require(event->event_id != MPV_EVENT_END_FILE, "test image failed to play");
        const auto now = Clock::now();
        if (event->event_id == MPV_EVENT_FILE_LOADED) {
            loaded = true;
            crop.fileLoaded(now);
            crop.setEnabled(true, now);
        }
        if (event->event_id == MPV_EVENT_PLAYBACK_RESTART) crop.playbackRestart(now);
        if (event->event_id == MPV_EVENT_VIDEO_RECONFIG) crop.videoReconfig(now);
        if (loaded) crop.tick(now);
    }
    require(crop.appliedCrop() == "1920x812+0+134", "real-mpv crop: " + crop.appliedCrop());
    const std::string applied = property(mpv, "video-crop");
    require(applied == "1920x812+0+134", "mpv video-crop property: " + applied);
    crop.setEnabled(false, Clock::now());
    const std::string cleared = property(mpv, "video-crop");
    require(cleared.empty() || cleared.rfind("0x0", 0) == 0, "video-crop cleared: " + cleared);
    std::filesystem::remove(image);
}
} // namespace

int main(int argc, char **argv) {
    try {
        testDetection();
        testLearningAppliesThenLocks();
        testQuickDecision();
        testQuickOddShapeNeedsFourSamples();
        testQuickNoBarsSettlesWithoutLocking();
        testQuickFastWindowEnds();
        testDarkScenesNeverTighten();
        testImaxSceneOpensUpAndReturns();
        testSlightlyTightCropLoosens();
        testOpeningLogoIsForgotten();
        testPanscanFitsWindow();
        testDisableAndNewFileClearTheCrop();
        testPausedAndImax();
        if (!(argc > 1 && std::string(argv[1]) == "--rules-only")) testRealMpv();
    } catch (const std::exception &error) {
        std::cerr << "FAIL: " << error.what() << '\n';
        return 1;
    }
    std::cout << "AUTO_CROP_PASS\n";
    return 0;
}
