// A compute buffer that can't be had, at each allocation in turn, then a graph of the same shape, then free. Fixed builds only.
#include "ggml.h"
#include "ggml-alloc.h"
#include "ggml-backend.h"
#include "ggml-backend-impl.h"
#include <cstdio>
#include <cstdlib>
#include <vector>
static int left = -1;   // allocations until one fails; -1: none does
static int allocs = 0;
static ggml_backend_buffer_t alloc(ggml_backend_buffer_type_t, size_t n) { allocs++; if (left == 0) return nullptr; if (left > 0) left--; return ggml_backend_buft_alloc_buffer(ggml_backend_cpu_buffer_type(), n); }
#define CHECK(c) do { if (!(c)) { printf("FAILED line %d: %s\n", __LINE__, #c); exit(1); } } while (0)
struct G { ggml_context * c; ggml_cgraph * g; std::vector<ggml_tensor *> ts; };
static G graph(int n) {
    ggml_init_params p = {1 << 20, nullptr, true}; G r; r.c = ggml_init(p);
    auto a = ggml_new_tensor_1d(r.c, GGML_TYPE_F32, n), b = ggml_new_tensor_1d(r.c, GGML_TYPE_F32, n);
    auto x = ggml_add(r.c, a, b); auto y = ggml_mul(r.c, x, b); auto z = ggml_add(r.c, y, a);
    r.g = ggml_new_graph(r.c); ggml_build_forward_expand(r.g, z); r.ts = {a, b, x, y, z}; return r; }
int main() {
    auto cpu = ggml_backend_cpu_buffer_type();
    ggml_backend_buffer_type one = *cpu, two = *cpu; one.iface.alloc_buffer = two.iface.alloc_buffer = alloc;
    int ran = 0;
    for (int shape = 0; shape < 4; shape++) for (int first = 0; first < 2; first++) for (int again = 0; again < 3; again++) for (int end = 0; end < 2; end++) for (int nth = 0; nth < 4; nth++) {
        ggml_backend_buffer_type_t bufts[4][3] = {{&one, &one, &two}, {&one, &two, &one}, {&two, &one, &one}, {&one, &one, &one}};
        auto ga = ggml_gallocr_new_n(bufts[shape], 3);
        std::vector<int> ids(8); for (int i = 0; i < 8; i++) ids[i] = i % 3;
        if (first) { auto s = graph(64); left = -1; CHECK(ggml_gallocr_reserve_n(ga, s.g, ids.data(), ids.data())); CHECK(ggml_gallocr_alloc_graph(ga, s.g)); ggml_free(s.c); }
        bool failed = false, last = false;
        for (int k = 0; k <= again; k++) {   // it fails once, or over and over
            auto g = graph(1 << 14); left = nth; bool ok = ggml_gallocr_reserve_n(ga, g.g, ids.data(), ids.data()); left = -1;
            last = !ok; if (!ok) failed = true;
            if (!ok) { CHECK(!ggml_gallocr_alloc_graph(ga, g.g)); for (auto t : g.ts) CHECK(!t->data); }   // refused, not used
            for (int i = 0; i < 3; i++) (void) ggml_gallocr_get_buffer_size(ga, i);
            ggml_free(g.c);
        }
        if (end) {   // the same shape, smaller, when there is room again
            auto g = graph(1 << 12); if (last) CHECK(!ggml_gallocr_alloc_graph(ga, g.g));
            CHECK(ggml_gallocr_reserve_n(ga, g.g, ids.data(), ids.data())); CHECK(ggml_gallocr_alloc_graph(ga, g.g));
            for (auto t : g.ts) { CHECK(t->data); ((char *) t->data)[0] = 1; ((char *) t->data)[ggml_nbytes(t) - 1] = 1; }
            ggml_free(g.c);
        }
        if (failed) ran++;
        ggml_gallocr_free(ga);
    }
    // one buffer: it reserves by itself
    { auto ga = ggml_gallocr_new(&one); auto g = graph(1 << 14); left = 0; CHECK(!ggml_gallocr_alloc_graph(ga, g.g)); CHECK(!ggml_gallocr_alloc_graph(ga, g.g)); left = -1;
      CHECK(ggml_gallocr_alloc_graph(ga, g.g)); for (auto t : g.ts) CHECK(t->data); ggml_free(g.c); ggml_gallocr_free(ga); }
    printf("ok: %d runs in which one failed\n", ran);
}
