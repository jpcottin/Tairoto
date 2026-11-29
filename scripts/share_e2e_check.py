#!/usr/bin/env python3
"""Checks the logs of a lagoon shared across devices (see share-e2e.sh).

Every device writes one JSON line per event to files/net-log.jsonl. From all
of them together, for every creature: who simulated it when, in shared time
(a device starts at "took" and stops at "released"; the host simulates its
whole lagoon to begin with). Then:

  exactly once   no two devices ever simulate a creature at the same moment;
                 between owners a creature goes unsimulated only for as long
                 as changing hands takes; at the end each has one owner.
  food           what was dropped was eaten, decomposed or is in the water,
                 wherever it drifted.
  the frenzy     fish came over to the middle screen for the food.
"""
import json
import sys
from collections import defaultdict
from pathlib import Path

TOLERANCE_S = 0.05  # the clocks agree to a few ms between emulators; allow more
# Changing hands takes a round trip to the host; an offer nobody takes runs out after 0.5 s.
MAX_GAP_S = 1.5
# The host takes over a device it has not heard from for this long (ShareConfig.lostS).
LOST_S = 2.5


def events(path):
    out = []
    p = Path(path)
    if not p.exists():
        return out
    for line in p.read_text(errors="replace").splitlines():
        i = line.find('{"ev"')
        if i < 0:
            continue
        try:
            out.append(json.loads(line[i:]))
        except json.JSONDecodeError:
            pass
    return out


def main(out_dir, serials):
    out = Path(out_dir)
    logs = {s: events(out / f"{s}.log") for s in serials}
    failures = []

    def check(ok, what):
        print(("  ok    " if ok else "  FAIL  ") + what)
        if not ok:
            failures.append(what)

    slot = {}
    for s, ev in logs.items():
        share = [e for e in ev if e["ev"] == "share"]
        if share:
            slot[s] = share[-1]["self"]
    print("Devices: " + ", ".join(f"{s} = slot {slot.get(s, '?')}" for s in serials))
    check(len(slot) == len(serials), f"all {len(serials)} devices are in the lagoon")
    host = next((s for s, v in slot.items() if v == 0), None)
    check(host is not None, "one of them is the host")
    if host is None:
        print("FAIL")
        return 1

    statuses = {s: [e for e in ev if e["ev"] == "status"] for s, ev in logs.items()}
    check(all(any(st["devices"] == len(serials) for st in statuses[s]) for s in serials),
          "every device saw every screen on the table")

    # ---- exactly once, the whole time
    scene = next((e for e in logs[host] if e["ev"] == "scene"), None)
    check(scene is not None, "the host logged its scene")
    if scene is None:
        print("FAIL")
        return 1
    ids = set(scene["ids"])
    # How far each device's shared clock may be off: half its longest round trip to the host (s).
    # By slot: a device that rejoins comes back under a new one.
    clock_err = {}
    for st in statuses.values():
        for e in st:
            if e.get("rtt", -1) > 0:
                clock_err[e["self"]] = max(clock_err.get(e["self"], 0.0), min(1.0, e["rtt"] / 2000.0))
    # The logs are read one device after another while the lagoon swims on: each is cut where
    # the first one read ends, so none has news the others' logs could not have had yet.
    log_end = min(max(e["t"] for e in ev if "t" in e) for ev in logs.values() if any("t" in e for e in ev))

    def shares(ev):
        """A device's log in stretches, one per time it joined (or hosted): (slot, events, end)."""
        out, cur, self_ = [], [], None
        for e in ev:
            if e["ev"] == "share":
                if self_ is not None:
                    out.append((self_, cur, None))
                self_, cur = e["self"], [e]
            elif e["ev"] == "left" and self_ is not None:
                # Stopped simulating there and then (older logs did not say when: its last word).
                end = e.get("t", max((x["t"] for x in cur if "t" in x), default=float("-inf")))
                out.append((self_, cur, end))
                self_, cur = None, []
            elif self_ is not None:
                cur.append(e)
        if self_ is not None:
            out.append((self_, cur, None))
        return out

    intervals = defaultdict(list)  # id -> [(start, end, slot)]
    for s, ev in logs.items():
        if s not in slot:
            continue
        for who, part, end in shares(ev):
            open_at = {}
            # What each device simulates from the start: listed in its own scene line ("mine"), or, in
            # logs from before that was written, the host's whole lagoon.
            own = next((e for e in part if e["ev"] == "scene"), None)
            if own is not None and "mine" in own:
                for cid in own["mine"]:
                    open_at[cid] = float("-inf")
                    ids.add(cid)
            elif who == 0:
                for cid in ids:
                    open_at[cid] = float("-inf")
            # In the order they happened (the order written): a device's estimate of the shared clock
            # can step back a little when a better answer from the host comes in.
            for e in (e for e in part if e["ev"] in ("took", "released") and e["t"] <= log_end):
                cid = e["id"]
                ids.add(cid)
                if e["ev"] == "took":
                    open_at.setdefault(cid, e["t"])
                elif cid in open_at:
                    intervals[cid].append((open_at.pop(cid), e["t"], who))
            for cid, st in open_at.items():
                intervals[cid].append((st, float("inf") if end is None else max(st, end), who))
    # When each device was out of touch with the host (its lease lapsed): it simulates nothing then.
    fenced = defaultdict(list)  # slot -> [(start, end)]
    for s, ev in logs.items():
        if s not in slot:
            continue
        since = {}
        for e in sorted((e for e in ev if e["ev"] == "fenced"), key=lambda e: e["t"]):
            who = e["self"]
            if e["fenced"] and who not in since:
                since[who] = e["t"]
            elif not e["fenced"] and who in since:
                fenced[who].append((since.pop(who), e["t"]))
        for who, t in since.items():
            fenced[who].append((t, float("inf")))

    def out_of_touch(who, a, b):
        """True if [who] was out of touch with the host at some moment between a and b."""
        return any(f0 < b and f1 > a for f0, f1 in fenced[who])

    # Devices that left (or were let go) during the run take their own creatures home with them:
    # those are gone from the lagoon, not lost. A device's slot is new each time it joins.
    departed, mine = set(), {}
    for s, ev in logs.items():
        current = None
        for e in ev:
            if e["ev"] == "share":
                current = e["self"]
            elif e["ev"] == "scene" and "mine" in e:
                mine[e["self"]] = set(e["mine"])
            elif e["ev"] == "left" and current is not None:
                departed.add(current)
            elif e["ev"] == "lost":
                departed.add(e["device"])
    went_home = set().union(*(mine.get(d, set()) for d in departed if d != 0)) if departed else set()
    # When each device left on its own (its link closed, or it stopped), by slot.
    left_at = {who: end for ev in logs.values() for who, _, end in shares(ev) if end is not None}
    # Devices the host gave up on (not heard from in time, or their link closed), and when.
    given_up = [(e["device"], round(e["t"], 1)) for e in logs[host] if e["ev"] == "lost"]

    overlaps, gaps, lost, pauses = [], [], [], []
    for cid in sorted(ids):
        ivs = sorted(intervals.get(cid, []))
        for a, b in zip(ivs, ivs[1:]):
            # Each stretch is stamped on its own device's estimate of the shared clock.
            tolerance = TOLERANCE_S + clock_err.get(a[2], 0.0) + clock_err.get(b[2], 0.0)
            if b[0] < a[1] - tolerance:
                overlaps.append((cid, a, b))
            elif a[2] == b[2]:
                # The same device stopped and started again: out of touch with the host for a
                # moment (fenced), it simulates nothing until the host answers. Safe, not a hand-over.
                if b[0] - a[1] > MAX_GAP_S:
                    pauses.append((cid, a, b))
            elif a[2] in left_at and 0 <= left_at[a[2]] - a[1] < MAX_GAP_S and b[0] - a[1] <= LOST_S + MAX_GAP_S:
                # Its device left without handing it over, or just after offering it (its link dropped:
                # the offer never arrived). Nobody simulates it
                # until the host takes over (lostS). Whether a device should have lost touch is checked below.
                pauses.append((cid, a, b))
            elif b[0] - a[1] > MAX_GAP_S:
                # Handed to a device that lost touch with the host meanwhile: it may not simulate
                # until the host answers again. That is the lease doing its job, a pause like the
                # ones above, not a hand-over that took too long.
                # Or offered by a device that lost touch right after: its offer waited on that link.
                if out_of_touch(b[2], a[1], b[0]) or out_of_touch(a[2], a[1], b[0]):
                    pauses.append((cid, a, b))
                else:
                    gaps.append((cid, a, b))
        last = ivs[-1] if ivs else None
        # At the end each is simulated somewhere, unless it was changing hands right then.
        if cid in went_home:
            continue
        if last is None or (last[1] != float("inf") and log_end - last[1] > MAX_GAP_S):
            lost.append((cid, last))
    check(not given_up, "no device lost touch with the lagoon" +
          (f" (the host gave up on slot, at: {given_up})" if given_up else ""))
    took = sum(1 for ev in logs.values() for e in ev if e["ev"] == "took")
    print(f"  {took} hand-overs; {len(ids)} creatures; {sum(len(v) for v in intervals.values())} stretches of ownership")
    check(took >= 10, "fish swam from screen to screen (at least 10 hand-overs)")
    check(not overlaps, "no creature was ever simulated by two devices at once" +
          (f" ({len(overlaps)}, first {overlaps[0]})" if overlaps else ""))
    check(not gaps, f"no creature went unsimulated longer than {MAX_GAP_S}s while changing hands" +
          (f" ({len(gaps)}, first {gaps[0]})" if gaps else ""))
    if pauses:
        longest = max(b[0] - a[1] for _, a, b in pauses)
        print(f"        {len(pauses)} pauses of a device out of touch with the host (longest {longest:.1f}s): safe, not slow hand-overs")
    check(not lost, "every creature is simulated by one device at the end" +
          (f" ({len(lost)} not: {lost[:3]})" if lost else ""))

    # ---- food
    last = {s: st[-1] for s, st in statuses.items() if st}
    keys = ("dropped", "eaten", "decomposed", "sent", "received", "water")
    total = {k: sum(st.get(k, 0.0) for st in last.values()) for k in keys}
    print("  food (mg): " + ", ".join(f"{k} {total[k]:.2f}" for k in keys))
    check(total["dropped"] > 1.0, "food was dropped")
    check(total["eaten"] > 0.5, "food was eaten")
    in_flight = total["sent"] - total["received"]
    accounted = total["eaten"] + total["decomposed"] + total["water"] + in_flight
    # The devices' last statuses are up to 2 s apart, so allow what moves in that time.
    check(abs(total["dropped"] - accounted) <= max(1.0, 0.05 * total["dropped"]),
          f"no food lost or counted twice (dropped {total['dropped']:.2f}, accounted for {accounted:.2f})")
    sent = sum(1 for ev in logs.values() for e in ev if e["ev"] == "food_sent")
    print(f"  {sent} pieces of food drifted onto another screen")

    # ---- one floor: every engine draws what its scene holds, and every screen the host's floor
    floors = {s: [e for e in ev if e["ev"] == "floor"] for s, ev in logs.items()}
    if all(floors.values()):
        last_floor = {s: f[-1] for s, f in floors.items()}
        kinds = ["coral_head", "branching_coral", "giant_clam", "stone"]

        def drawn(f):
            return sorted((d[0], kinds[d[1]], round(d[2], 2), round(d[3], 2)) for d in f["engine"])

        def meant(f):
            return sorted((d[0], d[1], round(d[2], 2), round(d[3], 2)) for d in f["scene"])

        check(all(drawn(f) == meant(f) for f in last_floor.values()),
              "every engine draws the decorations its lagoon holds")
        # A device that left by the end (and had not joined again) shows its own floor at home.
        def in_lagoon(s):
            last = [e for e in logs[s] if e["ev"] in ("share", "left")]
            # Joined last, and not let go by the host under that slot since.
            return bool(last) and last[-1]["ev"] == "share" and last[-1]["self"] not in departed
        sharing = {s: f for s, f in last_floor.items() if in_lagoon(s)}
        away = sorted(set(last_floor) - set(sharing))
        if away:
            print(f"        not in the lagoon at the end (left, maybe rejoining): {', '.join(away)}")
        check(all(meant(f) == meant(last_floor[host]) for f in sharing.values()),
              f"every screen in the lagoon shows the host's floor ({len(last_floor[host]['scene'])} decorations)")

    # ---- the frenzy drew fish onto the middle screen
    mid = serials[len(serials) // 2]
    arrived = sum(1 for e in logs[mid] if e["ev"] == "took")
    check(arrived >= 5, f"fish came over to the middle screen for the food ({arrived})")

    print("PASS" if not failures else f"FAIL: {len(failures)} check(s)")
    return 0 if not failures else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1], sys.argv[2:]))
