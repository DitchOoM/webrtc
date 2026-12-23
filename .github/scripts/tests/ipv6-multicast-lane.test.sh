#!/usr/bin/env bash
# ipv6-multicast-lane.sh is green only when the name was carried, and it leaves the simulator as it found it.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir "$work/bin"
cat > "$work/bin/xcrun" <<'X'
#!/usr/bin/env bash
echo "$*" >> "$CALLS"
case "$2" in
  list) echo "    a phone (UDID-1) ($STATE)" | { [ "$STATE" = Booted ] && cat || true; } ;;
  spawn) printf '%s\n' "$SAYS"; exit "$RC" ;;
esac
X
printf '#!/bin/sh\n' > "$work/test.kexe"
chmod +x "$work/bin/xcrun" "$work/test.kexe"

fails=0
expect() { # name, wanted exit, state, exit of the test, what it says, whether it is shut down
  local rc=0 shut=no
  : > "$work/calls"
  CALLS="$work/calls" STATE=$3 RC=$4 SAYS=$5 PATH="$work/bin:$PATH" bash "$here/../ipv6-multicast-lane.sh" "$work/test.kexe" UDID-1 >/dev/null 2>&1 || rc=1
  grep -q 'simctl shutdown UDID-1' "$work/calls" && shut=yes
  if [ "$rc" = "$2" ] && [ "$shut" = "$6" ]; then echo "ok: $1"; else echo "FAIL: $1 (exit $rc, shut down $shut)"; fails=1; fi
}
expect "carried" 0 Shutdown 0 "IPV6-MULTICAST carried" yes
expect "a simulator that was up stays up" 0 Booted 0 "IPV6-MULTICAST carried" no
expect "a skip is red" 1 Shutdown 0 "IPV6-MULTICAST skipped: NoMulticast" yes
expect "a test that says nothing is red" 1 Shutdown 0 "[  PASSED  ] 0 tests." yes
expect "a failed test is red" 1 Shutdown 1 "IPV6-MULTICAST carried" yes
exit "$fails"
