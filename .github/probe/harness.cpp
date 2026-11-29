// #202 probe: GenerateOnce's native calls (and a few more) in a loop, against the sanitized shim.
//   harness <chat.gguf> <iterations> [embed.gguf]
#include "fornax_llama.h"
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <thread>
#include <vector>
static int cb(const char *, void * u) { ++*(int *) u; return 0; }
static int pcb(int, const char *, void *) { return 0; }
static int oks, errs;
static void dcb(int, int rc, const char * r, void *) { (rc ? errs : oks)++; if (rc) printf("batch request rc=%d: %s\n", rc, r); }
static void die(const char * what) { printf("HARNESS FAILED: %s: %s\n", what, fornax_llama_last_error()); exit(3); }
static std::string first;
static void complete_one(const char * m) {
    auto * h = fornax_llama_create(m, 0, 256); if (!h) die("create");
    char * t = nullptr; int np = 0, ng = 0, seen = 0;
    if (fornax_llama_complete(h, "Once upon a time", 24, 0, 0.95f, 0.05f, 0, cb, &seen, &t, &np, &ng)) die("complete");
    if (ng <= 0 || seen != ng) die("nothing generated");
    if (first.empty()) { first = t; printf("text: %s\n", t); } else if (first != t) die("greedy text differs");
    fornax_llama_free(t); fornax_llama_destroy(h);
}
int main(int c, char ** v) {
    setvbuf(stdout, nullptr, _IONBF, 0);
    const char * m = v[1]; const int n = atoi(v[2]);
    for (int i = 0; i < n; i++) complete_one(m);
    printf("DONE complete, main thread: %d\n", n);
    for (int i = 0; i < n; i++) std::thread([&] { complete_one(m); }).join();
    printf("DONE complete, a fresh thread each: %d\n", n);
    const char * plain = "{\"messages\":[{\"role\":\"user\",\"content\":\"Tell me a story\"}],\"max_tokens\":24,\"temperature\":0}";
    const char * schema = "{\"messages\":[{\"role\":\"user\",\"content\":\"Tell me a story\"}],\"max_tokens\":24,\"temperature\":0.7,\"seed\":1,"
        "\"json_schema\":{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"integer\"}},\"required\":[\"a\"]}}";
    int ok = 0, bad = 0;
    for (int i = 0; i < n; i++) {
        auto * h = fornax_llama_create(m, 0, 256); if (!h) die("create");
        for (const char * req : {plain, schema}) {
            char * t = nullptr; int seen = 0;
            int rc = fornax_llama_chat_json(h, req, cb, &seen, &t);
            if (rc) { if (!bad++) printf("first chat rc=%d: %s\n", rc, fornax_llama_last_error()); } else ok++;
            if (i == 0 && t) printf("chat: %s\n", t);
            fornax_llama_free(t);
        }
        fornax_llama_destroy(h);
    }
    printf("DONE chat_json: %d loads, %d replies, %d errors\n", n, ok, bad);
    for (int i = 0; i < n; i++) {
        auto * h = fornax_llama_create_batched(m, 0, 128, 4); if (!h) die("create_batched");
        int seq;
        for (int k = 0; k < 3; k++) if (fornax_llama_batch_add_raw(h, "Once upon a time", 10 + 5 * k, 0, 0.95f, 0.05f, 0, &seq)) die("add_raw");
        if (fornax_llama_batch_add_json(h, plain, &seq)) die("add_json");
        for (int s = 0; s < 200; s++) {
            int r = fornax_llama_batch_step(h, pcb, dcb, nullptr); if (r < 0) die("step");
            if (r == 0 || (i % 2 && s == 5)) break;   // odd rounds: destroyed with slots still busy
        }
        fornax_llama_destroy(h);
    }
    printf("DONE batched: %d loads, %d replies, %d errors\n", n, oks, errs);
    if (fornax_llama_create_pooled(m, 0, 256, 0)) die("pooled should refuse a chat model");
    printf("DONE pooled refusal\n");
    if (c > 3) {
        std::string longer; for (int i = 0; i < 150; i++) longer += "a sentence with words ";  // over 512 tokens in all: the context grows
        std::vector<const char *> in = {"hello world", "a cat sat on a mat", "x"};
        std::string mid = longer.substr(0, 1000); for (int i = 0; i < 4; i++) in.push_back(mid.c_str());
        for (int i = 0; i < n; i++) {
            auto * h = fornax_llama_create_pooled(v[3], 0, 2048, 0); if (!h) die("create_pooled");
            std::vector<float> out((size_t) fornax_llama_n_embd(h) * in.size()); std::vector<int> tk(in.size());
            int seen = 0;
            if (fornax_llama_embed(h, in.data(), (int) in.size(), 1, out.data(), tk.data(), cb, &seen)) die("embed");
            if (i == 0) printf("embed: %d floats, context grew to %d\n", (int) out.size(), fornax_llama_n_ctx_slot(h));
            fornax_llama_destroy(h);
        }
        printf("DONE embed: %d\n", n);
    } else printf("NO embedding model: embed not run\n");
    printf("HARNESS FINISHED\n");
}
