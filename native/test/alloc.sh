#!/usr/bin/env bash
# Tests patch 0012 (a compute buffer that can't be had) in each engine, under AddressSanitizer, on the CPU: each engine's own ggml, and for
# the scheduler its own CPU backend. After native/build.sh cpu; needs gcc and libasan:  native/test/alloc.sh [engine ...]
# Only for patched sources: it tests what the patch does, so it doesn't run where the patch isn't.
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); SRC=${SRC:-$HERE/../../engines-src}; OUT=$(mktemp -d); bad=0
for e in ${@:-llama.cpp stems.cpp whisper.cpp acestep.cpp yue2.cpp stable-diffusion.cpp}; do
    s=$SRC/$e/ggml/src; b=$SRC/$e/build-cpu; o=$OUT/$e; mkdir -p "$o"
    grep -q "the next graph mustn't be taken as reserved" "$s/ggml-alloc.c" || { echo "$e: not patched, not run"; bad=1; continue; }
    v=$(find "$b" -name ggml-version.h | head -1); cpu=$(find "$b" -name 'libggml-cpu*.a' | head -1)
    F="-O1 -g -w -D_GNU_SOURCE -fsanitize=address -I$s/../include -I$s ${v:+-I$(dirname "$v")} -DGGML_VERSION=\"0\" -DGGML_COMMIT=\"0\""
    for c in ggml.c ggml-quants.c ggml-alloc.c; do gcc $F -c "$s/$c" -o "$o/$c.o" || bad=1; done
    for c in ggml.cpp ggml-backend.cpp ggml-backend-meta.cpp ggml-threading.cpp gguf.cpp ggml-opt.cpp ggml-ext.cpp; do
        [ ! -f "$s/$c" ] || g++ -std=c++17 $F -c "$s/$c" -o "$o/$c.o" || bad=1
    done
    for t in alloc_test sched_test; do
        g++ -std=c++17 $F "$HERE/$t.cpp" "$o"/*.o -Wl,--start-group "$cpu" -Wl,--end-group -fopenmp -lm -lpthread -ldl -o "$o/$t" \
            && "$o/$t" 2> "$o/$t.log" > "$o/$t.out" && echo "$e $t: $(tail -1 "$o/$t.out")" || { echo "$e $t: FAILED"; grep -A12 "ERROR: " "$o/$t.log" | head -20; cat "$o/$t.out" 2>/dev/null; bad=1; }
    done
done
rm -rf "${OUT:?}"
exit $bad
