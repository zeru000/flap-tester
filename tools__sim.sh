#!/bin/bash
# usage: sim.sh games seed [extra -D options]
# Defaults are calibrated to the real game video of 30 Nov 2026:
#   speed 0.47 -> 0.62 w/s over 30 cactus, gap 0.29 -> 0.20 h, gap centre 0.29-0.69 h, cactus width 0.26 w,
#   gravity 1.09 h/s^2, flap 0.084 h, tap delay 85 ms +-15 ms, ~28 fps with jitter, round ball radius 27 px
export PATH=/usr/lib/jvm/java-17-openjdk/bin:$PATH
cd "$(dirname "$0")"
g=$1; sd=$2; shift 2
java -Dgames=$g -Dseed=$sd -Dwallmax=1e9 -Dramp=1 -Dsramp=0.32 -Dhw=0.13 -Dgc0=0.49 -Dgcw=0.40 -Dlatj=0.015 -Demo=0.6 -Dampk=0.25 -Dfrqk=0.5 "$@" \
  -cp out com.flaptester.bot.Sim 28 0.5 1.5 2 0.90 0.47 0.3 0.05 1.09 0.084 0.085 | grep -v "^fps"
