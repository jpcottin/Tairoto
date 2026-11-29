# Design

The choices that shape Tairoto, and why. How they are built is in
[ARCHITECTURE.md](ARCHITECTURE.md) and the documents beside it.

## A lagoon, not a game

There is nothing to win, no score, no timer, nothing to collect. You look,
you tap the glass, you feed the fish, you rearrange the floor, you add a fish
you drew. The app is meant to be left running: on a table, as a wallpaper, as
a screensaver, on a TV in the background. Everything it does should be calm
enough to watch for a long time and lively enough to reward a closer look.

## Life size, seen from above

The view is straight down, as through the surface of shallow water, and
**everything is life size**: a 25 mm manini is 25 mm long on any screen,
because the tank is measured in millimetres and each screen knows its own
physical size. This one rule pays off everywhere:

- a phone and a tablet laid side by side show the same fish at the same size,
  so one lagoon can run across both;
- depth reads naturally: deeper things are smaller, move less as you pan, and
  cast shadows further away on the sand;
- a TV across the room is drawn larger than life (as if 240 mm wide), so the
  fish look the size they would in your hand; a watch starts zoomed out, since
  a life-size fish would fill it.

## Real creatures, behaving as they do

The species are animals of a Polynesian lagoon, called by their Tahitian names
first, with their common and scientific names in the picker. Each moves the
way its kind does: chromis in tight schools that dive into branching coral when
frightened, a turtle that rests on the sand and climbs to breathe, an eagle
ray that buries itself until only its eyes show, an octopus that walks on soft
arms, camouflages and inks, a hermit crab that slams into its shell, a reef
shark on a slow solitary patrol. Their numbers (speeds in body lengths per
second, depths, shyness, appetite) are data, so a species is tuned, not
scripted.

## Drawn at run time

There are no sprites and no textures (except a fish you draw yourself).
Sand, caustics, water and every creature are computed each frame, by a C++
simulation and Vulkan shaders. That is what lets a fish bend into a turn,
beat its tail faster when it hurries, cast a shadow that softens as it rises,
and look a little different from its neighbours.

## Touch as if it were water

- A **tap** knocks on the glass: rings spread, nearby fish dart away as the
  knock reaches them, a clam shuts. At night, the tap lights up the plankton.
- **Dragging** sprinkles flakes along the finger's path; a **long press** drops
  a pellet. Food drifts, sinks, settles and goes off; fish come from as far as
  they can smell it.
- **Two fingers** pinch to look closer and pan to look around; a double tap
  zooms. In a shared lagoon each screen stays life size where it lies on the
  table, so there is nothing to pan.
- The **pencil** turns the lagoon into an edit mode: move, turn and remove
  decorations, place new ones, net a creature. Everything can be undone.

The controls float over the water as dark glass, so the lagoon always fills
the screen.

## One lagoon across devices

Several devices on a table become windows onto **one** lagoon, laid out as
they really lie: a fish swimming off one screen comes in on the next, food
dropped on one draws fish from the others. Joining works on a shared Wi-Fi
network or without one (Wi-Fi Direct, Bluetooth), and a guest brings its own
fish along. Laying the screens out is physical too: swipe a finger from one screen
onto the next and they line up. The hard parts (no fish simulated twice, none
lost, no food counted twice) are invisible when they work; see
[SHARING.md](SHARING.md).

## Every screen, its own way

The same lagoon on a phone, a foldable, a tablet, a desktop window, a TV and a
watch, each laid out for its size and input:

- on a wide screen, the picker, sharing and settings open as a pane beside the
  lagoon; on a phone, as a sheet over it; folding moves them between the two;
- on a TV, a cursor driven by the remote, focus rings on the buttons, and zoom
  buttons in the bar, since a remote has no other way to zoom;
- on a watch, a small lagoon of its own, the crown to zoom, and a gear for the
  time of day;
- behind the home screens as a live wallpaper, and as a screensaver.

## Kind to the device

- **Quality follows the device.** In Auto mode a governor watches the frame rate,
  the work per frame and the thermal headroom: it steps down quickly before the
  device throttles and steps up slowly. Wallpaper, screensaver and watch always
  draw at the Low tier.
- **Nothing runs unseen.** The render thread and the sound stop when the lagoon
  is not on screen.
- **No account, no tracking.** No analytics, no ads, no sign-in. The network is
  used only to share a lagoon with devices you choose, and the permissions for
  it (local network, Bluetooth, nearby Wi-Fi devices) are asked for only when
  you share, never for location.

## Day and night

By default the lagoon follows the local time: bright at noon, gold at dawn and
dusk, blue and quiet at night, with plankton glowing where you tap. Settings
can hold it at day or night instead.

## Built to be checked

Every behaviour that can be tested is: the Kotlin core on the JVM, the C++
simulation on the computer, the UI on emulators, every screen against reviewed
screenshots on every form factor, and real multi-device sessions on two or
three emulators through a relay. Screenshot references change only after a
person has looked at them.
