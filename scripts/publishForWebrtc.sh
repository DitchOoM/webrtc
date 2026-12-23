#!/bin/zsh
# usage: publishForWebrtc.sh <socket-checkout> <version-name>
# Publishes every socket module webrtc resolves (build and test runtime) to ~/.m2 under a NEW version name, then prints the line
# for gradle/libs.versions.toml. Never publishes anywhere but ~/.m2. Run it in a checkout (a worktree) that is not in use.
set -eu
checkout=$1
version=$2
case "$version" in *SNAPSHOT|*local*) ;; *) echo "use a snapshot or local version name" >&2; exit 2;; esac
if [ -d "$HOME/.m2/repository/com/ditchoom/io/$version" ]; then echo "version $version already exists in ~/.m2; pick a new name" >&2; exit 2; fi
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Library/Android/sdk}
cd "$checkout"
mods=(address outcome file io io-testkit io-loop sans-io sans-io-testkit sans-io-call network-monitor trace
  udp udp-natives tcp tcp-natives testkit transport-network)
tasks=(:publishToMavenLocal)
for m in $mods; do tasks+=(":$m:publishToMavenLocal"); done
nice ./gradlew -Pversion="$version" --max-workers=4 -Pkotlin.incremental=false --no-watch-fs "${tasks[@]}"
echo "socket = \"$version\"   # gradle/libs.versions.toml"
