// acestep.cpp's C++ pipeline as a Fornax single-model engine (native/fornax_engine.h; keys in fornax_acestep.h).
// One handle = one ModelStore + optional LM + synth (text-enc, DiT, VAE). Audio out = planar stereo f32 @ 48 kHz.

#include "fornax_acestep.h"
#include "fornax_engine_support.h"

#include "model-store.h"
#include "pipeline-lm.h"
#include "pipeline-synth.h"
#include "weight-ctx.h"
#include "request.h"
#include "task-types.h"

#include <atomic>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <string>

using namespace fornax_engine;

struct fornax_acestep {
    ModelStore * store = nullptr;
    AceLm *      lm    = nullptr;
    AceSynth *   synth = nullptr;
    // acestep keeps these const char* in its params and reads them lazily, so the handle owns copies
    std::string  lm_path, text_enc_path, dit_path, vae_path;
    std::atomic<bool> cancel{false};
};

namespace {
bool cancelled(void * h) { return static_cast<fornax_acestep *>(h)->cancel.load(std::memory_order_relaxed); }
// Why acestep.cpp can't take these numbers, or "": it checks none of them. It turns the duration into an int (25 frames a
// second), and 600 s is the most its latents hold; under a frame of time there is nothing to diffuse.
std::string bad_request(const AceRequest & r) {
    if (!std::isfinite(r.duration) || r.duration > 600) return "duration must be at most 600 seconds (0 leaves it to the engine)";
    if (r.duration > 0 && r.duration < 0.04f) return "duration must be at least 0.04 seconds (0 leaves it to the engine)";
    if (!std::isfinite(r.lm_temperature) || !std::isfinite(r.lm_top_p) || !std::isfinite(r.lm_cfg_scale))
        return "lm_temperature, lm_top_p and lm_cfg_scale must be numbers";
    if (!std::isfinite(r.guidance_scale) || !std::isfinite(r.shift) || !std::isfinite(r.latent_shift) || !std::isfinite(r.latent_rescale))
        return "guidance_scale, shift, latent_shift and latent_rescale must be numbers";
    return "";
}

int  stopped_or(fornax_acestep * h, int rc, const char * what) {
    if (h->cancel.load()) return fail("cancelled", FORNAX_ENGINE_CANCELLED);
    return fail(what, rc);
}
}  // namespace

extern "C" {

const char * fornax_acestep_last_error(void) { return error().c_str(); }

void * fornax_acestep_open(const char * config_json) {
    Json c(config_json);
    if (!c.ok()) { fail("the config isn't a JSON object", 0); return nullptr; }
    auto * h  = new fornax_acestep();
    h->lm_path       = c.str("lm");
    h->text_enc_path = c.str("text_encoder");
    h->dit_path      = c.str("dit");
    h->vae_path      = c.str("vae");
    if (h->text_enc_path.empty() || h->dit_path.empty() || h->vae_path.empty()) {
        fail("the config needs text_encoder, dit and vae", 0);
        delete h;
        return nullptr;
    }
    h->store  = store_create(c.flag("keep_loaded", true) ? EVICT_NEVER : EVICT_STRICT);
    if (!h->lm_path.empty()) {
        AceLmParams p;
        ace_lm_default_params(&p);
        p.model_path = h->lm_path.c_str();
        p.max_batch  = 1;
        h->lm        = ace_lm_load(h->store, &p);
        if (!h->lm) { fail("ace_lm_load failed: " + h->lm_path, 0); fornax_acestep_close(h); return nullptr; }
    }
    AceSynthParams sp;
    ace_synth_default_params(&sp);
    sp.text_encoder_path = h->text_enc_path.c_str();
    sp.dit_path          = h->dit_path.c_str();
    sp.vae_path          = h->vae_path.c_str();
    // acestep.cpp decodes 1024 latent frames per tile. On a power-limited GPU (a laptop on battery) one tile
    // that long can exceed the driver's compute timeout and lose the device; 512 avoids that and costs little.
    sp.vae_chunk = 512;
    if (const char * v = getenv("FORNAX_ACESTEP_VAE_CHUNK")) sp.vae_chunk = atoi(v);
    h->synth             = ace_synth_load(h->store, &sp);
    if (!h->synth) { fail("ace_synth_load failed", 0); fornax_acestep_close(h); return nullptr; }
    return h;
}

const char * fornax_acestep_info(void *) { return "{\"engine\": \"acestep.cpp\", \"sample_rate\": 48000, \"channels\": 2}"; }

int fornax_acestep_run(void * handle, const char * request_json, const fornax_engine_input *, fornax_engine_output * out,
                       fornax_engine_progress_cb, void *) {
    auto * h = static_cast<fornax_acestep *>(handle);
    clear_output(out);
    // noexcept: what isn't caught here ends the process, as it did before any of it was
    const int rc = [&]() noexcept -> int {
    try {
    AceRequest req;
    request_init(&req);
    if (!request_parse_json(&req, request_json)) return fail("malformed request JSON", 1);
    if (std::string e = bad_request(req); !e.empty()) return fail(e, FORNAX_ENGINE_INVALID);
    request_resolve_lm_seed(&req);
    request_resolve_seed(&req);

    // Stage 1 (optional): the 5 Hz LM writes metadata, lyrics and audio codes.
    if (h->lm && req.audio_codes.empty()) {
        int mode = req.lm_mode == LM_MODE_NAME_INSPIRE ? LM_MODE_INSPIRE
                 : req.lm_mode == LM_MODE_NAME_FORMAT  ? LM_MODE_FORMAT
                                                       : LM_MODE_GENERATE;
        AceRequest written;
        request_init(&written);
        if (ace_lm_generate(h->lm, &req, 1, &written, nullptr, nullptr, cancelled, h, mode) != 0)
            return stopped_or(h, 2, "ace_lm_generate failed");
        req = written;
    }

    // Stage 2: DiT (flow matching over latents), then VAE decode to 48 kHz stereo.
    AceSynthJob * job = ace_synth_job_run_dit(h->synth, &req, nullptr, 0, nullptr, 0, nullptr, 0, nullptr, 0, 1, cancelled, h);
    if (!job) return stopped_or(h, 3, "ace_synth_job_run_dit failed");
    AceAudio audio{};
    int      rc = ace_synth_job_run_vae(h->synth, job, &audio, cancelled, h);
    ace_synth_job_free(job);
    if (rc != 0 || !audio.samples) {
        if (audio.samples) ace_audio_free(&audio);
        return stopped_or(h, 4, "ace_synth_job_run_vae failed");
    }

    const int made = guarded(12, [&] { set_output(out, audio.samples, audio.n_samples, 2, 48000, request_to_json(&req, true)); return 0; });
    ace_audio_free(&audio);
    return made;
    } catch (const lm_context_full & e) {
        return fail(e.what(), 6);  // a prompt or a song too long for the LM's context, found before it computes
    } catch (const engine_failed & e) {
        return fail(e.what(), 9);  // a model file that isn't what it should be, found as it loads
    }
    }();
    if (rc != 0) drop_output(out);
    return rc;
}

void fornax_acestep_cancel(void * h, int on) { if (h) static_cast<fornax_acestep *>(h)->cancel.store(on != 0); }

void fornax_acestep_free(void * p) { free(p); }

void fornax_acestep_close(void * handle) {
    auto * h = static_cast<fornax_acestep *>(handle);
    if (!h) return;
    if (h->lm) ace_lm_free(h->lm);
    if (h->synth) ace_synth_free(h->synth);
    if (h->store) store_free(h->store);
    delete h;
}

}  // extern "C"
