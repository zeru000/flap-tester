# Handoff for the next Claude session (30 Nov 2026)

Read README.md first (install steps, file list, measured game facts). This file is what a new session needs on top of that.

## The person
- Not a developer, often on a phone. Short answers, exact click-by-click steps.
- **Goal: score over 2 000 before they install again.** Unclear whether they mean one run or the average; ask.
- They edit/build through GitHub; Actions builds `app-debug.apk` on every push. Replace all changed files together.

## Where things stand
- On GitHub `main` (commit b24641f): any-colour bird (white-ring detector), Play-again fix (emojis on the game-over screen looked like the bird), round-ball planner, exhaustive planner `plan3` with an imagined next cactus, tap-delay-proof first tap, flight tracker, settled physics learning, frame display timestamps.
- **Not yet tested on the real phone.** The last real log (22 runs, older version) averaged ~12 cactus; every tap was delivered (TAPSTAT 0 cancelled).
- Calibrated simulator (`tools__sim.sh`, values from the real video): ~51 cactus + 21 emoji = **~720 points per run**, **2 % of runs over 2 000**, best 194 cactus.

## Key findings (with numbers)
- A perfect player (`tools__Oracle.java`, full course knowledge) passes 300/300 cactus: the game is very beatable. Limits are the unseen next cactus and noise.
- Per noise source alone (current bot, cactus/run): none 203, frame jitter 140, gap-edge noise 135, bird-y noise 108, small movers 90, **tap delay +-30 ms 74**, video-sized movers 64.
- Deaths are mostly big height changes between gaps (high->low or low->high) at speed ~0.62 w/s: the climb rate (~0.33-0.37 h/s) or gravity can't cover the distance once the next gap is visible.
- Physics learning must settle (fast learning let noise shake g/flap/delay: 56 -> 123 cactus with y-noise).

## Tried and FAILED (don't repeat without a new idea)
- Leaning to mid-screen before the next gap is visible (old and new tries).
- Delay-proof checks on *future* planned flaps (any form: hard limit, 4/6/10-step check, ladder): worse (75 -> 55-63).
- Bigger tolerance on the current flap (>0.025 s): worse. Removing it: much worse (75 -> 38).
- Curve (quadratic) prediction of moving gaps: worse (64 -> 44-58).
- Faster re-flapping (0.10 s) with an aggressive tracker: worse; 0.16 s with gains 0.15/0.04 is the setting in use.
- Gap-edge averaging and 9 instead of 7 imagined heights: no measurable effect.

## Most useful next step
Get a run log from the phone with this version (as a file). The simulator was ~2.5x easier than the phone before; the new log shows how this version really does and whether the frame-timestamp change reduced the tap-delay spread (the biggest killer).

## Tools (PC, Java 17)
Put Brain/Vision/Params + tools__*.java (without prefixes) in `com/flaptester/bot/`, `javac -d out com/flaptester/bot/*.java`, then `./sim.sh games seed`, `./par.sh games seed... --` (parallel), `java ... Oracle courses maxCactus`, `Scan`/`Replay` for video frames (extract with `ffmpeg -fps_mode passthrough`).
