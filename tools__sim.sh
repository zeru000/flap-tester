#!/bin/bash
# usage: sim.sh games seed [extra -D opts]
export PATH=/usr/lib/jvm/java-17-openjdk/bin:$PATH
cd "$(dirname "$0")"
g=$1; sd=$2; shift 2
java -Dgames=$g -Dseed=$sd -Dwallmax=1e9 -Dramp=1 -Dlatj=0.02 -Demo=0.6 -Dampk=0.25 -Dfrqk=0.5 "$@" -cp out com.flaptester.bot.Sim 30 0.5 1.5 2 0.85 0.55 0.3 0.05 1.0 0.085 0.065 | grep -v "^fps"
