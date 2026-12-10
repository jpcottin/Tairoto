#include "engine/engine.h"

#include <android/native_window.h>
#if defined(__ANDROID__)
#include <pthread.h>
#endif

#include <chrono>
#include <future>

#include "core/log.h"
#include "engine/perf_hint.h"
#include "render/renderer.h"

namespace dt {
namespace {
// CLOCK_MONOTONIC (libc++'s steady_clock on Android), the clock System.nanoTime reads: a lease's end
// (NetIn::leaseUntilNs) comes from Kotlin in it.
int64_t nowNs() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch())
        .count();
}
}  // namespace

Engine::Engine() {
    renderer_ = new Renderer();
    thread_ = std::thread([this] { run(); });
}

Engine::~Engine() {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        quit_ = true;
    }
    wake_.notify_all();
    if (thread_.joinable()) thread_.join();
    delete renderer_;
}

void Engine::post(std::function<void()> fn) {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        queue_.push_back(std::move(fn));
    }
    wake_.notify_all();
}

void Engine::runOnThread(std::function<void()> fn) {
    auto done = std::make_shared<std::promise<void>>();
    auto f = done->get_future();
    post([fn = std::move(fn), done] {
        fn();
        done->set_value();
    });
    f.wait();
}

void Engine::setWindow(ANativeWindow* window) {
    if (window) ANativeWindow_acquire(window);
    auto apply = [this, window] {
        // If the engine is already shutting down, drop the acquired handle without attaching.
        if (window && quit_) {
            ANativeWindow_release(window);
            return;
        }
        // The same window again (Android reports every size change): nothing to tear down, the
        // renderer picks the new size up itself. Rebuilding would stall the UI thread for nothing.
        if (window && window == window_) {
            ANativeWindow_release(window);
            updateAudio();
            return;
        }
        if (window_) {
            renderer_->detach();
            ANativeWindow_release(window_);
            window_ = nullptr;
        }
        if (window) {
            window_ = window;
            if (!renderer_->attach(window)) DT_LOGW("renderer attach failed; will retry");
            lastFrameNs_ = 0;
        }
        updateAudio();
    };
    if (window) {
        // Attach asynchronously so Vulkan/swapchain init never blocks the UI thread on startup.
        // Because queue_ is FIFO, any later setWindow(nullptr) waits behind this work before detaching.
        post(std::move(apply));
    } else {
        // Blocks: when the surface goes away the window must be released before
        // the UI thread returns from its callback.
        runOnThread(std::move(apply));
    }
}

void Engine::setMaxFps(int fps) {
    post([this, fps] {
        minFrameNs_ = fps > 0 ? 1'000'000'000LL / fps : 0;
        nextFrameNs_ = 0;
    });
}

void Engine::setSound(float volume) {
    post([this, volume] {
        soundVolume_ = clamp(volume, 0.0f, 1.0f);
        audio_.setVolume(soundVolume_);
        updateAudio();
    });
}

void Engine::updateAudio() {
    bool want = window_ && !paused_ && soundVolume_ > 0;
    if (want && !audio_.playing()) {
        world_.takeSounds();  // what happened while silent is not played late
        audio_.start();
    } else if (!want && audio_.playing()) {
        audio_.stop();
    }
}

void Engine::playSounds() {
    audio_.keepAlive();
    std::vector<SoundEvent> heard = world_.takeSounds();
    if (!audio_.playing()) return;
    audio::Cue cue;
    for (const SoundEvent& e : heard)
        if (audio::cueFor(e, camera_, world_.tank().depth, &cue)) audio_.post(cue);
}

void Engine::setTank(const Tank& t) { post([this, t] { world_.setTank(t); }); }
void Engine::setCamera(const CameraParams& c) { post([this, c] { camera_ = c; }); }
void Engine::setQuality(Quality q) { post([this, q] { quality_ = q; }); }
void Engine::setPaused(bool p) {
    post([this, p] {
        paused_ = p;
        lastFrameNs_ = 0;
        updateAudio();
    });
}
void Engine::setTilt(Vec2 t) { post([this, t] { tilt_ = t; }); }

void Engine::setDaylight(float light, float warmth) {
    post([this, light, warmth] {
        light_ = clamp(light, 0.0f, 1.0f);
        warmth_ = clamp(warmth, 0.0f, 1.0f);
    });
}

void Engine::setDeterministic(bool on, uint64_t seed) {
    post([this, on, seed] {
        deterministic_ = on;
        world_.setSeed(seed);
    });
}

void Engine::spawn(int64_t id, Visual v, Locomotion l, const SpeciesParams& sp, float length, uint32_t seed, Vec3 at,
                   bool ghost, int skin) {
    post([=] { world_.spawn(id, v, l, sp, length, seed, at, ghost, skin); });
}

void Engine::setSkin(int layer, std::vector<uint8_t> rgba) {
    post([this, layer, px = std::move(rgba)]() mutable { renderer_->setSkin(layer, std::move(px)); });
}

void Engine::setFoodSlot(int slot) { post([this, slot] { world_.setFoodSlot(slot); }); }

NetOut Engine::exchange(const NetIn& in) {
    NetOut out;
    runOnThread([this, &in, &out] {
        // Released when the lease ran out, before this exchange: handed back now.
        enforceLease();
        out.released.swap(lapsed_);
        leaseUntilNs_ = in.leaseUntilNs;
        for (int64_t id : in.release) {
            NetState last;
            if (world_.release(id, &last)) out.released.push_back(last);
        }
        for (auto& [s, has] : in.take) world_.takeOver(s.id, has ? &s : nullptr);
        for (auto& [s, age] : in.ghosts) world_.ghostUpdate(s, age);
        for (auto& [f, age] : in.ghostFood) world_.ghostFood(f, age);
        for (const Food& f : in.adopt) world_.adoptFood(f);
        for (uint32_t id : in.releaseFood) {
            Food last;
            if (world_.releaseFood(id, &last)) out.releasedFood.push_back(last);
        }
        for (const BiteWant& b : in.bites) out.granted.push_back(world_.remoteBite(b.food, b.wantMg, b.messiness));
        for (auto& [id, mg] : in.fed) world_.credit(id, mg);
        if (in.hasScents) world_.setRemoteScents(in.scents);
        for (Vec2 at : in.taps) {
            world_.startle(at);
            Ripple& r = ripples_[nextRipple_];
            nextRipple_ = (nextRipple_ + 1) % Renderer::kMaxRipples;
            r.at = at;
            r.start = world_.time();
            r.amplitude = 1.0f;
        }
        for (const Creature& c : world_.creatures())
            if (!c.ghost) out.owned.push_back(World::stateOf(c));
        for (const Food& f : world_.food())
            if (!f.remote && f.mass > 0) out.food.push_back(f);
        out.scents = world_.ownScents();
        out.wants = world_.takeWants();
        out.ledger = world_.ledger();
        out.inWater = world_.foodMass();
    });
    return out;
}

void Engine::remove(int64_t id) { post([this, id] { world_.remove(id); }); }
void Engine::clearCreatures() { post([this] { world_.clear(); }); }

void Engine::placeDecor(int64_t id, DecorKind kind, uint32_t seed, Vec2 at, float angle, float radius, float height) {
    post([=] { world_.placeDecor(id, kind, seed, at, angle, radius, height); });
}
void Engine::moveDecor(int64_t id, Vec2 at, float angle) { post([=] { world_.moveDecor(id, at, angle); }); }
void Engine::removeDecor(int64_t id) { post([=] { world_.removeDecor(id); }); }

void Engine::tap(Vec2 world) {
    post([this, world] {
        world_.startle(world);
        Ripple& r = ripples_[nextRipple_];
        nextRipple_ = (nextRipple_ + 1) % Renderer::kMaxRipples;
        r.at = world;
        r.start = world_.time();
        r.amplitude = 1.0f;
    });
}

void Engine::dropFood(Vec2 world, int kind, int count) {
    post([this, world, kind, count] {
        world_.dropFood(world, kind == 1 ? FoodKind::Pellet : FoodKind::Flake, count);
        // A small ring where it lands.
        Ripple& r = ripples_[nextRipple_];
        nextRipple_ = (nextRipple_ + 1) % Renderer::kMaxRipples;
        r.at = world;
        r.start = world_.time();
        r.amplitude = kind == 1 ? 0.5f : 0.25f;
    });
}

void Engine::stepForTest(float seconds) {
    runOnThread([this, seconds] {
        int steps = (int)(seconds * 60.0f + 0.5f);
        for (int i = 0; i < steps; i++) {
            enforceLease();
            world_.step(1.0f / 60.0f);
        }
    });
}

void Engine::enforceLease() {
    if (leaseUntilNs_ == INT64_MAX || nowNs() < leaseUntilNs_) return;
    std::vector<int64_t> mine;
    for (const Creature& c : world_.creatures())
        if (!c.ghost) mine.push_back(c.id);
    for (int64_t id : mine) {
        NetState last;
        if (world_.release(id, &last)) lapsed_.push_back(last);
    }
    if (!mine.empty()) DT_LOGW("the lease ran out between exchanges: released %zu creatures", mine.size());
}

EngineStats Engine::stats() {
    // The snapshot and the counts are refreshed by the render thread; when it is
    // idle (no window) refresh them here through it so tests see fresh values.
    runOnThread([this] {
        std::lock_guard<std::mutex> lock(statsMutex_);
        stats_.creatures = (int)world_.creatures().size();
        stats_.simTime = (float)world_.time();
        stats_.food = (int)world_.food().size();
        stats_.foodMg = (float)world_.foodMass();
        stats_.eatenMg = (float)world_.ledger().eaten;
        float hunger = 0;
        for (auto& c : world_.creatures()) hunger += c.hunger;
        stats_.hunger = world_.creatures().empty() ? 0.0f : hunger / world_.creatures().size();
        stats_.quality = (int)quality_;
        stats_.vulkan = renderer_->unsupported() ? 2 : (renderer_->ready() ? 1 : 0);
        stats_.audio = (int)audio_.state();
        stats_.audioRate = audio_.sampleRate();
    });
    std::lock_guard<std::mutex> lock(statsMutex_);
    return stats_;
}

std::vector<double> Engine::decorSnapshot() {
    std::vector<double> out;
    runOnThread([this, &out] {
        for (const Decor& d : world_.decor()) {
            out.push_back((double)d.id);
            out.push_back((double)(int)d.kind);
            out.push_back(d.pos.x);
            out.push_back(d.pos.y);
        }
    });
    return out;
}

std::vector<CreatureSnapshot> Engine::snapshot() {
    std::vector<CreatureSnapshot> out;
    runOnThread([this, &out] {
        for (const Creature& c : world_.creatures())
            out.push_back({c.id, c.pos.x, c.pos.y, c.pos.z, c.heading, c.speed, (int)c.behavior});
    });
    return out;
}

void Engine::run() {
#if defined(__ANDROID__)
    pthread_setname_np(pthread_self(), "TairotoVulkan");
#endif
    while (true) {
        std::deque<std::function<void()>> work;
        {
            std::unique_lock<std::mutex> lock(mutex_);
            bool canDraw = window_ && !paused_ && !renderer_->unsupported();
            if (queue_.empty() && !quit_) {
                if (!canDraw) wake_.wait(lock);
                else if (renderer_->needsRecovery()) wake_.wait_for(lock, std::chrono::milliseconds(250));
                else if (minFrameNs_ > 0) {
                    // Capped: rest until the next frame is due (a command wakes it sooner).
                    int64_t rest = nextFrameNs_ - nowNs();
                    if (rest > 0) wake_.wait_for(lock, std::chrono::nanoseconds(rest));
                }
            }
            if (quit_) break;
            work.swap(queue_);
        }
        for (auto& fn : work) fn();
        if (window_ && !paused_) {
            if (renderer_->needsRecovery()) renderer_->tryRecover();
            int64_t now = nowNs();
            if (renderer_->ready() && (minFrameNs_ == 0 || now >= nextFrameNs_)) {
                nextFrameNs_ = now + minFrameNs_;
                frame();
            }
        }
    }
    // What was asked before the end still runs: a caller blocked in runOnThread would otherwise
    // wait on a promise that is never kept, and a window handed over would never be released.
    std::deque<std::function<void()>> rest;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        rest.swap(queue_);
    }
    for (auto& fn : rest) fn();
    renderer_->cleanup();
    if (window_) ANativeWindow_release(window_);
    window_ = nullptr;
    delete perf_;
    perf_ = nullptr;
}

void Engine::frame() {
    int64_t start = nowNs();
    float dt;
    if (deterministic_) {
        dt = 1.0f / 60.0f;
    } else {
        dt = lastFrameNs_ ? (float)((start - lastFrameNs_) / 1e9) : 1.0f / 60.0f;
        dt = clamp(dt, 0.0f, 0.1f);
    }
    lastFrameNs_ = start;

    enforceLease();
    world_.step(dt);
    camera_.outSize = Vec2((float)renderer_->width(), (float)renderer_->height());
    playSounds();
    meshBuilder_.build(world_, camera_, mesh_);

    FrameInput in;
    in.camera = camera_;
    in.tank = world_.tank();
    in.time = world_.time();
    in.quality = quality_;
    in.mesh = &mesh_;
    in.ripples = ripples_;
    in.tilt = tilt_;
    in.light = light_;
    in.warmth = warmth_;
    int64_t beforeDraw = nowNs();
    bool shown = renderer_->draw(in);
    int64_t end = nowNs();

    // Work is the CPU time of this frame, not counting the wait for the next
    // swapchain image (that is the display pacing us, not work).
    double work = (double)(beforeDraw - start) + (double)(end - beforeDraw) * 0.35;
    // The budget the scheduler is told: the frame cap when there is one (the wallpaper, a
    // screensaver), else a 60 Hz frame.
    const int64_t budgetNs = minFrameNs_ > 0 ? minFrameNs_ : 16'666'667;
    if (!perf_) perf_ = new PerfHint(budgetNs);
    else if (budgetNs != perfBudgetNs_) perf_->setTarget(budgetNs);
    perfBudgetNs_ = budgetNs;
    perf_->report((int64_t)work);

    fpsFrames_ += shown ? 1 : 0;
    workAccum_ += work;
    double t = end / 1e9;
    if (fpsWindowStart_ == 0) fpsWindowStart_ = t;
    if (t - fpsWindowStart_ >= 0.5) {
        std::lock_guard<std::mutex> lock(statsMutex_);
        double span = t - fpsWindowStart_;
        stats_.fps = (float)(fpsFrames_ / span);
        stats_.workMs = fpsFrames_ ? (float)(workAccum_ / fpsFrames_ / 1e6) : 0.0f;
        fpsFrames_ = 0;
        workAccum_ = 0;
        fpsWindowStart_ = t;
    }
    std::lock_guard<std::mutex> lock(statsMutex_);
    stats_.frames = renderer_->framesPresented();
    stats_.drawn = mesh_.creaturesDrawn;
    stats_.creatures = (int)world_.creatures().size();
    stats_.sceneWidth = renderer_->sceneWidth();
    stats_.sceneHeight = renderer_->sceneHeight();
    stats_.width = renderer_->width();
    stats_.height = renderer_->height();
    stats_.gpu = renderer_->gpuName();
    stats_.quality = (int)quality_;
    stats_.vulkan = 1;
    stats_.simTime = (float)world_.time();
    stats_.food = (int)world_.food().size();
    stats_.foodMg = (float)world_.foodMass();
    stats_.eatenMg = (float)world_.ledger().eaten;
}

}  // namespace dt
