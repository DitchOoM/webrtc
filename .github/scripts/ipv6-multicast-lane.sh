#!/usr/bin/env bash
# The one lane in which the IPv6 mDNS group MUST carry a name. Everywhere else MdnsOverRealUdpTest may say that the host did not let it:
# Linux has no route for it on loopback, and macOS refuses it to programs that may not use the local network, a test started by Gradle or
# over ssh among them. A program inside a BOOTED simulator may, so the test's binary runs there, and a skip is red.
#
# Usage: ipv6-multicast-lane.sh <iosSimulatorArm64 test.kexe> <simulator udid>   (the simulator is booted if it is not, and left as it was)
set -euo pipefail
kexe=${1:?the test binary}
udid=${2:?a simulator}
[ -x "$kexe" ] || { echo "::error::no test binary at $kexe"; exit 1; }
kexe=$(cd "$(dirname "$kexe")" && pwd)/$(basename "$kexe")

shut_down() { xcrun simctl shutdown "$udid"; }
# Read whole before it is searched: a grep that stops early breaks the pipe, and pipefail makes "not booted" of a simulator that is.
booted=$(xcrun simctl list devices booted)
[[ $booted == *"$udid"* ]] || trap shut_down EXIT
xcrun simctl bootstatus "$udid" -b >/dev/null

test=com.ditchoom.webrtc.ice.MdnsOverRealUdpTest.theIpv6GroupCarriesTheNameOrTheCheckSaysThatItDoesNot
rc=0
out=$(xcrun simctl spawn "$udid" "$kexe" --ktest_filter="$test" 2>&1) || rc=$?
printf '%s\n' "$out"
[ "$rc" -eq 0 ] || { echo "::error::the test failed ($rc)"; exit 1; }
grep -qxF 'IPV6-MULTICAST carried' <<<"$out" || { echo "::error::the IPv6 group did not carry the name in the lane where it has to"; exit 1; }
