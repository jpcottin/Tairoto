# Architecture

How Tairoto is put together: the modules, what runs on which thread, and the
way a touch on the glass becomes a fish turning on screen. Companion
documents go deeper: [SHARING.md](SHARING.md) (several devices),
[RENDERING.md](RENDERING.md) (the picture) and [MOTION.md](MOTION.md) (how
creatures move).

## Modules

```mermaid
flowchart TB
    app[":app<br/>Android app: Compose UI, view model,<br/>sharing on Android, wallpaper, screensaver"]
    wear[":wear<br/>Wear OS app"]
    relay[":relay<br/>command-line relay for emulators"]
    engine[":engine<br/>C++ simulation + Vulkan renderer + sound,<br/>Kotlin binding (JNI)"]
    net[":core:net<br/>frames, pipes, RelayServer, RelayLink"]
    world[":core:world<br/>the lagoon in pure Kotlin:<br/>species, scene, session, sharing, layout, scanning"]
    app --> engine
    app --> net
    app --> world
    wear --> engine
    wear --> world
    relay --> net
    net --> world
    engine --> world
```

| Module | Language | What it holds | Tested |
|---|---|---|---|
| `core/world` | Kotlin (JVM) | Species and decorations, the scene, `TankSession` (every change to the lagoon), `SharedTank` (several devices), the table layout, the shared clock, saved lagoons, quality tiers, day and night, the drawn-fish page scanner | JVM unit tests, no Android |
| `core/net` | Kotlin (JVM) | The frame format, byte pipes (TCP, in-memory, compressed), `RelayServer`, `RelayLink` | JVM unit tests |
| `engine` | C++17, GLSL, Kotlin | The simulation (`sim/`), the Vulkan renderer (`render/`, `shaders/`), the sound synthesizer (`audio/`), the render thread (`engine/`), the JNI bridge, and its Kotlin face `TankEngine` / `NativeTank` | C++ tests on the host (`nativeHostTest`), JVM tests with a fake engine |
| `app` | Kotlin, Compose | Screens, `TankViewModel`, settings, storage, finding lagoons nearby (NSD, Bluetooth LE, Wi-Fi Direct), the live wallpaper and screensaver | JVM tests, Compose UI tests on emulators, screenshot tests |
| `wear` | Kotlin, Compose | A small lagoon of its own on the watch, same engine | JVM tests, a Compose UI test |
| `relay` | Kotlin | `main()` around `RelayServer`, for emulators | through the end-to-end scripts |

The rule that shapes it: **everything that can be plain Kotlin is in
`core/world`**, where it runs and is tested on the JVM in milliseconds. The
app is a thin Android shell over it, and the engine does only what needs
native speed: simulating hundreds of animated creatures at 120 Hz and drawing
them.

## Threads

```mermaid
flowchart LR
    subgraph JVM
        UI["main thread<br/>Compose, gestures,<br/>TankViewModel"]
        CO["coroutines (Default)<br/>TankSession, SharedTank tick,<br/>saving, scanning"]
        IO["relay link threads<br/>one reads, one writes"]
    end
    subgraph Native
        RT["render thread<br/>owns World + Renderer:<br/>commands → step → mesh → draw"]
        AU["AAudio thread<br/>drains cues, synthesizes"]
    end
    UI -- commands --> RT
    CO -- "exchange (blocking, off the UI thread)" --> RT
    RT -- "stats (mutex)" --> UI
    RT -- "sound cues" --> AU
    CO <--> IO
```

**The render thread owns the simulation and the renderer.** Nothing else
touches them. Every call from Kotlin (`spawn`, `tap`, `dropFood`,
`setCamera`, `exchange`…) is a closure queued to that thread; the thread runs
what is queued, then steps the world and draws a frame. The only shared state
is two small mutex-guarded structures: the command queue, and the stats it
publishes twice a second (fps, work per frame, counts, GPU name). So there
are no locks around creatures, meshes or GPU resources.

Calls that need an answer (`snapshot` for saving, `exchange` for a shared
lagoon) block until the render thread has run them. `exchange` is called off
the UI thread, from the sharing coroutine. `setSurface` blocks too: when the
window goes away it must be released before Android's callback returns.

When the window is gone or the app is paused, the thread sleeps on a
condition variable and costs nothing. With a frame cap (the wallpaper, the
screensaver, CI) it sleeps until the next frame is due.

## One frame

```mermaid
sequenceDiagram
    participant UI as UI thread
    participant RT as Render thread
    participant W as World (sim)
    participant M as MeshBuilder
    participant R as Renderer (Vulkan)
    UI->>RT: commands since last frame (tap, food, camera…)
    RT->>W: run commands
    RT->>W: step(dt) — fixed 1/120 s substeps
    RT->>RT: sound cues → AAudio
    RT->>M: build(world, camera) → vertices for every visible creature
    RT->>R: draw(FrameInput: camera, mesh, time, quality, ripples, light)
    R-->>RT: frame shown
    RT-->>UI: stats every 0.5 s
```

**Fixed-step simulation.** A frame's real time (capped at 0.1 s) goes into an
accumulator, and the world advances in fixed steps of 1/120 s, at most 12 per
frame. So creatures behave the same at 30, 60 or 120 fps, and a stalled frame
does not send them flying. Tests and screenshots run deterministic: 1/60 s a
frame and a fixed seed, so a frame is the same every run.

**Meshes every frame.** Creatures are not rigid models: their bodies are rebuilt
on the CPU each frame from the simulated spine, fins and limbs (see
[RENDERING.md](RENDERING.md)), and only those near the camera's view are built.

## From a touch to the lagoon

Every change to the lagoon goes **one way in**: `TankSession` sends it on the
session's link, and applies it when it comes back. A device on its own uses a
`LoopbackLink`, which echoes everything straight back (through the JSON wire
format, so anything that would not survive a real network fails here first).
A shared lagoon uses a `RelayLink`. So a device alone runs exactly the code
path a shared lagoon does.

```mermaid
flowchart LR
    T[touch] --> G[TankGestures] --> VM[TankViewModel]
    VM -- "release, net, decorate, undo" --> S[TankSession]
    S -- Msg --> L["Link<br/>(loopback or relay)"]
    L -- Msg back --> S
    S -- "scene StateFlow" --> SY["SceneSync<br/>(diff by id)"]
    SY -- "spawn / remove / place" --> E[engine]
    VM -- "tap, food, camera<br/>(not part of the lagoon)" --> E
```

Two kinds of input:

- **Changes to the lagoon** (release creatures, net one, place, move or remove
  a decoration, undo, redo, reset) go through `TankSession` and become part of
  the scene. `SceneSync` follows the scene by **diff, not by events**: it
  remembers the ids it has handed to the engine, so whatever it last applied,
  the next scene brings it level. It can never miss a change.
- **Moments** (a tap on the glass, sprinkled flakes, a pellet, the camera
  moving) go straight to the engine. Food is simulated by the engine; in a
  shared lagoon it is exchanged with the other devices each tick.

## The view model

`TankViewModel` holds the tank on this device for as long as the activity:
the session, the native engine, the camera and the quality governor. It
survives rotation, a foldable opening and a trip to settings. The UI state is
one `TankUiState`, rendered by `TankScreen`. The UI never calls the engine
itself.

The **quality governor** (`core/world/Quality.kt`) looks at the frame rate,
work per frame and thermal headroom every couple of seconds. In Auto mode it
steps down quickly when frames are dropped or the device is about to
throttle, and steps up slowly, only after a long run of easy frames and never
soon after a step down. Tiers change the offscreen resolution, the particles
in the water, surface refraction and the like.

## Screens and navigation

Navigation 3, with a `NavDisplay` and a back stack of keys: the lagoon, the
species picker, decorations, sharing, drawing a fish, settings. The lagoon is
the main pane and the others are supporting panes: on a tablet, an unfolded
foldable or a wide window they sit beside the lagoon
(`SupportingPaneSceneStrategy`), and on a phone or a folded cover screen they
come up as bottom sheets over it (`BottomSheetSceneStrategy`), so the lagoon
stays in sight either way. The same app runs on a TV (Leanback launcher, remote-driven cursor,
larger-than-life scale) and the `wear` module on a watch.

## Storage

| What | Where | How |
|---|---|---|
| The lagoon | `files/lagoon.json` | `SavedLagoon`: the scene with every creature where it was at the moment of saving, and a format version. Written to a temporary file, synced to the disk and renamed over the old one, one save at a time, so it is never half saved. Reading is forgiving: an unknown species or decoration is dropped, a damaged drawing costs only its fish, and sizes and places are brought back to sane numbers. A file that cannot be read at all (damaged, or from a newer version of the app) is kept aside as `lagoon.json.unreadable` rather than saved over |
| Settings | DataStore (preferences) | quality, statistics overlay, sound on or off and its volume, time of day |
| The watch's lagoon | `files/wrist-lagoon.json` | same format, saved when the watch app pauses; its time-of-day choice in SharedPreferences |
| Network log (debug) | `files/net-log.jsonl` | one JSON line per hand-over, for the end-to-end checks |

The lagoon is saved a second and a half after each change, and again the
moment the app goes to the background, every creature where it swims then. A
guest in someone else's lagoon saves nothing, and what a guest brought is
never saved by the host. The live
wallpaper and the screensaver (`LagoonPlayer`) **read** the saved lagoon and
never write it: the app owns it. They draw at the Low tier, silent, paused
whenever unseen.

## Launch options

In debuggable builds, intent extras set up a run for tests and screenshots
(`LaunchOptions.kt`): a fixed seed and time step (`tairoto.ci`), a population
and decorations, a quality tier, a frame cap, sound off, hints off, a fresh
lagoon, the time of day, and a shared lagoon to host or join through a given
relay. The end-to-end scripts and the README's media are made this way.

## Testing

| Level | Where | Runs |
|---|---|---|
| Kotlin logic | `core/world`, `core/net`, `app` and `wear` JVM tests | `./gradlew :core:world:test …`, a fake engine for the view model |
| Native | `engine/src/main/cpp/test` | `./gradlew :engine:nativeHostTest`: simulation and meshes on the computer |
| UI | `app/src/androidTest`, `wear/src/androidTest` | Compose tests on an emulator drawing with lavapipe (software Vulkan) |
| Screenshots | `app/src/screenshotTest` | Compose previews on every form factor against reviewed references |
| End to end | `scripts/share-e2e.sh`, `scripts/arrange-e2e.sh` | two or three emulators sharing one lagoon through a relay |

CI runs all of it on every pull request (`.github/workflows/ci.yml`).
