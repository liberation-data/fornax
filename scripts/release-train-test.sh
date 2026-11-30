#!/usr/bin/env bash
# release-train.sh against releases made up here (file: URLs): each thing that can be behind, the day's grace, and what
# can't be checked.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
F=$d/repos/liberation-data/fornax4j/releases; S=$d/repos/liberation-data/fornax-studio/releases; C=$d/fornax4j/jbang-catalog/HEAD
mkdir -p "$F" "$S" "$C"
ago() { jq -rn --argjson h "$1" '(now - $h * 3600) | floor | todateiso8601'; }
release() { jq -n --arg t "$1" --arg at "$(ago "$2")" --args '{tag_name: $t, published_at: $at, assets: [$ARGS.positional[] | {name: .}]}' -- "${@:3}"; }
all=(a.deb a.rpm a.dmg a.zip)
set_up() { release v1.2.3 "${1:-25}" > "$F/latest"; release v1.2.3 1 "${all[@]}" > "$S/latest"; echo '{"x": "org.fornax4j:fornax-cli:1.2.3"}' > "$C/jbang-catalog.json"; }
expect() {
  local want=$1 text=$2 got=0 out
  out=$(RELEASE_TRAIN_API=file://$d RELEASE_TRAIN_RAW=file://$d "$here/release-train.sh" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || { echo "FAILED: expected $want and '$text', got $got: $out"; exit 1; }
}
set_up; expect 0 "Studio and the JBang catalog are on it"
release v1.2.2 900 "${all[@]}" > "$S/latest"; expect 1 "latest release is v1.2.2"
set_up 23; release v1.2.2 900 "${all[@]}" > "$S/latest"; expect 0 "still under way"
for k in 0 1 2 3; do set_up; some=("${all[@]}"); unset "some[$k]"; release v1.2.3 1 "${some[@]}" > "$S/latest"; expect 1 "has no .${all[$k]#a.}"; done
set_up; release v1.2.3 1 > "$S/latest"; expect 1 "has no .deb"
set_up; release v1.2.3 1 a.deb a.rpm a.dmg.blockmap a.zip > "$S/latest"; expect 1 "has no .dmg"
set_up; echo '{"x": "org.fornax4j:fornax-cli:1.2.2"}' > "$C/jbang-catalog.json"; expect 1 "catalog names 1.2.2"
echo '{"x": "org.fornax4j:fornax-cli:1.2.2", "y": "org.fornax4j:fornax-cli:1.2.3"}' > "$C/jbang-catalog.json"; expect 1 "catalog names 1.2.2 1.2.3"
echo '{}' > "$C/jbang-catalog.json"; expect 1 "names no version"
set_up; rm "$C/jbang-catalog.json"; expect 2 "Couldn't check"
set_up; echo '{}' > "$F/latest"; expect 2 "isn't as expected"
set_up; rm "$S/latest"; expect 2 "Couldn't check"
set_up; echo '{}' > "$S/latest"; expect 2 "Studio's latest release isn't as expected"
set_up; rm "$F/latest"; expect 2 "GitHub didn't answer for Fornax"
echo "release-train.sh: all pass"
