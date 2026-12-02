// The scheduler after a graph it couldn't allocate, and a next graph in the same memory, with no reset between. Fixed builds only.
#include "ggml.h"
#include "ggml-alloc.h"
#include "ggml-backend.h"
#include "ggml-backend-impl.h"
#include "ggml-cpu.h"
#include <cstdio>
#include <cstdlib>
#include <vector>
static int left = -1;
static ggml_backend_buffer_t alloc(ggml_backend_buffer_type_t, size_t n) { if (left == 0) return nullptr; if (left > 0) left--; return ggml_backend_buft_alloc_buffer(ggml_backend_cpu_buffer_type(), n); }
#define CHECK(c) do { if (!(c)) { printf("FAILED line %d: %s\n", __LINE__, #c); exit(1); } } while (0)
static std::vector<char> mem(1 << 20);
struct G { ggml_context * c; ggml_cgraph * g; ggml_tensor *a, *b, *z; };
static G graph(int n, int extra) {
    ggml_init_params p = {mem.size(), mem.data(), true}; G r; r.c = ggml_init(p);   // the same addresses each time
    r.a = ggml_new_tensor_1d(r.c, GGML_TYPE_F32, n); r.b = ggml_new_tensor_1d(r.c, GGML_TYPE_F32, n);
    ggml_set_input(r.a); ggml_set_input(r.b); auto x = ggml_add(r.c, r.a, r.b); for (int i = 0; i < extra; i++) x = ggml_add(r.c, x, r.b);
    r.z = ggml_mul(r.c, x, r.a); ggml_set_output(r.z); r.g = ggml_new_graph(r.c); ggml_build_forward_expand(r.g, r.z); return r; }
int main() {
    ggml_backend_t be[2] = {ggml_backend_cpu_init(), ggml_backend_cpu_init()};
    auto cpu = ggml_backend_cpu_buffer_type(); ggml_backend_buffer_type one = *cpu, two = *cpu; one.iface.alloc_buffer = two.iface.alloc_buffer = alloc;
    int ran = 0;
    for (int share = 0; share < 2; share++) for (int nth = 0; nth < 4; nth++) for (int times = 1; times < 60; times += 29) for (int how = 0; how < 2; how++) {
        ggml_backend_buffer_type_t bt[2] = {&one, share ? &one : &two};
        auto s = ggml_backend_sched_new(be, bt, 2, 64, false, false); bool failed = false;
        for (int k = 0; k < times; k++) { auto g = graph(1 << 14, k % 5); left = nth;
            if (how == 0) { bool ok = ggml_backend_sched_alloc_graph(s, g.g); if (!ok) failed = true; else ggml_backend_sched_reset(s); }
            else { bool ok = ggml_backend_sched_reserve(s, g.g); if (!ok) failed = true; }
            left = -1; ggml_free(g.c); }
        auto g = graph(1000, 2); CHECK(ggml_backend_sched_alloc_graph(s, g.g));
        std::vector<float> a(1000, 3), b(1000, 2), z(1000);
        ggml_backend_tensor_set(g.a, a.data(), 0, 4000); ggml_backend_tensor_set(g.b, b.data(), 0, 4000);
        CHECK(ggml_backend_sched_graph_compute(s, g.g) == GGML_STATUS_SUCCESS); ggml_backend_tensor_get(g.z, z.data(), 0, 4000);
        for (float f : z) CHECK(f == 27); ggml_free(g.c); ggml_backend_sched_free(s); ran += failed; }
    ggml_backend_free(be[0]); ggml_backend_free(be[1]);
    printf("ok: %d schedulers in which an allocation failed\n", ran); }
