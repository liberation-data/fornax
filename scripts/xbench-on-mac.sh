#!/usr/bin/env bash
# The cross-backend benchmark (fornax-bench's CrossBackend) on a Mac over SSH, against Metal: copies this working
# tree there as scripts/test-on-mac.sh does, builds the Metal libraries the workloads use, runs them, and brings the
# run folder back to out/xbench/metal, ready for `./gradlew :fornax-bench:xbench --args='merge ...'`.
#
#   scripts/xbench-on-mac.sh <host> [workload...]     e.g. scripts/xbench-on-mac.sh my-mac.local chat image song
#
# Needs what test-on-mac.sh needs (Xcode or its command line tools, JDK 25, CMake, Ninja), and the workloads' models in
# the Mac's Hugging Face cache. Shares test-on-mac.sh's folder there (FORNAX_MAC_DIR, default ~/fornax-test/src), so
# its engine checkouts and native build are reused.
#
# Env: XBENCH_MAC_MEM, the GB to book with the Mac's ~/.local/bin/heavy-lock (default 24: FLUX.2 [klein] with its text
# encoder, the largest workload that fits a 32 GB Mac, and the build). FORNAX_MAC_LOCK_WAIT as for test-on-mac.sh.
set -euo pipefail

usage='usage: scripts/xbench-on-mac.sh <host> [workload...]'
HOST=${1:?$usage}; shift
case $HOST in -*) echo "$usage" >&2; exit 1;; esac
DIR=${FORNAX_MAC_DIR:-fornax-test/src}
RDIR=$(printf '%q' "${DIR#\~/}")
ROOT=$(cd "$(dirname "$0")/.." && pwd)
OUT=$ROOT/out/xbench/metal

echo "==> copying the working tree to $HOST:$DIR"
(cd "$ROOT" && git ls-files -co --exclude-standard -z | tar -cf - --null --no-recursion --ignore-failed-read -T - 2> /dev/null) |
    ssh "$HOST" "mkdir -p $RDIR && cd $RDIR && find . -mindepth 1 -maxdepth 1 ! -name build ! -name engines-src ! -name .gradle -exec rm -rf {} + && tar -xf -"

status=0
args=$( (( $# )) && printf '%q ' "$@" || true )
lock='if [ -x "$HOME/.local/bin/heavy-lock" ]; then exec env HEAVY_LOCK_WAIT="${1:-}" "$HOME/.local/bin/heavy-lock" --gpu --mem "$2" fornax-mac-xbench -- "${@:3}"; else exec "${@:3}"; fi'
COMMIT=$(git -C "$ROOT" rev-parse --short HEAD)$(git -C "$ROOT" diff --quiet HEAD -- . 2>/dev/null || echo +changes)
ssh "$HOST" "cd $RDIR && XBENCH_COMMIT=$COMMIT bash -c $(printf '%q' "$lock") locked ${FORNAX_MAC_LOCK_WAIT:-''} ${XBENCH_MAC_MEM:-24} bash -s -- $args" <<'REMOTE' || status=$?
set -uo pipefail
[ -s "$HOME/.sdkman/bin/sdkman-init.sh" ] && { set +u; source "$HOME/.sdkman/bin/sdkman-init.sh"; set -u; }
export PATH="$HOME/.local/bin:$PATH"
major=$( (java -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1) || true)
if [ "${major:-0}" -lt 22 ] 2>/dev/null || [ -z "${major:-}" ]; then
    for jdk in $(ls -d "$HOME"/.sdkman/candidates/java/2[2-9]* "$HOME"/.sdkman/candidates/java/[3-9][0-9]* 2>/dev/null | sort -V -r); do
        export JAVA_HOME=$jdk PATH="$jdk/bin:$PATH"; break
    done
fi
echo "==> $(sw_vers -productName) $(sw_vers -productVersion), $(sysctl -n machdep.cpu.brand_string), $(( $(sysctl -n hw.memsize) / 1073741824 )) GB"
echo "==> native/build.sh metal llama sd acestep"
native/build.sh metal llama sd acestep > build-native.log 2>&1 || { tail -40 build-native.log; echo "native build failed (build-native.log on the Mac)" >&2; exit 3; }
echo "==> ./gradlew :fornax-bench:xbench -Pfornax.backend=metal --args='run out/xbench/metal $*'"
./gradlew --no-daemon -q :fornax-bench:xbench -Pfornax.backend=metal -Pxbench.commit="$XBENCH_COMMIT" --args="run out/xbench/metal $*"
REMOTE
[ "$status" -ne 125 ] || { echo "==> gave up waiting for $HOST's heavy-lock; nothing ran" >&2; exit 125; }

echo "==> the run folder to $OUT"
mkdir -p "$OUT"
ssh "$HOST" "cd $RDIR/out/xbench/metal && COPYFILE_DISABLE=1 tar -cf - ." | tar -xf - -C "$OUT"
exit $status
