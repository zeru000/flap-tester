# Flap Tester

An Android app that plays a Flappy-Bird-style game (desert theme, cactus pipes, a winged ball) by itself. It reads the screen, decides when to tap, and taps for you.

## Install

1. Open the **Actions** tab of this repo and click the newest green **Build APK** run.
2. Under **Artifacts**, download **FlapTester-apk** and unzip it.
3. Install `app-debug.apk` on the phone. Allow screen capture and turn on the app's Accessibility service.
4. Open the game. The bot starts once it sees the bird.

## Update 6 (4 Dec 2026): taps no longer wait for late frames, correct flap height

Built from "Run log 3" (6 runs, 120-610 points). That log showed the game on this phone is much harder than the old
video the simulator copied: gaps shrink from 0.29 to 0.19 of the screen height by cactus 24 (video: 0.365 to 0.245),
and the speed reaches 0.60-0.65. The simulator is now matched to the log (it averages 36 cacti with the Update 5 bot;
the phone averaged ~33), and the "~1 650 points" quoted for Update 5 was for the old, easier game.
- **Taps no longer wait for the next frame.** About 1 frame in 10 arrives 50-300 ms late on this phone, and the bot
  could not tap until it came. In the simulator, removing those hiccups alone took the bot from 47 to 119 cacti. The
  pilot now says when it plans to tap next, and a separate timer thread fires that tap if no newer frame has been
  handled by then. Planning also counts on the next frame sometimes being late.
- **Correct flap height.** The bot placed each flap using its assumed flap height, then learned the flap height from
  that placement: a loop that drifted (0.079 of the screen learned, 0.068 real). It now finds the flap moment where the
  fall before it and the rise after it meet.
- **Less work per frame.** The old planner still ran on every frame only to fill log fields; it is skipped now, which
  leaves more time for vision and the pilot (fewer late frames).

Phone-matched simulator, the same 180 games for each: Update 5 bot 35.7 cacti on average (~360 points), Update 6
80.7 (~810 points, best 380 cacti). Update 6.1 adds a little more room above the bottom cactus (0.006 of the screen):
89 -> 102 cacti on average (~1 020 points) on 180 fresh games, best 469 cacti. 4 000 points is not reached yet. The run log now ends with "timerTaps=N", the number
of taps the timer fired.

## Update 5 (1 Dec 2026): fewer false balls, tilted cacti measured correctly

Vision fixes found while running the same bot on an iPhone (same game). On 637 frames of the 8.53 PM video the bot
now finds the ball in 615 of 619 gameplay frames (was 604). In all 28 frames where its answer changed, the new one is right:
- **No more "balls" on cactus caps and coins.** The round cracked caps and gold coins sometimes passed for the ball, so
  the pilot planned around a ball ~100 px away from the real one. A ball can't be inside a cactus, so those spots are
  now skipped, and once the ball's size is known, much smaller orange blobs are ignored.
- **Learned ball picture.** When the outline test fails (pale ball on a pale sky, ball next to a "+10"), the bot
  searches for the ball's own picture, learned from the frames where it was sure.
- **Tilted cacti** (later in the game) are measured at their lowest point instead of their middle, which sat up to
  ~150 px off.

The pilot's planning is unchanged (new tuning knobs are added but left at neutral). Simulator with realistic phone
noise, 120 games: ~140 cacti on average (~1 650 points); about a third of rounds pass 2 000 points.

## Update 4 (1 Dec 2026): new pilot, any-skin vision, presses "Play again" by itself

**Keeps playing until you stop it.** On the new game-over screen ("You helped the group fly ... meters") the big
"Play again" label made the button invisible to the bot, so it tapped a fallback spot (the leaderboard row) and then
paused. The button finder now handles that screen: tested on your screenshot, on all 4 774 gameplay frames of the
8.53 PM video (no false alarms) and on the older video. In a 10-minute test session it pressed "Play again" after all
17 games (0 stuck).

**New pilot (`Pilot.java`) decides every flap.** Built from the 8.53 PM gameplay video (score 0 -> 1 320):
- moving cactus gaps (they start at ~300 points, exactly where the old bot stalled) are perfect waves: 0.315 per second,
  +-0.048 of the screen height. The pilot predicts them, including how unsure it still is about a new one.
- plans every flap / no-flap choice ~2 s ahead, weighing the risk of touching each cactus edge.
- detects the exact moment each flap shows on screen and learns gravity, flap height and tap delay from it.

**Vision now sees any bird skin** (grey face in a white ring, as in the video): bird found in 99 % of frames (was 4 %),
cactus gap edges within ~2.5 px (top edge was wrong in 55 % of frames: score banner text, pale sky, dark shadow bands).

**New toggle: "Show what the bot sees"** (on the app screen, takes effect at the next Start). Draws over the game:
cyan box = bird it found, red lines = cactus gap edges it found (dashed = guessed), blue lines = where it expects the
gap to be when the bird arrives, magenta line + dots = the flight path and flaps it plans. The colours are ones the
bot's own vision ignores, because the screen capture records the drawing too. Leave it off for record attempts.

Simulator built from the video, realistic phone noise (tap delay 85 +- 30 ms): see the PR for the latest numbers.
**Not yet tested on the real phone** - please send a run log after 20+ runs.

## Status (30 Nov 2026, update 3): NOT yet at the 2 000-point goal

Target set by the owner: the bot should score **more than 2 000** before it is installed again.
This version is **not there yet** in the realistic simulator, so it is not recommended for installing yet.

| Version | Average points per run | Runs over 2 000 points | Best run |
|---|---|---|---|
| Update 2 (round ball) | ~440 | 0 % | ~100 cactus |
| **Update 3 (this)** | **~720** (51 cactus + 21 emoji) | **2 %** (5 of 240) | 194 cactus (~2 800 points) |

Measured in the simulator calibrated to the real game video, with realistic noise (240 runs).
The real phone was about 2.5x harder than the simulator in the last log, so real scores are expected to be lower.

### What changed in update 3
- **Exhaustive planner.** Every frame the bot checks every tap / no-tap sequence (1/30 s steps) up to the last cactus on screen.
- **Imagines the next cactus.** It isn't visible yet, so the bot considers it at 7 possible heights (0.29–0.69 of the screen) and picks the move that keeps the most of them reachable. This is what stops "high gap then low gap" deaths.
- **Delay-proof taps.** A tap is only chosen if it is safe when the flap lands 25 ms early *and* 25 ms late (the phone's delay varies that much).
- **Exact flap timing.** The moment each flap takes effect is computed from where the falling and rising curves meet (frame times alone are off by up to 33 ms).
- **Flight tracker.** Follows the bird using the physics, including flaps already sent but not yet visible, so the bot can flap again after 0.16 s instead of 0.2+ s.
- **Physics settle.** Gravity / flap height / delay are learned fast at first, then only slowly (noisy frames were shaking them).
- **Real frame times.** Uses the moment each screen frame was shown, not when it reached the app.
- Planner cost: about 1.4 ms per frame on a PC.

### What a perfect player could do
`tools__Oracle.java` tries every possible tap sequence on the same random courses, knowing the whole course in advance: it passed **300 of 300** cactus every time.
So the game is beatable far beyond 2 000; the remaining limits are the hidden next cactus and noise (tap-delay jitter is the biggest one).

## Earlier changes (30 Nov 2026, update 2): built from your real game video and run log

### Fixed: "Play again" is pressed automatically again
On the game-over screen, laughing emojis fall across the picture, and the bot took one of them for the bird.
It then thought a new run had started and tapped the middle of the screen instead of the button.
Now, whenever the black **Play again** button is visible, the run counts as over, nothing else on screen is treated as the bird, and the bot presses the button (again every 0.7 s if needed).
Checked by replaying the end of the real video through the bot's own code: it presses the button 0.7 s after it appears, and the falling emojis no longer start a fake run.

### Improved: the ball is round
Measured on the real video: at one pass the ball entered a low gap 0.03 screen-heights *above* the gap's top edge and survived, because only its round side passed the cactus corner.
The bot used to treat the ball as a square box, which near a cactus edge costs about 0.14 s of falling time, exactly what kills it when a high gap is followed by a low one (the most common real death in the log).
The planner now uses a round ball.

### What the real game looks like (measured from the video)
| | Start | ~300 points |
|---|---|---|
| Cactus speed | 0.47 screen-widths/s | 0.62 |
| Gap height | 0.29 of screen | 0.19-0.21 |
| Gap centre | anywhere 0.29-0.67 | same |

Gravity 1.09 screen-heights/s², one flap rises 0.084, the human flapped about once every 0.83 s.
Real log (22 runs): every tap was delivered (0 cancelled), about 28 frames/s, tap to visible flap 34-131 ms.

### Simulator now calibrated to the real game
`tools__sim.sh` uses the measured values above (speed and gap ramp, gap range, cactus width, round ball, tap delay).

| Version (calibrated sim, 450 runs) | Cactus per run | Points per run |
|---|---|---|
| Handoff version | 28.5 | 431 |
| Update 1 | 28.3 | 428 |
| **Update 2 (round ball)** | **30.2** | **460** |

The simulator is still about 2.5x easier than the real phone (the real log averaged about 12 cactus per run).
The reason is not found yet: tap delay, frame timing and vision noise were each measured and ruled out as the main cause.
**Please send the next run log (as a file) after 20+ runs with this version.**

## Earlier changes (30 Nov 2026, update 1)

### Fixed: any bird colour now works
The bot used to find the ball only by its orange/yellow colour, so a different skin (for example dark blue) stopped it completely.
It now falls back to a second detector that looks for the **white ring around the ball**, which every skin has.

Tested on the 6 reference screenshots, each recoloured to dark blue, navy, purple, black, cyan and red (36 images):
- the bird was found in all 36,
- its height matches the original detector within 0.2 % of the screen,
- with the bird erased from the picture, nothing is detected (no false bird).

The extra search costs about 1 ms per frame on a PC (it only runs when the orange detector finds nothing).

### Better control (tested in the simulator only)
- **Moving cactus:** the gap's up/down speed is now measured over the last 0.6 s instead of frame to frame, so slow movers are followed too (before, anything slower than 0.04 screen/s was treated as standing still).
- **Bird speed:** estimated by fitting a gravity curve through every frame since the last flap, instead of the last 3 frames, so it's much less noisy.
- **Planner:** for each tap/wait choice, it now computes how much room the bird keeps from every cactus over the next ~2 s. When the normal "stay in the middle" rule would leave little room, it picks the choice that keeps more.

Simulator results (600 runs each, realistic settings, gaps shrinking to 0.20 of screen height):

| Version | Cactus per run | Points per run |
|---|---|---|
| Previous version | 30.5 | 460 |
| **This version** | **33.6** | **506** |
| Previous, level gaps | 65.5 | 1031 |
| **This version, level gaps** | **113.7** | **1784** |

**Not yet proven on the real phone.** Please send a new run log (as a file) after 20+ runs.

### Why 10 000 points is not reachable in the simulator
The simulator places each gap at a random height (0.33–0.75 of the screen). Sometimes a very high gap is followed by a very low one, and the bird physically cannot fall far enough in time. Even a test bot with **zero noise that could see two gaps ahead** died about every 50 cacti. Reaching 10 000 points (1 000 cacti in a row) would need a game that never makes such jumps. Whether the real game does is unknown. A real log will show it.

Tip: one lucky run sets the high score, so leaving the bot running for hours raises the record without more code.

## Files

| File | What it does |
|---|---|
| `app__src__main__java__com__flaptester__bot__Vision.java` | Reads one screenshot: cactus gaps, bird (orange detector + any-colour ring detector), emoji pickups, Play-again button |
| `..._Brain.java` | Run tracking, scoring, log, start/restart taps; hands every flap decision to Pilot |
| `..._Pilot.java` | Update 4 controller: moving-gap prediction, 2 s risk planner, flap-moment detection |
| `..._Params.java` | Learned values saved on the phone |
| `..._CaptureService.java` | Screen capture loop, run log (`runs.csv`) |
| `..._TapService.java` | Taps via Accessibility |
| `..._MainActivity.java` | The app screen (copy log, reset learning) |
| `tools__Sim.java`, `tools__T.java`, `tools__sim.sh` | PC tools: physics simulator and screenshot checker (not part of the app) |
| `tools__Oracle.java`, `tools__par.sh` | PC tools: perfect-player check of a course; run the simulator on several seeds in parallel |
| `tools__Scan.java`, `tools__Replay.java` | PC tools: run Vision over video frames; replay video frames through Vision + Brain |

File names use `__` instead of `/` so they can be uploaded from a phone; the build puts them back into folders.
**Always replace all changed files together**, or the build fails.

## PC testing (needs Java 17)

Put `Brain.java Vision.java Params.java Sim.java T.java` (without the long prefixes) in a folder `com/flaptester/bot/`, then:

```
javac -d out com/flaptester/bot/*.java
java -cp out com.flaptester.bot.T screenshot.jpg                 # what Vision sees
java -Dring=true -cp out com.flaptester.bot.T screenshot.jpg     # force the any-colour detector
./sim.sh 100 1                                                   # 100 simulated runs, seed 1
```

Useful simulator switches: `-Doldplan=true -Dnofit=true -Dnogapfit=true` (previous behaviour), `-Dgcw=0.1` (level gaps), `-Dsee=2` (let the bot see further), `-Dtrace=1` (print the last frames before each death).

## History

- **30 Nov 2026 (update 3):** exhaustive planner that imagines the next cactus, delay-proof taps, flight tracker, settled physics, real frame times. Sim ~720 points per run, 2 % of runs over 2 000.
- **30 Nov 2026 (update 2):** Play-again fix (emojis on the game-over screen), round ball in the planner, simulator calibrated to the real video.
- **30 Nov 2026 (update 1):** any-colour bird detection; moving-gap tracking; gravity-curve speed estimate; clearance planner. Sim +10 % (+74 % on level gaps).
- **Earlier:** planner, emoji pickups, black-box trace in the log, tap statistics (TAPSTAT), cap-height fix in Vision, aim learning removed. Best real score about 610.
