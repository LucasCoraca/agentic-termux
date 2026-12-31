#!/bin/sh
# Every test, the independent parts side by side. Build first: ./build.sh
cd "$(dirname "$(readlink -f "$0")")"
logs=$(mktemp -d)
trap 'rm -rf "$logs"' EXIT
pids=
for file in test_daemon test_assistant test_browser; do
    for part in $(sed -n 's/^class \(.*Test\)(.*/\1/p' $file.py); do
        python3 -W ignore -m unittest "$file.$part" >"$logs/$file.$part" 2>&1 &
        pids="$pids $!:$file.$part"
    done
done
for file in test_*.py; do
    part=${file%.py}
    case $part in test_daemon|test_assistant|test_browser|test_design3d) continue ;; esac
    python3 -W ignore -m unittest "$part" >"$logs/$part" 2>&1 &
    pids="$pids $!:$part"
done
failed=0
report() {
    for entry in $pids; do
        part=${entry#*:}
        if wait "${entry%%:*}"; then
            echo "ok      $part ($(grep '^Ran' "$logs/$part"))"
        else
            echo "FAILED  $part"; cat "$logs/$part"; failed=1
        fi
    done
    pids=
}
report
# The 3D plugin's keep every processor busy, which makes the others miss their time limits: after them.
python3 -W ignore -m unittest test_design3d >"$logs/test_design3d" 2>&1 &
pids="$!:test_design3d"
lib=${DESIGN3D_LIB:-$HOME/.cache/agentic-desktop-tests/design3d-lib}
if command -v node >/dev/null && [ -d "$lib" ]; then
    for part in steps objects; do
        (DESIGN3D_LIB=$lib node design3d/process.mjs $part && echo "Ran $part") >"$logs/design3d_$part" 2>&1 &
        pids="$pids $!:design3d_$part"
    done
fi
report
exit $failed
