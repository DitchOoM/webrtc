#!/usr/bin/env bash
# Guards the release-security rules of .github/workflows/*.yaml. Static, no network.
#   1. No pull_request_target / workflow_run trigger (GitHub blocks the first on public repositories,
#      and neither may ever run with secrets next to untrusted code).
#   2. Every third-party `uses:` is pinned to a 40-hex commit SHA (local ./ paths excepted).
#   3. Every actions/checkout sets persist-credentials: false.
#   4. Every workflow declares top-level `permissions:`.
#   5. Secrets other than GITHUB_TOKEN are named only in the two workflows that publish, and each job that
#      names them runs in `environment: release`.
#   6. No attacker-controlled event text (PR title/body, head ref, issue/comment text) inside a ${{ }}.
set -u
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root/.github/workflows" || exit 1
fail=0
bad() { echo "FAIL $1"; fail=1; }
ok() { echo "ok   $1"; }

if grep -nE '^\s*(pull_request_target|workflow_run)\s*:' *.yaml; then bad "pull_request_target / workflow_run used"; else ok "no pull_request_target or workflow_run"; fi

unpinned=$(grep -nE '^\s*(-\s+)?uses:' *.yaml | grep -vE 'uses:\s+\./' | grep -vE 'uses:\s+\S+@[0-9a-f]{40}(\s|$)')
if [ -n "$unpinned" ]; then echo "$unpinned"; bad "action not pinned to a commit SHA"; else ok "every action pinned to a SHA"; fi

missing=0
for f in *.yaml; do
  awk -v f="$f" '
    /uses:[ ]+actions\/checkout@/ { if (inco) { print f ": checkout without persist-credentials: false"; m=1 } inco=1; next }
    inco && /persist-credentials:[ ]+false/ { inco=0; next }
    inco && /^[ ]*-[ ]/ { print f ": checkout without persist-credentials: false"; m=1; inco=0 }
    END { if (inco) { print f ": checkout without persist-credentials: false"; m=1 } exit m }
  ' "$f" || missing=1
done
if [ $missing -ne 0 ]; then bad "checkout keeps credentials"; else ok "every checkout sets persist-credentials: false"; fi

np=""; for f in *.yaml; do grep -qE '^permissions:' "$f" || np="$np $f"; done
if [ -n "$np" ]; then bad "no top-level permissions in:$np"; else ok "every workflow has top-level permissions"; fi

for f in *.yaml; do
  names=$(grep -oE 'secrets\.[A-Za-z_]+' "$f" | grep -vE 'secrets\.GITHUB_TOKEN$' | sort -u)
  [ -z "$names" ] && continue
  case "$f" in
    publish-to-central.yaml|release.yaml)
      jobs_with_secrets=$(awk '/^  [a-z][a-z0-9-]*:/ {job=$1} /secrets\.(GPG|SIGNING|MAVEN)/ {print job}' "$f" | sort -u)
      for j in $jobs_with_secrets; do
        awk -v j="$j" '$1==j {on=1; next} on && /^  [a-z][a-z0-9-]*:/ {exit} on && /^    environment: release/ {found=1} END {exit !found}' "$f" \
          && ok "$f $j runs in environment: release" || bad "$f $j names secrets without environment: release"
      done ;;
    merged.yaml)
      # The caller may only forward them with `secrets: inherit`; the called job holds the environment.
      grep -nE 'secrets\.(GPG|SIGNING|MAVEN)' "$f" && bad "merged.yaml names publish secrets itself" || ok "merged.yaml names no publish secret" ;;
    *) bad "$f names secrets: $names" ;;
  esac
done

if grep -nE '\$\{\{[^}]*(github\.event\.(pull_request|issue|comment|review|head_commit|commits)|github\.head_ref|github\.event\.workflow_run)[^}]*\}\}' *.yaml; then
  bad "attacker-controlled event text inside an expression"; else ok "no attacker-controlled event text in expressions"; fi

[ $fail -eq 0 ] && echo "workflow-security: all passed"
exit $fail
