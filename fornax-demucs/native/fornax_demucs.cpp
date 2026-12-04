// Follows stems.cpp's tools/stems-libtest.c (its reference host for the C ABI), which matches stems-split --float32.
// As a Fornax single-model engine: native/fornax_engine.h's contract, keys in fornax_demucs.h.
#include "fornax_demucs.h"
#include "fornax_engine_support.h"
#include "libstems_v1.h"
#include "ggml.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <string>

using namespace fornax_engine;

namespace {
bool verbose() { return getenv("FORNAX_VERBOSE") != nullptr; }

const stems_api_v1 * api() {
    static const stems_api_v1 * a = stems_get_api(STEMS_ABI_VERSION_1);
    return a;
}
}  // namespace

struct fornax_demucs {
    stems_context * ctx = nullptr;
    stems_model_info_v1 info{};
    std::atomic<bool> cancel{false};
    fornax_engine_progress_cb progress = nullptr;
    void * user = nullptr;
    std::string info_json;  // fornax_demucs_info's, built once the model is loaded
};

extern "C" {

const char * fornax_demucs_last_error(void) { return error().c_str(); }

void * fornax_demucs_open(const char * config_json) {
    Json c(config_json);
    if (!c.ok()) { fail("the config isn't a JSON object", 0); return nullptr; }
    std::string model_path = c.str("model"), device = c.str("device");
    int32_t cpu_threads = (int32_t) c.num("cpu_threads", 0);
    if (model_path.empty()) { fail("the config needs model", 0); return nullptr; }
    const stems_api_v1 * a = api();
    if (!a) { fail("libstems ABI v1 is not available", 0); return nullptr; }
    static bool inited = false;
    if (!inited) {
        // Quiet by default: only ggml's errors, unless FORNAX_VERBOSE is set. (stems.cpp itself prints a line or two
        // naming the backend it chose.)
        if (!verbose()) {
            ggml_log_set([](ggml_log_level level, const char * text, void *) {
                if (level >= GGML_LOG_LEVEL_ERROR) fputs(text, stderr);
            }, nullptr);
        }
        inited = true;
    }
    stems_context_config_v1 cfg{};
    cfg.size = sizeof cfg;
    a->context_config_init(&cfg);
    cfg.model_path = model_path.c_str();
    cfg.device = device.empty() ? nullptr : device.c_str();
    cfg.cpu_threads = cpu_threads > 0 ? cpu_threads : 0;
    stems_error_v1 err{};
    err.size = sizeof err;
    a->error_init(&err);
    auto * h = new fornax_demucs();
    if (a->context_create(&cfg, &h->ctx, &err) != STEMS_STATUS_OK_V1) {
        fail("unable to load " + model_path + ": " + err.message, 0);
        delete h;
        return nullptr;
    }
    h->info.size = sizeof h->info;
    a->model_info_init(&h->info);
    if (a->model_info(h->ctx, &h->info, &err) != STEMS_STATUS_OK_V1) {
        fail(err.message, 0);
        fornax_demucs_close(h);
        return nullptr;
    }
    std::string sources;
    for (uint32_t i = 0; i < h->info.n_sources; i++) sources += (i ? ", " : "") + quote(h->info.source_names[i]);
    h->info_json = "{\"name\": " + quote(h->info.name) + ", \"backend\": " + quote(h->info.backend)
            + ", \"sources\": [" + sources + "], \"sample_rate\": " + std::to_string(h->info.sample_rate)
            + ", \"channels\": " + std::to_string(h->info.audio_channels) + "}";
    return h;
}

const char * fornax_demucs_info(void * h) { return static_cast<fornax_demucs *>(h)->info_json.c_str(); }

int fornax_demucs_run(void * handle, const char * request_json, const fornax_engine_input * in, fornax_engine_output * out,
                      fornax_engine_progress_cb progress, void * user) {
    auto * h = static_cast<fornax_demucs *>(handle);
    const stems_api_v1 * a = api();
    clear_output(out);
    Json r(request_json && *request_json ? request_json : "{}");
    if (!r.ok()) return fail("malformed request JSON", FORNAX_ENGINE_INVALID);
    if (!in || !in->samples || in->frames <= 0 || in->channels <= 0 || in->sample_rate <= 0)
        return fail("audio needs samples, channels and a sample rate", FORNAX_ENGINE_INVALID);
    // what stems.cpp computes from samples that aren't numbers isn't checked; the bound is the other shims' (fornax_llama.cpp)
    if (in->frames > INT64_MAX / in->channels) return fail("audio is too long", FORNAX_ENGINE_INVALID);
    for (int64_t i = 0; i < in->frames * in->channels; i++)
        if (!(std::fabs(in->samples[i]) <= 4294967296.f))  // false of NaN
            return fail("audio has samples that aren't numbers, or are far too large: they should be from -1 to 1", FORNAX_ENGINE_INVALID);
    stems_request_v1 req{};
    req.size = sizeof req;
    a->request_init(&req);
    req.input.samples = in->samples;
    req.input.n_samples = (uint64_t) in->frames;
    req.input.n_channels = (uint32_t) in->channels;
    req.input.sample_rate = (uint32_t) in->sample_rate;
    req.input.layout = STEMS_AUDIO_PLANAR_V1;
    req.shifts = (int32_t) std::clamp(r.num("shifts", 0), (int64_t) INT32_MIN, (int64_t) INT32_MAX);
    req.overlap = (float) r.real("overlap", -1);
    req.seed = (uint32_t) r.num("seed", 0);
    h->progress = progress;
    h->user = user;
    req.callback_user = h;
    req.should_cancel = [](void * u) -> int32_t { return static_cast<fornax_demucs *>(u)->cancel.load() ? 1 : 0; };
    if (progress) {
        req.on_progress = [](void * u, const stems_progress_v1 * p) {
            auto * hh = static_cast<fornax_demucs *>(u);
            hh->progress(p->pass, p->total, hh->user);
        };
    }
    stems_result_v1 res{};
    res.size = sizeof res;
    a->result_init(&res);
    stems_error_v1 err{};
    err.size = sizeof err;
    a->error_init(&err);
    int32_t rc = a->separate(h->ctx, &req, &res, &err);  // catches its own exceptions
    h->progress = nullptr;
    h->user = nullptr;
    if (rc != STEMS_STATUS_OK_V1) {
        a->result_free(&res);
        if (rc == STEMS_STATUS_CANCELLED_V1) return fail("cancelled", FORNAX_ENGINE_CANCELLED);
        return fail(err.message, rc == STEMS_STATUS_INVALID_ARGUMENT_V1 ? FORNAX_ENGINE_INVALID : rc);
    }
    // libstems allocates its result with malloc and frees it with free; the caller takes it over, sources x channels
    // planes of the input's frames.
    out->samples = res.samples;
    out->frames = in->frames;
    out->channels = (int32_t) (h->info.n_sources * h->info.audio_channels);
    out->sample_rate = in->sample_rate;
    const int done = guarded((int) STEMS_STATUS_OUT_OF_MEMORY_V1, [&] {
        std::string sources;
        for (uint32_t i = 0; i < h->info.n_sources; i++) sources += (i ? ", " : "") + quote(h->info.source_names[i]);
        out->json = dup("{\"sources\": [" + sources + "]}");
        return 0;
    });
    if (done != 0) drop_output(out);
    return done;
}

void fornax_demucs_cancel(void * h, int on) { if (h) static_cast<fornax_demucs *>(h)->cancel = on != 0; }

void fornax_demucs_free(void * p) { std::free(p); }

void fornax_demucs_close(void * handle) {
    auto * h = static_cast<fornax_demucs *>(handle);
    if (!h) return;
    if (h->ctx) api()->context_destroy(h->ctx);
    delete h;
}

}  // extern "C"
