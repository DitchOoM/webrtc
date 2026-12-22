#!/bin/zsh
# usage: compile-loop.sh <log-prefix> <gradle tasks...>   (compile -> fix-bytecount -> compile, up to 12 rounds)
cd ~/git/webrtc-wt-s5; export ANDROID_HOME=$HOME/Library/Android/sdk
p=$1; shift
for i in 1 2 3 4 5 6 7 8 9 10 11 12; do
  nice ./gradlew -Pwebrtc.linux=false --no-watch-fs --no-scan --max-workers=6 --continue "$@" > $p.$i.log 2>&1
  if ! grep -q "Argument type mismatch: actual type is '\(Int\|Long\)', but 'ByteCount'" $p.$i.log; then echo "round $i: no more ByteCount errors"; break; fi
  python3 scripts/fix-bytecount.py $p.$i.log
done
