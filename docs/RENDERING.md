# Rendering

How the lagoon is drawn: a top-down view through moving water, every
creature built fresh each frame from its simulated body, and painted by a
shader from its vertices alone. The code is in `engine/src/main/cpp/render/`
(the Vulkan renderer and the mesh builder) and `engine/src/main/cpp/shaders/`.
How the bodies move is in [MOTION.md](MOTION.md).

- [The view: life size, from above](#the-view-life-size-from-above)
- [A frame in two passes](#a-frame-in-two-passes)
- [Meshes from the simulation](#meshes-from-the-simulation)
- [No textures: painting from the vertex](#no-textures-painting-from-the-vertex)
- [Sand and caustics](#sand-and-caustics)
- [Shadows](#shadows)
- [Marine snow](#marine-snow)
- [The water surface](#the-water-surface)
- [Day and night](#day-and-night)
- [Drawn fish](#drawn-fish)
- [Quality tiers](#quality-tiers)
- [Devices: emulators, lost GPUs, TVs and watches](#devices-emulators-lost-gpus-tvs-and-watches)

## The view: life size, from above

The tank is measured in millimetres and every screen shows it **life size**: a
25 mm manini is 25 mm long on the glass, whatever the device. The screen's
physical size comes from its DPI; a TV, seen from across the room, is drawn as
if it were 240 mm wide, so fish look as big from the sofa as on a phone in the
hand.

The eye looks straight down from 180 mm above the water. Something at depth
*z* is scaled toward the view's centre, so deeper things look smaller and
move less when the camera pans: parallax, without a 3D projection matrix. The
same formula is in `Camera.kt`, `render/camera.h` and the shaders, so touch,
simulation and picture agree exactly:

```
s(z)   = H / (H + z)                        H = 180 mm
screen = outSize/2 + R⁻¹((p − origin)·s(z) + (origin − center))·pxPerMm
```

`origin` is the parallax point, shared by every screen of a shared lagoon so
the picture continues across their edges; `R` turns the table's axes to the
glass for a device lying turned (see [SHARING.md](SHARING.md#the-table-where-every-screen-lies)).

## A frame in two passes

```mermaid
flowchart LR
    subgraph P1["Pass 1 · scene → offscreen HDR image (60–100 % of the screen)"]
        direction TB
        F["floor<br/>sand, pebbles, caustics<br/>(one full-screen triangle)"] --> MD["deep marine snow"]
        MD --> SH["shadows<br/>(every creature's triangles,<br/>projected onto the sand)"]
        SH --> CR["creatures, food, clouds, decorations<br/>(painter's order, deepest first)"]
        CR --> MS["shallow marine snow"]
    end
    subgraph P2["Pass 2 · composite → swapchain"]
        direction TB
        W["water surface: refraction,<br/>glints, tap rings, sky"] --> T["tone map (ACES), grade,<br/>night and warmth"] --> V["vignette, dither"]
    end
    P1 -- "sampled" --> P2
```

The scene pass draws into an **HDR** image (`R16G16B16A16_SFLOAT` where the GPU
can, 10-bit or 8-bit as fallbacks) so caustics and sun glints can go well past
1.0 before tone mapping, and at **a fraction of the screen's resolution** on
cheaper tiers. The composite pass then reads it once, bending it through the
water surface, and writes the screen.

Every shader shares one frame uniform block (`shaders/common.glsl`): camera,
tank size, time, sun direction and strength, exposure, the tilt of the
device, day and night, and the last few taps on the glass. Two frames are in
flight. Shaders are compiled to SPIR-V by `glslc` at build time and linked
into the library.

There is **no depth buffer**. The mesh builder sorts everything **deepest
first** and draws in that order (painter's algorithm): in a lagoon seen from
above, depth decides what covers what, and translucent fins, food and clouds
blend over whatever lies below them.

## Meshes from the simulation

Creatures are not models. Every frame, `MeshBuilder` (`render/mesh.cpp`) builds
the triangles of every creature that can be seen (or whose shadow can) from the
simulation's state: its spine joints, its fins' phases, its limbs. Only what
is near the screen is built; the stats overlay shows how many (`20/67 drawn`).

| Body plan | Built as |
|---|---|
| Fish (chromis, manini, mamo, taape, ʻouma, paraharaha, the shark…) | a strip along the spine, with the swimming wave added: tiny at the head, large at the tail. Its width at each point is the species' profile (where it is widest, how pointed the snout, how narrow the tail's root). Then the forked caudal fin, dorsal and anal fins, and two pectoral fins sculling in turn |
| Green sea turtle | a domed shell, a head, and four flippers on their own joint chains |
| Eagle ray | a disc whose wings carry a wave from the leading edge back to the trailing edge, banking in turns |
| Octopus | a mantle and eight arms, each a chain that reaches, curls and grips |
| Hermit crab | a shell, legs stepping one at a time, claws, eyes on stalks |
| Food, clouds of sand and ink, decorations | their own small meshes |

```mermaid
flowchart LR
    J["spine joints<br/>(simulation)"] --> W["+ lateral wave<br/>amp ∝ (0.008 + 0.075·t²)<br/>sin(tailPhase − 0.95·2π·t)"]
    W --> C["centre line"] --> P["± half-width<br/>= profile(t)"] --> S["triangle strip<br/>u along, v across"]
    S --> FN["+ fins: caudal, dorsal,<br/>anal, pectorals"]
```

Because the body is rebuilt from the simulation, a fish turning bends along its
whole length, a fast one beats its tail harder (the wave's amplitude follows
its thrust), and a resting one barely moves.

## No textures: painting from the vertex

Every vertex carries what the fragment shader needs to paint its species:

| Field | Meaning |
|---|---|
| `x, y` | position on screen |
| `u, v` | where on the body: along (snout 0 → tail 1) and across (−1 → +1) |
| `z` | depth in the water |
| `kind` | which creature and which part (body, caudal, dorsal, pectoral…) |
| `seed` | this individual, for its own small variations |
| `frame` | the body's direction there, for lighting |
| `aux` | per-look extras: the ray's sand cover, the octopus's camouflage and alarm, a cloud's opacity, a drawn fish's layer and side… |

`creature.frag` paints everything from these, with procedural patterns: the
chromis's apple-green-to-blue iridescence and fine scales, the manini's bars,
the taape's blue lines, the turtle's scutes each with its own sunburst of
streaks, the eagle ray's white spots, the octopus taking on the sand's colour
and flashing dark red when frightened, the hermit crab's spotted legs. Scales
catch the light row by row, thin edges let light through, eyes get a ring and
a highlight. No image files, so every individual is a little different and
nothing blurs up close.

## Sand and caustics

The floor (`floor.frag`) is one full-screen triangle. For each pixel it finds
the point of sand below, at the tank's depth, and draws wind-ripple dunes
that meander with patches of strength, odd grains, pebbles and bits of shell,
lit by the sun through the moving net of **caustics**.

The caustics (`common.glsl`) are the edges of an animated cellular pattern,
warped at two scales so the cells drift and their edges curve, in two layers
moving at different rates; where they cross, the light is brightest, with a
little dispersion splitting colours at the edges. They are computed in tank
millimetres, so the net continues seamlessly from one screen to the next.

The sand function is shared with whatever hides in the sand (a buried ray, a
camouflaged octopus, a cloud of stirred sand), so they match it exactly.

## Shadows

The shadow pass draws **every creature's own triangles** a second time with
`shadow.vert`: moved along the sun's direction down to the sand, widened and
faded the higher the creature swims, and multiplied into the floor. The light
comes from above and a little from the top left, so shadows fall down and to
the right. Shells grow a penumbra in geometry; thin ribbons (fins) soften in
the fragment shader instead, so a thin fin does not grow spikes. A drawn
fish's shadow is its drawing's outline, blurred by height.

## Marine snow

Specks drifting at every depth, generated in `motes.vert` from the vertex index
alone, with no buffers. The deep half is drawn before the creatures and the
shallow half after, so fish swim through it.

## The water surface

The composite pass (`composite.frag`) puts the water's surface between the
scene and the eye:

- **Refraction**: a height field of a few long swells and fine capillary
  ripples; the view is bent by the surface slope, more through deeper water.
- **Tap rings**: each tap on the glass starts a ring that spreads and fades.
- **Glints**: sparkles of sun on the ripples, in clusters.
- **Sky**: a faint reflection, stronger where the surface tilts.
- **Tone mapping** (ACES), then a gentle grade (cool shadows, warm light, a
  slight S-curve for depth), a vignette, and dither so gradients do not band.

## Day and night

The light follows the local time, or is held at day or night from Settings.
`DayCycle` (`core/world`) turns an hour into two numbers the renderer gets
each frame: **light** (1 at noon, 0 at night) and **warmth** (the gold of a low
sun at dawn and dusk).

- The sun's strength is `0.12 + 0.88 × light`: moonlight is about a sixth of
  noon, and the exposure opens up to it (`1.08 × (1 + 0.35 × (1 − light))`),
  as an eye would.
- At night the grade turns blue and quiet; a low sun turns it gold.
- At night the **plankton glows** where the glass is tapped: blue-green specks
  of light along the rings, each lit a moment.

## Drawn fish

A fish drawn on paper and scanned (see the README) becomes a 128 × 64 RGBA
skin. The renderer keeps up to 16 at once, as layers of one texture array
(`R8G8B8A8_SRGB`), sampled by the creature and shadow shaders. Only changed
layers are uploaded, before the scene pass. A layer no fish wears any more is
reused for the next drawing, the one unworn longest first.

A drawn fish is a flat ribbon along its spine, with the same swimming wave. It
was drawn facing one way, so it **rolls over** as it turns: it shows the
drawing as drawn when swimming toward the left of the screen, its other side
(mirrored) when swimming right, edge on in between, turning over at a few
times a second.

## Quality tiers

| Tier | Scene resolution | Marine snow per layer | Surface refraction |
|---|---|---|---|
| Low | 60 % | 80 | off |
| High | 85 % | 210 | on |
| Ultra | 100 % | 360 | on |
| CI (tests) | 50 % | 150 | on |

In Auto mode the quality governor picks the tier from the frame rate, the
work per frame and the thermal headroom (see
[ARCHITECTURE.md](ARCHITECTURE.md#the-view-model)). The tiers are defined
once in Kotlin (`Quality.kt`) and mirrored in `render/quality.h`.

## Devices: emulators, lost GPUs, TVs and watches

- **Emulators.** On the emulator's virtualised GPU, vertex data written
  through mapped memory was sometimes drawn torn. There, the per-frame
  vertices and indices travel inside the command buffer instead
  (`vkCmdUpdateBuffer` into GPU-local buffers). CI emulators draw with lavapipe
  (Vulkan on the CPU), which is why screenshots and tests there run at the CI
  tier.
- **A lost GPU.** If the device is lost, the renderer notices, waits a
  moment and rebuilds everything, drawings included.
- **No Vulkan.** The app says so plainly instead of showing a black screen.
- **TV.** Larger than life (a 240 mm-wide screen) and driven by the remote.
- **Watch, wallpaper, screensaver.** Always the Low tier, to be kind to the
  battery; the watch also starts zoomed out, since a life-size fish would fill
  it.
