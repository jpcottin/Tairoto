# How creatures move

The simulation behind every creature: steering, schooling, fright, hunger,
and the bodies that bend and beat as they swim. All of it is in
`engine/src/main/cpp/sim/` (`world.cpp` for fish and the turtle,
`bottom.cpp` for the ray, the octopus and the hermit crab, `feeding.cpp` for
food, `current.cpp` for the water). How the bodies are then drawn is in
[RENDERING.md](RENDERING.md).

- [Principles](#principles)
- [Species as data](#species-as-data)
- [A fish, step by step](#a-fish-step-by-step)
- [The body: spine, tail and fins](#the-body-spine-tail-and-fins)
- [Fright](#fright)
- [Hunger, food and scent](#hunger-food-and-scent)
- [The water itself](#the-water-itself)
- [The others: turtle, ray, octopus, crab, shark](#the-others-turtle-ray-octopus-crab-shark)
- [In a shared lagoon](#in-a-shared-lagoon)

## Principles

- **Real units.** Millimetres, seconds, milligrams of food. Speeds are in body
  lengths per second, as biologists measure them, so a 25 mm manini and a
  120 mm shark each move at their own scale.
- **A fixed step.** The world advances in steps of 1/120 s, however fast frames
  come (see [ARCHITECTURE.md](ARCHITECTURE.md#one-frame)), so behaviour does
  not depend on the device.
- **Steering, not scripts.** Each step a creature adds up the pulls on it
  (its school, food, walls, fear, its own whim) into one desired direction,
  then turns toward it as fast as its species can. Behaviour emerges from
  those pulls rather than from animations played back.
- **The body follows the motion.** The simulation moves a point (the head) and
  a heading; the spine, the tail beat and the fins follow from that motion, so
  what you see is always consistent with how the creature is moving.

## Species as data

A species is a row of numbers, defined once in Kotlin (`core/world/Species.kt`,
the source of truth) and handed to the engine as `SpeciesParams`:

| Parameter | Meaning |
|---|---|
| `cruiseBl`, `burstBl` | cruising and burst speed, in body lengths per second |
| `depthMin`, `depthMax` | preferred depth band, as fractions of the tank's depth |
| `schooling` | 0 solitary … 1 tight school |
| `shyness` | 0 bold … 1 flees from everything |
| `turnRate` | fastest turn at cruising speed, rad/s |
| `bodyWidth` | width over length seen from above |
| `tailBeatHz` | tail beats per second at one body length per second |
| `smell` | how far food is smelled |
| `biteMg`, `messiness` | food taken in one bite, and how much of the rest breaks off as crumbs |
| `stomachMg`, `hungerPerS` | food from starving to full, and how fast hunger comes back |
| `bottomFeeder` | eats what lies on the sand |

Each creature also has a **locomotion** (swim, paddle, glide, crawl, walk),
which picks its step function and its mesh, and a seed, so no two individuals
are quite alike.

## A fish, step by step

`World::stepFish` runs for every fish at every step:

```mermaid
flowchart TB
    N["neighbours (spatial grid)"] --> SEP["separation<br/>(closer than 1.3 L)"]
    N --> ALI["alignment<br/>(same species within 4 L)"]
    N --> COH["cohesion<br/>(centre of those within 5 L)"]
    N --> AV["avoid big creatures<br/>at its depth"]
    FOOD["food it smells"] --> FE["toward the food"]
    ATT["the school's roaming point<br/>(slow Lissajous loop)"] --> RO["roam the tank"]
    WH["own whim (noise)"] --> WA["wander"]
    WALL["glass and decorations ahead"] --> WAV["avoid"]
    FR["a tap nearby"] --> FL["flee, or dive into coral"]
    SEP & ALI & COH & AV & FE & RO & WA & WAV & FL --> S["desired direction<br/>(sum of weighted pulls)"]
    S --> T["turn toward it, at most<br/>turnRate × speed factor<br/>(×2.2 frightened, ×1.5–3 near food)"]
    T --> V["speed: cruise, glide, burst,<br/>slow down to snap food"]
    V --> D["depth: drift to a preferred layer,<br/>near the school's"]
    D --> M["move; keep inside the tank<br/>and out of decorations"]
```

**Schooling** is the classic boids recipe (separation, alignment, cohesion),
with two refinements: neighbours in the same layer of water count more than
fish far above or below, and a fish that is feeding pays the school a quarter
of its usual attention. Only fish of the same species school together; any
creature much bigger, or not a swimmer, is an obstacle to swim around.

**Roaming.** Each species' school is loosely pulled toward a point that runs a
slow Lissajous loop through the middle of the tank, different for each
species, so schools wander the whole lagoon instead of settling in a corner.

**Whim.** Each fish has its own slowly changing noise, which turns it a little
left or right: no two swim the same line.

**Speed.** A fish cruises at about its species' cruising speed, with slow
variation. Now and then it **beats and glides**: a short glide at half speed,
or a short burst at full speed. Close to food it slows to snap it rather than
circling it.

**Depth.** Every few seconds it picks a new depth in its species' band, pulled
toward the school's mean depth, and drifts there; feeding, it goes to the
food's depth.

## The body: spine, tail and fins

```mermaid
flowchart LR
    H["head: position + heading<br/>(steering)"] --> SP["spine: chain of joints<br/>stiff at the head, free at the tail"]
    SPD["speed, thrust"] --> TB["tail beat phase<br/>frequency ∝ speed"]
    SP --> MESH["mesh: spine + lateral wave<br/>(RENDERING.md)"]
    TB --> MESH
    TB --> CF["caudal fin: damped spring<br/>lagging the tail"]
    SPD --> PF["pectorals: scull faster<br/>when hovering"]
```

- **The spine** is a chain of joints that follows the head. Each joint is pulled
  between "keep straight" and "follow the one ahead", with a stiffness that
  falls from head to tail. So in a turn the body bends progressively, head
  first, tail last.
- **The tail beat**'s frequency rises with speed, as in a real fish
  (`tailBeatHz × (0.35 + speed / L) × thrust`), and its amplitude with
  **thrust**: 1 in a burst, 0.1 in a glide, more in a tight turn.
- **The caudal fin** is a damped spring lagging behind the tail's sideways
  motion, so it flicks rather than swings rigidly.
- **The pectoral fins** scull, faster when the fish hovers.
- **The wake.** The tail pushes water back into the current (see below), which
  stirs food and the water around.

The renderer adds the swimming wave along this spine, small at the head and
large at the tail (see [RENDERING.md](RENDERING.md#meshes-from-the-simulation)).

## Fright

A tap on the glass:

1. sends a ring of water outward into the current, and is heard;
2. reaches creatures within a radius that depends on how they live (shy fish
   further, crabs furthest, since they feel the knock through the sand), **as
   a wave**: each starts its fright a moment later the further it is (the
   fright spreads at 420 mm/s);
3. each frightened fish turns away at twice its usual rate and bursts off,
   diving a little; a **chromis dives into the nearest branching coral** if
   that is not toward the tap, and stays among the branches for a few
   seconds;
4. a giant clam nearby shuts for a few seconds;
5. three fish or more bolting together are heard as a scatter.

The bottom dwellers have their own frights: the ray bursts out of the sand,
the octopus flashes dark red, inks and jets away, the crab slams into its
shell. In a shared lagoon, taps go to the neighbouring screens too, so fish
near the edge on the next screen dart away as well.

## Hunger, food and scent

```mermaid
stateDiagram-v2
    direction LR
    [*] --> Falling: dropped at the surface
    Falling --> Sand: flutters down (flakes slide as they tip),<br/>carried by the current
    Falling --> Decor: lands on a coral head or a stone
    Falling --> Eaten: bitten
    Sand --> Eaten: bottom feeders
    Sand --> GoneOff: decomposes, faster once off
    Decor --> Eaten
```

- **Hunger** rises slowly (species' `hungerPerS`) and falls with every bite,
  up to the species' stomach.
- **Food** is flakes, pellets and the crumbs bites break off them. Flakes
  flutter down, sliding sideways as they tip; everything drifts with the
  current, lands on the sand or on top of a decoration, and decomposes
  (slowly in the water, faster on the sand, faster still once it has gone
  off).
- **Scent.** Food is bucketed into cells each step and summed into scent
  patches that draw fish **from further the more food there is and the more
  feeders are already there**, as in a real feeding frenzy. A fish heads for
  the patch that draws it most within what its nose (`smell`) and hunger
  reach, then for the nearest piece it can eat there.
- **Bites** are messy: a bite takes the species' `biteMg`, and a part of what
  is left breaks off as crumbs (`messiness`), which drift on and feed others.
  Bites are heard, louder for a big mouthful.

## The water itself

The water's movement on the table plane is a coarse velocity grid
(`current.cpp`): a slow gyre round the middle of the tank that never stops,
stirred by swimming fish, the ray's wing strokes and taps on the glass. It
carries itself along (semi-Lagrangian advection), blurs a little and dies
down; there is no flow through the glass. Food drifts with it, so a school
feeding stirs its own food around.

## The others: turtle, ray, octopus, crab, shark

| Creature | Moves | Chooses |
|---|---|---|
| **Honu**, green sea turtle (paddle) | strokes of its flippers: a power stroke pushes, the recovery glides; each power stroke shoves water back; at rest the strokes almost stop | from time to time: cruise somewhere at its depth (most often), settle on the sand ahead and rest, or go up to the surface for a few breaths. A tap close by lifts it off the sand and away; hungry and smelling food, it goes for it (resting, only when very hungry) |
| **Fai manu**, eagle ray (glide) | a few slow flaps, then a long glide on spread wings; the downstroke drives, the glide coasts; wide smooth turns; its tail a whip on a lax chain | settles on the sand and throws sand over itself until only its eyes show, still breathing through its spiracles; digs for food in the sand, throwing up a little cloud; bursts out of the sand at a tap |
| **Feʻe**, day octopus (crawl) | walks on its arms: each arm a chain of segments, a damped spring toward a pose, stiff at the root and soft at the tip, so every movement runs down the arm as a lagging wave; on the sand the arms trail like dragged rope | fades into the sand's colours (slowly, and loses it at once), goes to a den against a coral head or a stone, tastes food with its suckers and reaches one arm for it, the one pointing closest. Frightened: a dark flash, a cloud of ink, a jet away, mantle first, then parachutes back down |
| **Uʻa**, hermit crab (walk) | legs stepping one at a time, each foot planted until it is too far behind; turns before it walks | picks at the sand for whatever reaches it; at a knock or something big passing, into the shell at once, then eyes first, a look around, and out |
| **Maʻo mauri**, blacktip reef shark (swim) | the fish model, solitary (no school) and bold, cruising slowly (under half a body length a second) low in the water | patrols the lagoon at depth; other fish treat it as something big to keep clear of |

## In a shared lagoon

Every creature is simulated by exactly one device. On the others, a **ghost**
runs the same step functions (so its body, tail and fins animate the same
way) but is pulled every step toward its owner's dead-reckoned word, and
never eats: a bite at another device's food is a request that device answers.
Its sounds and clouds (a ray bursting from the sand, a breath at the surface,
octopus ink) are its owner's to make: on a ghost they are muted, or they would
fire again at every step as the ghost is put back to its owner's word.
See [SHARING.md](SHARING.md#ghosts-anticipating-movement).
