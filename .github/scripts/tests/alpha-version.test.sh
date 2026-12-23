#!/usr/bin/env bash
# alpha-version.sh: X.Y.0-alphaNN from the newest STABLE tag.
set -u
root="$(cd "$(dirname "$0")/../../.." && pwd)"
script="$root/.github/scripts/alpha-version.sh"
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
fail=0
check() { # name want-exit tags want-text
  printf '%s\n' $3 > "$work/tags"
  local out rc; out="$(bash "$script" "${5:-01}" "$work/tags" 2>&1)"; rc=$?
  if [ "$rc" = "$2" ] && grep -qF -- "$4" <<<"$out"; then echo "ok   $1"; else echo "FAIL $1 (exit $rc)"; echo "$out" | sed 's/^/    /'; fail=1; fi
}
check "0.35.6 -> 0.36.0-alpha01" 0 "v0.35.4 v0.35.6 v0.35.5" "version=0.36.0-alpha01"
check "the branch is named from it" 0 "v0.35.6" "branch=integrate/0.36-alpha01"
check "numeric order, not text order (0.9 < 0.35)" 0 "v0.9.9 v0.35.1 v0.10.0" "version=0.36.0-alpha01"
check "an alpha tag is not a stable tag" 0 "v0.35.6 v0.36.0-alpha01" "version=0.36.0-alpha02" 02
check "no stable tag refuses" 1 "v0.36.0-alpha01" "NO_STABLE_TAG"
check "alpha must be two digits" 1 "v0.35.6" "ALPHA_INVALID" 1
[ $fail -eq 0 ] && echo "alpha-version: all passed"
exit $fail
