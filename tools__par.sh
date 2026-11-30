#!/bin/bash
# par.sh games seeds... -- [opts]: runs sim.sh for several seeds in parallel, prints the average
g=$1; shift; seeds=(); while [ "$1" != "--" ] && [ -n "$1" ]; do seeds+=($1); shift; done; shift
d=$(mktemp -d -p "$PWD"); for sd in "${seeds[@]}"; do ./sim.sh $g $sd -Dlatj=0.03 "$@" > $d/$sd.txt & done; wait
cat $d/*.txt | grep -o 'cactus/run=[0-9.]*\|emoji/run=[0-9.]*\|max=[0-9]*\|planner: [0-9.]* ms' | paste -sd' ' | awk '{for(i=1;i<=NF;i++){split($i,a,"=");if($i~/^cactus/){c+=a[2];n++} if($i~/^emoji/)e+=a[2]; if($i~/^max/&&a[2]>m)m=a[2]}} END{printf "cactus/run %.1f  points/run %.0f  best run %d cactus\n",c/n,(c+e)/n*10,m}'
rm -r $d
