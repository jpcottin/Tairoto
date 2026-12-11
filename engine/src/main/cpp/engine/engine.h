#pragma once
// The engine: one render thread that owns the simulation and the renderer.
// The UI talks to it only through commands and reads it only through stats,
// so nothing is shared but two small mutex-guarded structures.
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "audio/audio_out.h"
#include "render/camera.h"
#include "render/mesh.h"
#include "render/quality.h"
#include "render/renderer.h"
#include "sim/world.h"

struct ANativeWindow;

namespace dt {


class PerfHint;

/** What the network changes in the simulation, one tick's worth (see sim/net.cpp). */
struct NetIn {
    std::vector<int64_t> release;
    std::vector<std::pair<NetState, bool>> take;  // the owner's last word, if any
    std::vector<std::pair<NetState, float>> ghosts;
    std::vector<std::pair<Food, float>> ghostFood;
    std::vector<Food> adopt;
    std::vector<uint32_t> releaseFood;
    std::vector<BiteWant> bites;
    std::vector<std::pair<int64_t, float>> fed;
    bool hasScents = false;
    std::vector<Scent> scents;
    std::vector<Vec2> taps;
    /**
     * Until when this device may simulate its own creatures (CLOCK_MONOTONIC,
     * ns, the clock System.nanoTime reads), or INT64_MAX for as long as it
     * likes (the host). Past it, the render thread releases them by itself,
     * even if no exchange comes in to say so: a device whose other threads
     * stall must not go on simulating what the host may have taken over.
     */
    int64_t leaseUntilNs = INT64_MAX;
};

/** What the network needs from the simulation after a tick's changes. */
struct NetOut {
    std::vector<NetState> owned, released;
    std::vector<Food> food, releasedFood;
    std::vector<Scent> scents;
    std::vector<BiteWant> wants;
    std::vector<float> granted;
    FoodLedger ledger;
    double inWater = 0;
};

struct EngineStats {
    float fps = 0;
    float workMs = 0;       // CPU per frame: simulation, meshes, recording
    int creatures = 0;
    int drawn = 0;
    uint64_t frames = 0;
    int quality = 1;
    int vulkan = 0;         // 0 waiting, 1 rendering, 2 not supported
    int sceneWidth = 0, sceneHeight = 0;
    int width = 0, height = 0;
    float simTime = 0;
    int food = 0;
    float foodMg = 0;
    float eatenMg = 0;
    float hunger = 0;       // mean over the creatures
    std::string gpu;
    int audio = 0;          // 0 off, 1 playing, 2 the device has no way out
    int audioRate = 0;      // Hz
};

/** One creature's place, for tests and for saving. */
struct CreatureSnapshot {
    int64_t id;
    float x, y, z, heading, speed;
    int behavior;
};

class Engine {
public:
    Engine();
    ~Engine();

    /** Gives the engine a window to draw into (async) or takes it away with null (blocks until released). */
    void setWindow(ANativeWindow* window);

    void setTank(const Tank& t);
    void setCamera(const CameraParams& c);
    void setQuality(Quality q);
    /** Fixed 1/60 s steps and a fixed seed, so frames are the same every run. */
    void setDeterministic(bool on, uint64_t seed);
    void setPaused(bool paused);
    void spawn(int64_t id, Visual v, Locomotion l, const SpeciesParams& sp, float length, uint32_t seed, Vec3 at,
               bool ghost = false, int skin = -1);
    /** A drawing for drawn fish to wear: [Renderer::kSkinW] x [kSkinH] RGBA (sRGB) into layer [layer]. */
    void setSkin(int layer, std::vector<uint8_t> rgba);
    void setFoodSlot(int slot);
    /** One tick of a shared lagoon: applies what came in, answers what goes out. Blocks. */
    NetOut exchange(const NetIn& in);
    void remove(int64_t id);
    void clearCreatures();
    void placeDecor(int64_t id, DecorKind kind, uint32_t seed, Vec2 at, float angle, float radius, float height);
    void moveDecor(int64_t id, Vec2 at, float angle);
    void removeDecor(int64_t id);
    /** A tap on the glass at a point of the water surface. */
    void tap(Vec2 world);
    /** Drops food at a point of the surface (kind: 0 flake, 1 pellet). */
    void dropFood(Vec2 world, int kind, int count);
    void setTilt(Vec2 tilt);
    /** How loud the lagoon is, 0..1; 0 is silence, and no audio stream at all. */
    void setSound(float volume);
    /** The light over the lagoon: [light] 0 night .. 1 day, [warmth] the gold of a low sun. */
    void setDaylight(float light, float warmth);
    /** At most this many frames a second (0: as many as the display shows). Saves battery, and CPU. */
    void setMaxFps(int fps);

    /** Advances the simulation without drawing, on the calling thread's behalf (tests). Blocks. */
    void stepForTest(float seconds);

    EngineStats stats();
    std::vector<CreatureSnapshot> snapshot();
    /** The decorations the world holds, for logs and tests: id, kind, x, y each. Blocks. */
    std::vector<double> decorSnapshot();

private:
    void post(std::function<void()> fn);
    void run();
    void runOnThread(std::function<void()> fn);  // posts and waits
    void frame();
    /** Plays while there is a window, the lagoon runs and the sound is up; otherwise stops. */
    void updateAudio();
    void playSounds();

    std::thread thread_;
    std::mutex mutex_;
    std::condition_variable wake_;
    std::deque<std::function<void()>> queue_;
    std::atomic<bool> quit_{false};

    // Render-thread state.
    World world_;
    MeshBuilder meshBuilder_;
    Mesh mesh_;
    Renderer* renderer_ = nullptr;
    PerfHint* perf_ = nullptr;
    int64_t perfBudgetNs_ = 0;
    ANativeWindow* window_ = nullptr;
    CameraParams camera_;
    Quality quality_ = Quality::High;
    bool deterministic_ = false;
    bool paused_ = false;
    Ripple ripples_[8];
    int nextRipple_ = 0;
    Vec2 tilt_;
    float light_ = 1, warmth_ = 0;
    audio::AudioOut audio_;
    float soundVolume_ = 0;
    int64_t minFrameNs_ = 0;
    int64_t nextFrameNs_ = 0;
    int64_t lastFrameNs_ = 0;
    double fpsWindowStart_ = 0;
    int fpsFrames_ = 0;
    double workAccum_ = 0;

    // The lease (NetIn::leaseMs): when it runs out, and what it released since the last exchange.
    int64_t leaseUntilNs_ = INT64_MAX;
    std::vector<NetState> lapsed_;
    void enforceLease();

    std::mutex statsMutex_;
    EngineStats stats_;
    std::vector<CreatureSnapshot> snapshot_;
};

}  // namespace dt
