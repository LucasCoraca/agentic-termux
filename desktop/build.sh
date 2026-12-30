#!/bin/sh
# Builds the background process, and a class archive that makes it start faster.
set -e
cd "$(dirname "$(readlink -f "$0")")"
# New files, not the old ones changed: one that is running keeps those it has open.
old=daemon/build/install.old
rm -rf "$old"
[ ! -d daemon/build/install ] || mv daemon/build/install "$old"
if ! ../gradlew -p "$PWD" installDist --console=plain -q; then
    rm -rf daemon/build/install
    [ ! -d "$old" ] || mv "$old" daemon/build/install
    exit 1
fi
rm -rf "$old"
lib=daemon/build/install/daemon/lib
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp/run"
# A short life in an empty place, recording the classes it loads.
env -u DBUS_SESSION_BUS_ADDRESS HOME="$tmp" XDG_RUNTIME_DIR="$tmp/run" XDG_CONFIG_HOME="$tmp/c" XDG_DATA_HOME="$tmp/d" XDG_CACHE_HOME="$tmp/k" \
    bin/agentic-daemon -XX:ArchiveClassesAtExit="$lib/daemon.jsa" -Dagentic.idleSeconds=0 >/dev/null 2>&1 || true
echo "Built. Start with bin/agentic-desktop"
