# One lagoon, many screens

How several devices show one lagoon: how they find each other, what they say,
who simulates which creature, how a fish crosses from one screen to the next,
and how a screen keeps a fish moving smoothly between two pieces of news.

Everything here is in `core/world` (the session logic, pure Kotlin, tested on
the JVM), `core/net` (frames and the relay), `app/…/share` (finding lagoons
on Android) and `engine/src/main/cpp/sim/net.cpp` (ghosts and hand-overs in
the simulation).

- [The picture](#the-picture)
- [Finding each other](#finding-each-other)
- [The wire: frames and the relay](#the-wire-frames-and-the-relay)
- [The messages](#the-messages)
- [Joining](#joining)
- [The tick](#the-tick)
- [Ownership: one creature, one simulator](#ownership-one-creature-one-simulator)
- [A fish crosses an edge](#a-fish-crosses-an-edge)
- [Ghosts: anticipating movement](#ghosts-anticipating-movement)
- [Shared time](#shared-time)
- [Leases: never two simulators, even when the network splits](#leases-never-two-simulators-even-when-the-network-splits)
- [Food, bites and scent](#food-bites-and-scent)
- [The table: where every screen lies](#the-table-where-every-screen-lies)
- [Leaving](#leaving)
- [Numbers](#numbers)
- [Testing it](#testing-it)

## The picture

Every device runs the same simulation engine. The lagoon is one tank, in
millimetres; each screen is a window onto a part of it, laid out on a table
the way the devices really lie. One device is the **host**: it keeps the
lagoon, places the screens, and referees who simulates what. The others are
**guests**.

Every creature and every piece of food has exactly one **owner**, the only
device that simulates it. Every other device shows a **ghost** of it: drawn
and animated like any other creature, but steered toward what its owner says.

```mermaid
flowchart LR
    subgraph Host["Host (slot 0)"]
        HS[SharedTank<br/>referee: OwnershipRegistry]
        HE[engine]
        R[RelayServer]
    end
    subgraph G1["Guest (slot 1)"]
        S1[SharedTank]
        E1[engine]
    end
    subgraph G2["Guest (slot 2)"]
        S2[SharedTank]
        E2[engine]
    end
    HS <--> HE
    S1 <--> E1
    S2 <--> E2
    HS <-- "RelayLink (to itself)" --> R
    S1 <-- "Wi-Fi / Wi-Fi Direct / Bluetooth" --> R
    S2 <-- "Wi-Fi / Wi-Fi Direct / Bluetooth" --> R
```

The relay only forwards frames. All the decisions are in `SharedTank`, the
same class on every device; the host's copy also holds the referee.

## Finding each other

A host sharing nearby runs a `RelayServer` itself and makes it reachable up to
three ways at once. It connects to its own relay too, so the host and its
guests run exactly the same code from there on.

| Way | How it is announced | How a guest connects | Needs |
|---|---|---|---|
| Wi-Fi | NSD (mDNS) service `_tairoto._tcp`, with the relay's port | TCP to the host's address | the same network; Android 17 asks for the local-network permission |
| Wi-Fi Direct | the host creates a Wi-Fi Direct group with a name and passphrase it picks, then announces it through Wi-Fi Direct service discovery: a DNS-SD TXT record with `n` (lagoon name), `p` (relay port), `g` (group name), `k` (passphrase) | joins the group by name and passphrase (no invitation to accept on either side), then TCP to the group owner's address | Android 13 (`NEARBY_WIFI_DEVICES`, never for location) |
| Bluetooth LE | an advertisement whose service data is the number (PSM) of an L2CAP channel; the scan response carries the name | opens the L2CAP channel; no pairing | Android 12 for the permissions without location |
| A computer | nothing: you type its address | TCP to `relay` running on the computer (`10.0.2.2:7171` from an emulator) | for emulators and tests |

A lagoon heard of several ways is listed once, the fastest way first: Wi-Fi,
then Wi-Fi Direct, then Bluetooth. Lagoons not heard of lately drop off the
list. A lagoon is no secret: the Wi-Fi Direct passphrase travels in the open,
as the Bluetooth channel is unpaired.

## The wire: frames and the relay

Every connection to a relay carries **frames**:

```
 u32 length (of what follows) | u8 type | u16 from | u16 to | payload
```

| Type | | Payload |
|---|---|---|
| 1 `JOIN` | device → relay | `{session, name, host, version}` |
| 2 `WELCOME` | relay → device | `{slot, members: [{slot, name}]}` |
| 3 `PEER_UP` | relay → devices | a member |
| 4 `PEER_DOWN` | relay → devices | `{slot}` |
| 5 `DATA` | device ↔ device | one session message (below), untouched by the relay |
| 6 `REFUSED` | relay → device | `{reason}` |

`to` is a slot, `0xFFFF` for every other device of the session, `0xFFFE` for
the relay itself. The relay **stamps `from` itself**, so a device cannot speak
for another. Frames longer than 8 MB mean a broken stream and end it.

Until a connection has joined it is a stranger: its first frame may be no
larger than 16 KB, and it is let go if it has not joined within 10 s. A relay
takes at most 64 connections at once, and a lagoon at most 255 guests over its
life (food ids carry the slot in eight bits).

The first device into a session is its host and gets **slot 0**; the others
get 1, 2, 3… in the order they come, never reused within a session. When the
host goes, the session ends and everyone is let go: the referee cannot be
replaced. The relay runs one reading and one writing thread per connection,
so a slow device never holds up the others.

**Compression.** A link may be compressed with zlib, flushed at every frame
boundary so nothing waits in a buffer. The messages are JSON that say the
same things over and over, and shrink about six times; that is what makes
Bluetooth enough. A compressed stream begins with the zlib header byte `0x78`;
a plain one begins with the first byte of a frame length, which is 0 for any
frame under 16 MB. So the relay tells them apart from the first byte and
answers in kind.

```mermaid
flowchart TB
    M[Msg] -->|Wire.encode: JSON, discriminator 't'| T[text]
    T -->|Frame DATA from,to| F[frame bytes]
    F -->|CompressedPipe: zlib, sync flush| P[Pipe]
    P --> S1[SocketPipe: TCP]
    P --> S2[L2CAP channel]
```

## The messages

Session messages are `Msg` (`core/world/…/Link.kt`), JSON with the type in
field `t` and short field names. Positions are rounded to a hundredth of a
millimetre and angles to a thousandth of a radian before they go out.

| Group | Message | From → to | Says |
|---|---|---|---|
| Joining | `hello` | guest → host | my screen (mm, bezel), what I bring of my own lagoon, and, joining again, the key I had (`was`) |
| | `join` | host → guest | the lagoon as it is now, who owns what, where every screen lies, the host's time, and your key (`k`) |
| | `layout` | host → all | where every screen lies now |
| | `bye` | guest → host | I am leaving; I have stopped simulating |
| | `gone` | host → guest | I gave up on you; your creatures were taken over |
| Time | `ping` | guest → host | my time; also renews my lease; whether my lease has run out; how long my last ping took (`r`) |
| | `pong` | host → guest | your time back, and mine; and the pace to keep (`p`) |
| Motion | `states` | owner → near screens | the creatures I simulate, in full, at shared time `ts` |
| | `poses` | owner → near screens | between two `states`: only where they are and how they move |
| Ownership | `handoff` | owner → host and receiver | I stopped simulating this at epoch e+1; here is its last state |
| | `claim` | receiver → host | I take it at epoch e+1 |
| | `owner` | host → all | it is now this device's, at this epoch |
| The lagoon | `spawn`, `remove` | → all | a creature comes or goes |
| | `place`, `move`, `unplace` | → all | decorations |
| | `reset` | → all | start over with this lagoon |
| Food | `foods` | owner → near screens | the food I own |
| | `food_handoff` | owner → receiver | this piece drifted onto your screen; it is yours |
| | `bite` | eater's owner → food's owner | my creature bit your food, wanting so much |
| | `fed` | food's owner → eater's owner | it got this much |
| | `scents` | owner → others | where my food is, as a smell |
| Glass | `tap` | → neighbours | someone tapped my glass here |
| Table | `arrange`, `swipe`, `arranging` | → host | move a screen; a finger left or came onto an edge (when, and how sure of the clock); start or end arranging |

A creature's state, `NetCreature`, is enough to draw it and to carry on
simulating it: position and depth, heading, speed, vertical speed, behaviour
and its timer, hunger, cover, rest, alarm, target, den, what it has eaten,
startle. **The pose of the body (spine, fins, arms, legs) is not sent.** Every
device animates its own copy from the motion, so a fish crossing an edge
looks the same on both screens.

## Joining

```mermaid
sequenceDiagram
    participant G as Guest
    participant R as Relay
    participant H as Host
    G->>R: JOIN {session, name, host=false}
    R-->>G: WELCOME {slot 2, members}
    R-->>H: PEER_UP {slot 2}
    G->>H: hello {screen, brings: its fish and corals}
    Note over H: lays the screen to the right of the others,<br/>grows the tank if needed,<br/>puts what it brings under its screen (new ids)
    H->>G: join {scene, owners, layout, ts}
    H-->>R: layout (broadcast)
    H-->>R: spawn × each visitor (broadcast)
    loop every 4 ticks
        G->>H: ping {sent}
        H-->>G: pong {sent, host}
    end
```

A guest **brings its own lagoon**: its creatures and decorations, each placed
from the middle of its screen as the guest sees it. The host puts them under
that screen, however it lies on the table, with new ids. They are the guest's
to simulate from the start, carry its slot as their home, and go home with it
when it leaves. The host never saves them.

In `join`, every creature is where it swims at that moment (the host's own
creatures from its last exchange, the others from their owners' last
states), not where the saved lagoon had it.

## The tick

Each device runs `SharedTank.tick()` **15 times a second**. One tick is one
call into the engine (`exchange`), so the simulation pays one thread hop, not
dozens.

```mermaid
flowchart TB
    A[messages since last tick:<br/>ghost states, food, bites, taps, scents] --> B
    B[decide: which creatures to release,<br/>which to take] --> C
    C["engine.exchange(SimInput)"] --> D["SimOutput: what I own, what I released,<br/>my food, bites I took, bites I granted"]
    D --> E[offer released creatures: handoff]
    D --> F[hand food over: food_handoff]
    D --> G[answer bites: fed; send my bites: bite]
    D --> H[decide next hand-overs:<br/>my creatures now on another screen]
    D --> I[send states: near screens every tick, poses in between,<br/>everyone in full every 4th; food every 3rd; all × pace]
    I --> J[every 4th tick: ping the host]
```

`SimInput` is applied in a fixed order: releases, takes, ghosts, food, bites.

**Who hears about what.** A screen hears every tick about the creatures
within 45 mm of it (the *interest* margin), and about everything, in full,
every fourth tick; in between, only their `poses` (where they are and how
they move: about half the bytes), merged into the last full state. Food
within the margin goes every third tick: it drifts slowly and is
dead-reckoned between. When more than one screen wants news, states and
food go out **once as a broadcast** and the relay fans them out: a device's
own link is the narrow part (Bluetooth), the relay's are not. Scents go every
eighth tick.

**Keeping a narrow link from falling behind (pace).** A Bluetooth link
carries some 20 kB/s between emulators. When more goes in than comes out,
the delay grows in the Bluetooth stack's buffers, below the app, until pings
come back too late and the device is given up on. So every guest says, in
its `ping`, how long its last one took; when any is slower than 350 ms, the
host doubles the **pace** (1, 2, then 4) in its `pong`s, and every device then
sends states, food and scents that many times less often, until all pings
are back under 150 ms for 4 s. Pings, hand-overs, bites and food changing
hands are never slowed down. Another device's food is forgotten after 2 s
without news, longer than the slowest pace leaves between two words.

```mermaid
flowchart LR
    G[guest: ping says how long the last one took] --> H{host: slowest ping in the last 3 s}
    H -->|over 350 ms| U[pace × 2, up to 4]
    H -->|under 150 ms for 4 s| D[pace ÷ 2, down to 1]
    U --> P[every pong carries the pace]
    D --> P
    P --> S[every device: states, food and scents every pace-th time]
```

## Ownership: one creature, one simulator

The host keeps an `OwnershipRegistry`; every device keeps a mirror of it.
Each entry is an owner and an **epoch**, the number of times the creature has
changed hands. A hand-over takes two steps, and anything carrying an older
epoch is ignored.

```mermaid
stateDiagram-v2
    [*] --> Owned: register (epoch 0)
    Owned --> Offered: handoff(from = owner, epoch + 1)
    Offered --> Owned: claim(by = receiver, same epoch)<br/>new owner, epoch + 1
    Offered --> Owned: expire after 0.5 s<br/>same owner, same epoch
    Owned --> Owned: owner lost (silent 2.5 s)<br/>host takes it, epoch + 1
```

The rules the registry enforces:

- only the owner may offer, only at exactly the next epoch, and only one offer
  at a time;
- only the device it was offered to may claim it, at that epoch;
- until the claim, the old owner stays the owner. So a creature is **never
  owned twice, and never owned by nobody**;
- a device claims only a creature its own lagoon holds. Two devices adding a
  fish at the same moment when the lagoon has room for one more each keep
  their own, and the other's is refused there: such a fish is never handed to
  a device that does not have it, and an offer of one the host never took in
  is answered "keep it";
- an offer nobody claims is cancelled after half a second, and that creature
  is not offered again for two seconds, so a fish nosing along an edge does
  not bounce between offers.

## A fish crosses an edge

```mermaid
sequenceDiagram
    participant A as Device A (owner)
    participant H as Host (referee)
    participant B as Device B
    Note over A: tick n: the fish is shown on B's screen<br/>(3 mm inside it): decide to hand it over
    Note over A: tick n+1: stop simulating it (it becomes a ghost here)
    A->>H: handoff {id, A→B, epoch e+1, last state, ts}
    A->>B: handoff (same)
    Note over B: keep the state for the take
    B->>H: claim {id, B, e+1}
    Note over H: registry: owner B, epoch e+1
    H-->>A: owner {id, B, e+1}
    H-->>B: owner {id, B, e+1}
    Note over B: next tick: take it over,<br/>simulate from the handed state
    Note over A: stays a ghost, follows B's states
```

Between A's release and B's take, **nobody simulates the fish for a tick or
two**. Its ghosts drift on as it was going (see below), so nothing on screen
stops. The opposite never happens: B starts only on the host's word, after A
stopped.

The handed state is a creature's mind (hunger, behaviour, target), not
necessarily its body: B keeps the pose its ghost already had on B's screen
unless it is more than two body lengths and 10 mm away, so **the fish does not
jump at the edge**.

A creature is handed over only once it is 3 mm inside the next screen, at
its depth (see [the table](#the-table-where-every-screen-lies)), so a fish
swimming along a seam does not change hands at every wiggle. A creature in a
gap between two screens stays where it is.

## Ghosts: anticipating movement

States arrive 15 times a second at best, and late. Between two of them a
ghost has to keep moving like a fish, not a slideshow. Three things do that
(`engine/src/main/cpp/sim/net.cpp`):

1. **The news is aged.** Every state carries the shared time it was true at.
   On arrival it is moved forward along its heading at its speed (and depth
   at its vertical speed) by its age, capped at 0.6 s. That is where the fish
   probably is *now*.
2. **The news keeps moving (dead reckoning).** At every simulation step the
   owner's word is carried on the same way, so it keeps going between two
   messages.
3. **The ghost is pulled, not placed.** The ghost is animated by the same
   simulation as any creature (body, fins, wake). Every step its position,
   heading and speed close on the dead-reckoned word with a time constant of
   80 ms: most of the way in a tenth of a second. What it is doing (behaviour,
   hunger, target) is simply the owner's.

```mermaid
flowchart LR
    S["states {ts, x, y, z, heading, speed, vz…}"] --> A["age = now − ts<br/>(shared clock, ≤ 0.6 s)"]
    A --> P["predicted = pos + velocity × age"]
    P --> DR["every step: predicted += velocity × h"]
    DR --> PULL["ghost += (predicted − ghost) × (1 − e^(−h / 80 ms))"]
    PULL --> DRAW[animate and draw like any creature]
```

A ghost more than four body lengths plus 20 mm off, or 30 mm off in depth
(its first news, or news after a long silence), jumps to where it should be,
its body laid out straight behind it.

Food ghosts are aged the same way, from their velocity.

## Shared time

Every state is stamped with **shared time**, the host's clock. A guest
estimates it the NTP way, with its pings:

```
offset = host_time + rtt / 2 − local_time_on_arrival
```

Of the last eight samples, the one with the **shortest round trip** wins: it
had the least room for a queue to skew it. On the host, shared time is simply
its own clock.

## Leases: never two simulators, even when the network splits

A guest that loses touch must stop simulating before the host takes its
creatures over, even if neither can tell the other. That is done with a
**lease**:

- a guest simulates only while the host answered a ping it sent **less than
  2 s ago** (minus two ticks of margin). Pings go every fourth tick;
- the host takes over a guest's creatures only after hearing **nothing at all
  from it for 2.5 s**. `ShareConfig` refuses to start if that is not longer
  than a lease.

```
time since the guest was last heard  0 s ─────────── 2 s ───── 2.5 s ─────────▶
guest (lease from its last pong)     simulating ──────┤ fenced: stops simulating
host                                 waiting ──────────────────┤ takes its creatures over
                                                      └─ nobody ─┘
```

So after a split there is a stretch (half a second at most) when nobody
simulates the guest's creatures, and none when two do. A guest the host gave
up on is told `gone` and must start over with `hello`; anything else it says
is ignored.

A split can go one way only: the host still hears the guest, the guest hears
nothing back. Its lease runs out all the same, and its pings then say so
(`ping` with `f`, fenced): the host stops counting what it hears from that
guest, so after 2.5 s it takes the creatures over as if the guest were silent.

Only the host's word is believed for what only the referee says: `owner`,
`pong`, `layout` and `gone` from any other device are ignored (the relay stamps
who each message is from), and a `bye` counts only for the device that sends
it.

## Food, bites and scent

Food changes hands like creatures but **straight from owner to receiver**,
without the referee: a piece is the receiver's the moment the message
arrives, and the sender stopped simulating it before sending. Food ids carry the
slot of the device that made them in their top byte, so two devices never
make the same id.

A creature may bite food another device owns. The food's owner decides how
much it got (it breaks the crumbs off), and the answer chases the creature to
wherever it is simulated, across up to 12 hand-overs:

```mermaid
sequenceDiagram
    participant B as Device B (owns the fish)
    participant A as Device A (owns the food)
    Note over B: the fish bites a ghost flake
    B->>A: bite {food, creature, want mg, messiness}
    Note over A: remoteBite: takes it off the flake
    A->>B: fed {creature, got mg}
    Note over B: credit the fish (or pass it on<br/>to its new owner, hops + 1)
```

Food is never handed to a device that left between the decision and the
hand-over: it stays where it is. A guest that leaves hands its food to the host
before it says goodbye, so the food stays in the lagoon (a device that is lost,
rather than leaving, takes its food with it). Owners of food not heard of for
10 s, eaten or gone, are forgotten.

Every device keeps a **ledger**: dropped + received = eaten + decomposed +
sent + still in the water. Summed over the devices, no milligram is lost or
counted twice; the end-to-end test checks it.

**Scent.** Food far from a screen is not sent as food, only as a smell:
patches with how much food is in the water and on the sand. Fish on the
next screen follow it to the edge, and are handed over as they cross.

**Taps** on the glass go to the neighbours, so fish near the edge on the next
screen dart away too.

## The table: where every screen lies

The `Layout` holds every screen's **placement**: a rectangle on the table in
tank millimetres, and a turn in quarter turns (a phone lying across). The
host decides it; everyone follows `layout` messages.

```mermaid
flowchart LR
    subgraph table["the table (tank mm, seen from above)"]
        direction LR
        A["Guest A<br/>turns 0"] --- B["Host<br/>turns 0"] --- C["Guest B<br/>turns 1 (lying across)"]
    end
```

**Depth and parallax.** Every device looks at the lagoon from 180 mm above the
water, from one shared parallax point (the table's `origin`). Something at
depth *z* appears scaled toward that point:

```
scale(z) = 180 / (180 + z)
visibleAt(p, z) = origin + (p − origin) × scale(z)
```

So **which screen shows a creature depends on its depth**: a fish deep down
near a seam may be on one screen while one at the surface at the same x, y is
on the next. Hand-overs use `visibleAt`, so a fish changes hands where it
visibly crosses the edge.

**Arranging by hand.** While arranging, every screen shows its name. A
finger swiped off one screen and onto another sends two `swipe` messages,
each stamped with the shared time of the touch (not of when a busy device got
round to sending it) and with how far that device's estimate of the shared
clock may be off (half its round trip to the host, at most 1 s). The host
pairs a leaving with an entering on two different screens within 0.5 s plus
both uncertainties, so a slow link does not split one swipe in two. Then it
moves and turns the second screen so
the two lie edge to edge, both frames between them, the finger's path running
straight across. Screens can also be dragged on the share sheet's map, where
they snap against their neighbours.

A screen whose size changes (a foldable opened, a window stretched) says
`hello` again; it keeps its corner and its turn.

## Leaving

A device going to the background leaves: it stops simulating everything, then
says `bye`. The host takes its creatures over at once (it does not wait out a
lease, since the device said so), removes its screen from the layout, and
sends the creatures and decorations it brought home with it.

**Joining again.** A guest whose link broke (Bluetooth does drop) goes home
and tries to join again. Its `join` gave it a key, a random number only it
and the host know; it shows that key in its new `hello`. One device runs one
share, so the host knows its old self has stopped: it lets that one go at
once, as on a `bye`, instead of waiting out `lostS`, and what it brought goes
home first, so that all of it comes back with the device, even into a full
lagoon. A key the host never gave lets nobody go.

## Numbers

| | | In `ShareConfig` |
|---|---|---|
| Tick | 15 a second | `tickS` |
| Everything to everyone | every 4th tick | `farEveryTicks` |
| Ping (and lease renewal) | every 4th tick | `pingEveryTicks` |
| Scent | every 8th tick | `scentEveryTicks` |
| Food near another screen | every 3rd tick | `foodEveryTicks` |
| Slower, while a ping takes longer than | 350 ms: pace ×2, up to ×4 | `slowRttS`, `maxPace` |
| Back to full speed once pings take less than | 150 ms, for 4 s | `easyRttS` |
| Interest margin around a screen | 45 mm | `interestMm` |
| Inside the next screen before a hand-over | 3 mm | `insetMm` |
| An unclaimed offer is cancelled after | 0.5 s | `handoffTimeoutS` |
| No new offer for the same creature for | 2 s | `offerBackoffS` |
| Lease | 2 s | `leaseS` |
| Host takes over a silent device after | 2.5 s | `lostS` |
| A finger leaving and entering is one swipe within | 0.5 s, plus each device's clock uncertainty (≤ 1 s) | `swipePairS` |
| Ghost pull time constant | 80 ms | `net.cpp` |
| News aged at most | 0.6 s | `net.cpp` |
| Another device's food forgotten after | 2 s without news | `feeding.cpp` |

On the wire, a feeding frenzy has the busiest screen sending some 20–25 kB/s
after compression (it was 30–65 kB/s, nine tenths of it food, before food
was sent once to all, every third tick).

## Testing it

- **Unit tests on the JVM** (`core/world`): the registry's rules, clock sync,
  layouts and stitching, and whole sessions of several `SharedTank`s over a
  `FakeNetwork` with latency, devices that drop off, and links cut one way or
  both: a fish changes hands exactly once (three screens, sixty fish, a
  jittery network; a network that keeps breaking and mending), a device cut
  off stops simulating before the host takes over, food drifting and eaten
  across screens is never lost or doubled. With `bytesPerS`, the
  `FakeNetwork` is a narrow star like Bluetooth (each guest one link to the
  host, a set number of bytes a second each way, what does not fit waits): a
  feeding frenzy there drops no device, the pace rises and falls again, and a
  device that joins again with its key is let go at once.
- **`scripts/share-e2e.sh`**: three emulators through a relay on the
  computer (or nearby, `VIA=wifi` or `VIA=bluetooth`), a feeding frenzy on the
  middle screen, then checks from every device's log (`files/net-log.jsonl`,
  one JSON line per hand-over, in debug builds): no creature simulated by two
  devices at once, none unsimulated longer than 1.5 s while changing hands,
  no device the host had to give up on, every milligram of food accounted
  for, every screen drawing the host's floor. Each device's `status` line
  (every 2 s) has the bytes in and out, the round trip, the frames waiting on
  its link, and the bytes sent by kind of message (`sentBy`); when a link
  closes, `ended` says why, and the app's connection log is kept beside it
  (`*-share.txt`).
- **`scripts/arrange-e2e.sh`**: a real finger swiped across two emulators
  (`adb input`), checking that the host laid the screens side by side.

Both run in CI on every pull request.
