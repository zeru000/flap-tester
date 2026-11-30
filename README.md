# Flap Tester

An Android app that plays a Flappy-Bird-style game (desert theme, cactus pipes, a winged ball) by itself. It reads the screen, decides when to tap, and taps for you.

## Install

1. Open the **Actions** tab of this repo and click the newest green **Build APK** run.
2. Under **Artifacts**, download **FlapTester-apk** and unzip it.
3. Install `app-debug.apk` on the phone. Allow screen capture and turn on the app's Accessibility service.
4. Open the game. The bot starts once it sees the bird.

## Latest changes (30 Nov 2026)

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
| `..._Brain.java` | Tracks the bird and cactus, learns physics, decides tap / no tap (centre rule + planner) |
| `..._Params.java` | Learned values saved on the phone |
| `..._CaptureService.java` | Screen capture loop, run log (`runs.csv`) |
| `..._TapService.java` | Taps via Accessibility |
| `..._MainActivity.java` | The app screen (copy log, reset learning) |
| `tools__Sim.java`, `tools__T.java`, `tools__sim.sh` | PC tools: physics simulator and screenshot checker (not part of the app) |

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

- **30 Nov 2026:** any-colour bird detection; moving-gap tracking; gravity-curve speed estimate; clearance planner. Sim +10 % (+74 % on level gaps).
- **Earlier:** planner, emoji pickups, black-box trace in the log, tap statistics (TAPSTAT), cap-height fix in Vision, aim learning removed. Best real score about 610.
