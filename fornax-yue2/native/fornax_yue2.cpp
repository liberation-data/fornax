// yue2.cpp's header-only pipeline as a Fornax single-model engine (native/fornax_engine.h; keys in fornax_yue2.h).
#include "fornax_yue2.h"
#include "fornax_engine_support.h"

#include "pipeline.h"
#include "request.h"

#include <atomic>
#include <cmath>
#include <cstdlib>
#include <string>
#include <vector>

using namespace fornax_engine;

struct fornax_yue2 {
    ModelStore * store = nullptr;
    Yue2Pipeline pipeline;
    std::string  model_path, vae_path;  // owned: the pipeline and store key off these
    std::atomic<bool> cancel{false};
};

namespace {
bool cancelled(void * h) { return static_cast<fornax_yue2 *>(h)->cancel.load(std::memory_order_relaxed); }
}  // namespace

extern "C" {

const char * fornax_yue2_last_error(void) { return error().c_str(); }

void * fornax_yue2_open(const char * config_json) {
    Json c(config_json);
    if (!c.ok()) { fail("the config isn't a JSON object", 0); return nullptr; }
    auto * h       = new fornax_yue2();
    h->model_path  = c.str("model");
    h->vae_path    = c.str("vae");
    if (h->model_path.empty() || h->vae_path.empty()) { fail("the config needs model and vae", 0); delete h; return nullptr; }
    h->store       = store_create(c.flag("keep_loaded", true) ? EVICT_NEVER : EVICT_STRICT);
    h->pipeline.store = h->store;
    Yue2PipelineParams params;
    params.max_seq = (int) c.num("max_seq", 0);
    if (!pipeline_configure(&h->pipeline, h->model_path.c_str(), h->vae_path.c_str(), params)) {
        fail("pipeline_configure failed (see stderr)", 0);
        store_free(h->store);
        delete h;
        return nullptr;
    }
    return h;
}

const char * fornax_yue2_info(void *) { return "{\"engine\": \"yue2.cpp\", \"sample_rate\": 48000, \"channels\": 2}"; }

int fornax_yue2_run(void * handle, const char * request_json, const fornax_engine_input *, fornax_engine_output * out,
                    fornax_engine_progress_cb, void *) {
    auto * h = static_cast<fornax_yue2 *>(handle);
    clear_output(out);
    // noexcept: what isn't caught here ends the process, as it did before any of it was
    const int rc = [&]() noexcept -> int {
    try {
    Yue2Request r;
    request_init(&r);
    if (!request_parse_json(&r, request_json)) return fail("malformed request JSON", 1);
    // yue2.cpp turns the duration into an int (25 frames a second) without a check, and allocates for every step
    if (!std::isfinite(r.duration) || r.duration > 1e6f) return fail("duration must be at most 1000000 seconds", FORNAX_ENGINE_INVALID);
    if (!std::isfinite(r.cfg_scale) || !std::isfinite(r.source_start) || !std::isfinite(r.source_end))
        return fail("cfg_scale, source_start and source_end must be numbers", FORNAX_ENGINE_INVALID);
    request_resolve_seed(&r);
    r.lm_batch_size    = 1;
    r.synth_batch_size = 1;

    std::vector<Yue2Song> songs;
    if (!pipeline_generate(&h->pipeline, r, &songs, cancelled, h) || songs.empty()) {
        if (h->cancel.load()) return fail("cancelled", FORNAX_ENGINE_CANCELLED);
        return fail("pipeline_generate failed (see stderr)", 2);
    }
    Yue2Song & s = songs[0];
    Yue2Request replay = request_replay(r, s.score.empty() ? r.abc : s.score, pipeline_format_tokens(s.tokens), 0, 0);
    // the replay request as a string, so it reaches the caller as yue2.cpp wrote it
    std::string json = "{\"request\": " + quote(request_to_json(&replay)) + ", \"score\": " + quote(s.score) + "}";
    return guarded(12, [&] { set_output(out, s.audio.data(), s.T_audio, 2, 48000, json); return 0; });
    } catch (const lm_context_full & e) {
        return fail(e.what(), 6);  // a prompt or a song too long for the LM's context, found before it computes
    } catch (const engine_failed & e) {
        return fail(e.what(), 9);  // a model file that isn't what it should be, found as it loads
    }
    }();
    if (rc != 0) drop_output(out);
    return rc;
}

void fornax_yue2_cancel(void * h, int on) { if (h) static_cast<fornax_yue2 *>(h)->cancel.store(on != 0); }

void fornax_yue2_free(void * p) { free(p); }

void fornax_yue2_close(void * handle) {
    auto * h = static_cast<fornax_yue2 *>(handle);
    if (!h) return;
    pipeline_free(&h->pipeline);
    store_free(h->store);
    delete h;
}

}  // extern "C"
