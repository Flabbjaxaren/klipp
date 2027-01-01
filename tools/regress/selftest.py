#!/usr/bin/env -S uv run --no-project --python 3.13 --with numpy==2.3.5 python
"""
The regression run's own checks against deliberately broken files: each must fail, the unbroken file must pass.

From a run's output (R1_export.mp4 + R1_timeline.json, R6_export_0.mp4 + R6_timeline.json) it makes, losslessly, the
file as it is and broken variants of it, and runs them through the same decoding and checks as the phone run:

  R1 as rendered                         → pass
  R1 without its last two frames         → completeness (missing_slots)
  R1 with its last frame the one before  → identity
  R6 as rendered                         → pass
  R6 cut straight instead of the push    → push reference
  R6 with the incoming picture black     → push reference
  R6 pushing the other way               → push reference
  R6's black-incoming push, five times   → each of the five
  R5's freeze frame (made here)          → expected as the moving clip shows it; the right file passes
  R5 with the nearest source frame held  → identity, on just those slots
  a file that can't be decoded           → fails (never a pass on what couldn't be read)
  an unexpected error inside a run       → the run fails (runner / execution) with an exit code other than 0

Usage: selftest.py [run output dir]   (default: fixtures/ – the renders of build 155 on the OnePlus, scaled to 320×180,
                                       so it runs without a phone: CI does)
"""
import json, math, os, subprocess, sys, tempfile

import numpy as np

sys.argv, ARGS = sys.argv[:1], sys.argv[1:]
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import regress as r  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))

W, H = 640, 360


def frames_of(path):
    """The file's frames (gray, W×H) and their times."""
    raw = subprocess.run(["ffmpeg", "-v", "error", "-i", path, "-fps_mode", "passthrough", "-vf", f"scale={W}:{H}:flags=area,format=gray",
                          "-f", "rawvideo", "-"], capture_output=True, check=True).stdout
    imgs = np.frombuffer(raw, np.uint8).reshape(-1, H, W).copy()
    ts = [c[0] for c in r.video_codes(path)]
    assert len(ts) == len(imgs)
    return list(imgs), ts


def write(imgs, path):
    """Losslessly, at 25 fps from 0: frame k at k / 25 s."""
    p = subprocess.Popen(["ffmpeg", "-v", "error", "-y", "-f", "rawvideo", "-pix_fmt", "gray", "-s", f"{W}x{H}", "-r", "25", "-i", "-",
                          "-c:v", "libx264", "-qp", "0", "-pix_fmt", "yuv444p", path], stdin=subprocess.PIPE)
    for im in imgs:
        p.stdin.write(np.ascontiguousarray(im, np.uint8).tobytes())
    p.stdin.close()
    if p.wait() != 0:
        raise RuntimeError("ffmpeg failed")


def clip(cid, name, start, dur, src_in, speed=1.0, hold=None, **over):
    return {"id": cid, "item": r.CLIPS[name][0], "name": name, "start": start, "duration": dur, "sourceIn": src_in,
            "speed": speed, "hold": hold, "reverse": False, "enabled": True, **over}


def timeline_of(clips):
    return {"sequence": {"video": [{"enabled": True, "clips": clips, "transitions": []}]}}


def frozen(name, start, dur, src_in, off, hold_dur, speed=1.0):
    """A moving clip with a freeze frame put in [off] s into it, as clip.insertFrameHoldSegment leaves it: three pieces."""
    at, sec = round(start + off, 6), round(src_in + off * speed, 6)
    return [clip(1, name, start, off, src_in, speed), clip(2, name, at, hold_dur, sec, speed, hold=sec),
            clip(3, name, round(at + hold_dur, 6), round(dur - off, 6), sec, speed)]


def first_of_slot(name, start, src_in, slot):
    """The rule said without segment_slots, for a clip at speed 1 whose in point is a frame of its file: the first source
    frame later than half a slot before the slot (a frame belongs to the slot nearest its time)."""
    fps = r.CLIPS[name][1]
    t = src_in + (slot - 0.5) / r.FPS - start
    return math.floor(t * fps + 1e-6) + 1


def code_picture(code):
    """A picture with the code band alone (README: 16 blocks, white = 1, least significant bit left)."""
    row = np.repeat(np.array([255 if code >> b & 1 else 0 for b in range(16)], np.uint8), W // 16)
    return np.tile(row, (H, 1))


def freeze_cases(run, work):
    """R5's freeze frames: the expected picture against the moving clip's, then files with the right and a wrong frame."""
    cases = []

    def case(name, ok, summary):
        cases.append((name, True, {"ok": ok, "summary": summary}))

    # the sequence as it moved, without the freeze frame: the frozen slots hold what it shows on the first of them
    name, start, dur, src_in, off, hold_dur = "rq60.mp4", 4.0, 1.6, 1.5, 0.6, 0.6
    cid, sfps = r.CLIPS[name]
    pieces = frozen(name, start, dur, src_in, off, hold_dur)
    slot, n_hold = round((start + off) * r.FPS), round(hold_dur * r.FPS)
    moving, _, _ = r.expected(timeline_of([clip(1, name, start, dur, src_in)]))
    held, skip, _ = r.expected(timeline_of(pieces))
    by_hand = cid * 2048 + first_of_slot(name, start, src_in, slot)
    nearest = cid * 2048 + round(pieces[1]["hold"] * sfps)
    first = round(start * r.FPS)
    case("R5 the frozen slots hold the moving clip's frame",
         moving[slot] == by_hand and all(held[k] == by_hand for k in range(slot, slot + n_hold))
         and all(held[k] == moving[k] for k in range(first, slot)),
         f"slot {slot}: moving {r.describe(moving[slot])}, held {r.describe(held[slot])}, by hand {r.describe(by_hand)}")
    case("R5 the case tells the rule from the nearest frame", nearest != by_hand,
         f"nearest {r.describe(nearest)}, shown {r.describe(by_hand)}")

    # every place in the clip, other rates and speeds, in points between frames, an end close by
    wrong, checked, told = [], 0, 0
    for f, si, speed in [("rq60.mp4", 1.5, 1.0), ("rq60.mp4", 1.507, 1.0), ("rq50.mp4", 3.01, 1.0), ("rq30.mp4", 1.0, 1.0),
                         ("rq2997.mp4", 2.02, 1.0), ("rq24.mp4", 1.013, 1.0), ("rq120.mp4", 2.0, 0.25), ("rq60.mp4", 1.507, 1.5)]:
        moving, _, _ = r.expected(timeline_of([clip(1, f, start, dur, si, speed)]))
        for k in range(1, round(dur * r.FPS)):
            clips = frozen(f, start, dur, si, k / r.FPS, hold_dur, speed)
            got = r.expected(timeline_of(clips))[0][first + k]
            checked += 1
            told += got % 2048 != round(clips[1]["hold"] * r.CLIPS[f][1])
            if got != moving[first + k]:
                wrong.append((f, si, speed, k))
    case("R5 a freeze frame at every slot of eight clips", checked > 0 and told > 0 and not wrong,
         f"{checked - len(wrong)}/{checked} as the moving clip, {told} of them not the nearest frame" + (f"; first wrong {wrong[0]}" if wrong else ""))

    # a neighbour that isn't the same moving clip doesn't count: the clip begins at the freeze frame, on its first frame
    alone = r.expected(timeline_of(pieces[1:]))[0][slot]
    others = {"another file": {"item": 99}, "another speed": {"speed": 2.0}, "switched off": {"enabled": False}, "reversed": {"reverse": True},
              "a freeze frame": {"hold": src_in}, "a gap before the freeze frame": {"start": start - 0.04}}
    bad = [k for k, over in others.items() if r.expected(timeline_of([{**pieces[0], **over}] + pieces[1:]))[0][slot] != alone]
    case("R5 only a piece of the same moving clip counts", alone == nearest and alone != by_hand and not bad,
         f"alone {r.describe(alone)}, {len(others)} other neighbours" + (f", wrong with {bad}" if bad else ""))

    # files through the run's own check: right, then with the nearest frame held (what the check expected before)
    shifted = [{**c, "start": round(c["start"] - start, 6)} for c in pieces]
    exp, skip, _ = r.expected(timeline_of(shifted))
    end_slot = round((dur + hold_dur) * r.FPS)
    codes = [exp[k] for k in range(end_slot)]
    h0 = slot - first
    held_wrong = codes[:h0] + [nearest] * n_hold + codes[h0 + n_hold:]
    one_wrong = codes[:h0 + n_hold - 1] + [nearest] + codes[h0 + n_hold:]
    for label, cs, should_pass in [("R5 with the moving clip's frame held", codes, True), ("R5 with the nearest frame held", held_wrong, False),
                                   ("R5 with the nearest frame on the last frozen slot", one_wrong, False)]:
        p = os.path.join(work, label.replace(" ", "_").replace("'", "") + ".mp4")
        write([code_picture(c) for c in cs], p)
        run.identity_file("R5", label, p, exp, skip, end_slot=end_slot)
        cases.append((label, should_pass, run.results[-1]))
        if not should_pass:
            # it must fail on just the wrong slots, not on something else
            want = [k for k in range(end_slot) if cs[k] != codes[k]]
            detail = run.results[-1].get("detail") or {}
            case(label + ": just those slots", want and not detail.get("layout") and [b["slot"] for b in detail.get("identity", [])] == want,
                 f"{len(want)} slots")
    return cases


class Sink(r.Run):
    def __init__(self, out):
        self.ph, self.out, self.results = None, out, []
        os.makedirs(out, exist_ok=True)


class _MessagePhone(r.Phone):
    """The real clear_screencap against a scripted message bar and a simulated clock: nothing leaves this machine."""
    def __init__(self, up):
        self.up, self.now, self.asked, self.shots = up, 0.0, 0, []

    def call(self, tool, args=None, timeout=300):
        self.asked += 1
        return '#message "Projektet återställt" [0,0,10,10]' if self.up(self) else "nothing matches"

    def screencap(self, path):
        self.shots.append(self.now)
        with open(path, "w") as f:
            f.write(f"shot {len(self.shots)}")


def message_cases(work):
    cases = []

    def check(name, up, shots, covered, fails=False):
        ph = _MessagePhone(up)
        p = os.path.join(work, f"message_{len(cases)}.png")
        real = r.time.monotonic, r.time.sleep
        r.time.monotonic = lambda: ph.now
        r.time.sleep = lambda s: setattr(ph, "now", ph.now + s)
        got, error = None, None
        try:
            got = ph.clear_screencap(p)
        except RuntimeError as e:
            error = str(e)
        finally:
            r.time.monotonic, r.time.sleep = real
        ok = len(ph.shots) == shots and (error is not None) == fails and ph.now <= r.MESSAGE_WAIT_S + 1.0
        if not fails:
            ok &= (got is not None) == covered and open(p).read() == f"shot {shots}"
            ok &= not covered or (got != p and open(got).read() == "shot 1")
        cases.append((name, True, {"ok": ok, "summary": f"{len(ph.shots)} screenshots, {ph.now:.1f} s" + (f", {error}" if error else "")}))

    check("no message: one screenshot, no wait", lambda ph: False, 1, False)
    check("a message up, then gone: kept, one new screenshot", lambda ph: ph.now < 3.0, 2, True)
    check("a message appearing during the screenshot", lambda ph: ph.asked == 2, 2, True)
    check("a message leaving during the screenshot", lambda ph: ph.asked == 1, 2, True)
    check("a message that stays is an error", lambda ph: True, 1, True, fails=True)
    check("a new message over the second screenshot is an error", lambda ph: ph.asked in (1, 2) or len(ph.shots) == 2, 2, True, fails=True)
    return cases


def main():
    src = ARGS[0] if ARGS else os.path.join(HERE, "fixtures")
    work = tempfile.mkdtemp(prefix="selftest_")
    run = Sink(work)
    cases = []

    # R1: completeness and identity
    tl1 = json.load(open(os.path.join(src, "R1_timeline.json")))
    exp, skip, _ = r.expected(tl1)
    end = max(c["start"] + c["duration"] for t in tl1["sequence"]["video"] for c in t["clips"])
    end_slot = math.ceil(end * r.FPS - 1e-6)
    imgs, _ = frames_of(os.path.join(src, "R1_export.mp4"))
    variants = {
        "R1 as rendered": (imgs, True),
        "R1 without its last two frames": (imgs[:-2], False),
        "R1 with its last frame the one before": (imgs[:-1] + [imgs[-2]], False),
    }
    for name, (v, should_pass) in variants.items():
        p = os.path.join(work, name.replace(" ", "_") + ".mp4")
        write(v, p)
        run.identity_file("R1", name, p, exp, skip, end_slot=end_slot)
        cases.append((name, should_pass, run.results[-1]))

    # R6: the push against its reference
    tl6 = json.load(open(os.path.join(src, "R6_timeline.json")))
    track = tl6["sequence"]["video"][0]
    tr = track["transitions"][0]
    clips = {c["id"]: c for c in track["clips"]}
    t0, t1, cut = tr["start"], tr["start"] + tr["duration"], clips[tr["to"]]["start"]
    imgs, ts = frames_of(os.path.join(src, "R6_export_0.mp4"))
    window = [i for i, t in enumerate(ts) if t0 <= t < t1]
    plain_dark = imgs[[i for i, t in enumerate(ts) if t < t0 - 0.2][-1]]
    plain_light = imgs[[i for i, t in enumerate(ts) if t > t1 + 0.2][0]]

    straight = list(imgs)
    for i in window:
        straight[i] = plain_dark if ts[i] < cut else plain_light
    black = list(imgs)
    for i in window:
        e = r.push_progress((ts[i] - t0) / (t1 - t0), (cut - t0) / (t1 - t0))
        im = imgs[i].copy()
        im[:, int(math.ceil((1.0 - e) * W)):] = 0
        black[i] = im
    other_way = list(imgs)
    for i in window:
        other_way[i] = imgs[i][:, ::-1]
    variants = {
        "R6 as rendered": (imgs, True),
        "R6 cut straight instead of the push": (straight, False),
        "R6 with the incoming picture black": (black, False),
        "R6 pushing the other way": (other_way, False),
    }
    for name, (v, should_pass) in variants.items():
        p = os.path.join(work, name.replace(" ", "_") + ".mp4")
        write(v, p)
        run.push_file("R6", name, p, tl6)
        cases.append((name, should_pass, run.results[-1]))
    p = os.path.join(work, "R6_with_the_incoming_picture_black.mp4")
    for k in range(5):
        run.push_file("R6", f"the same black push, render {k + 1}", p, tl6)
        cases.append((f"R6 black incoming, render {k + 1} of 5", False, run.results[-1]))

    # R5: the freeze frames
    cases += freeze_cases(run, work)

    # a message over the app: waited out before the picture is judged, never retried because of its pixels
    cases += message_cases(work)

    # a file that can't be decoded: a fail, never a pass
    broken = os.path.join(work, "broken.mp4")
    with open(os.path.join(src, "R1_export.mp4"), "rb") as f:
        data = f.read()
    with open(broken, "wb") as f:
        f.write(data[: len(data) // 3])
    run.identity_file("R1", "a truncated file", broken, exp, skip, end_slot=end_slot)
    cases.append(("R1 from a truncated file", False, run.results[-1]))
    run.push_file("R6", "a truncated file", broken, tl6)
    cases.append(("R6 from a truncated file", False, run.results[-1]))

    # an unexpected error inside a run: a failed run with an exit code other than 0, the report says so
    code, report = runner_error(work)
    failed = any(x["test"] == "runner" and not x["ok"] for x in report.get("results", []))
    cases.append(("an error inside a run", False, {"ok": code == 0 or not failed,
                                                  "summary": f"exit code {code}, runner/execution {'failed' if failed else 'missing'}"}))

    print()
    ok = True
    for name, should_pass, res in cases:
        right = res["ok"] == should_pass
        ok &= right
        kinds = sorted({e["kind"] for e in (res.get("detail") or {}).get("layout", [])}) if isinstance(res.get("detail"), dict) else []
        print(f"{'RIGHT' if right else 'WRONG'}  {name}: {'passes' if res['ok'] else 'fails'} – {res['summary'][:110]}" + (f" {kinds}" if kinds else ""))
    print(f"\n{'all checks behave' if ok else 'A CHECK DID NOT BEHAVE'} ({work})")
    sys.exit(0 if ok else 1)


class _FakePhone:
    """A phone whose tool calls work until the run imports its clips – then the tool fails."""
    def __init__(self, *a):
        pass

    def forward(self):
        pass

    def callj(self, tool, args=None, timeout=300):
        if tool == "app_state":
            return {"version": "fake", "playhead": 0.0, "mode": "edit", "selected": None}
        if tool == "projects" and (args or {}).get("op") == "list":
            return [{"id": "user", "name": "the user's", "current": True}]
        return {}

    def call(self, tool, args=None, timeout=300):
        return ""

    def exec(self, command, params=None):
        raise RuntimeError("a tool failed")

    def adb(self, *a, **k):
        return "Fake"


def runner_error(work):
    """regress.main with a phone whose tool fails inside the run: its exit code and report."""
    out = os.path.join(work, "runner_error")
    real, real_sleep, argv = r.Phone, r.time.sleep, sys.argv
    r.Phone, r.time.sleep = _FakePhone, (lambda s: None)
    sys.argv = ["regress.py", "--serial", "fake", "--only", "R1", "--out", out]
    try:
        r.main()
        code = 0
    except SystemExit as e:
        code = e.code if isinstance(e.code, int) else 1
    finally:
        r.Phone, r.time.sleep, sys.argv = real, real_sleep, argv
    try:
        report = json.load(open(os.path.join(out, "report.json")))
    except Exception:
        report = {}
    return code, report


if __name__ == "__main__":
    main()
