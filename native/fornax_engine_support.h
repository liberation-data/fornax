// What every single-model engine shim needs around fornax_engine.h's contract: the thread's error text, malloc'd
// copies for P_free, reading the config and request JSON (with the yyjson each engine vendors), and filling the
// output. C++, header-only, compiled into each shim; nothing here is exported.
#pragma once
#include "fornax_engine.h"
#include "yyjson.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <exception>
#include <new>
#include <string>
#include <vector>

namespace fornax_engine {

inline std::string & error() { thread_local std::string e; return e; }
inline int fail(const std::string & what, int rc) { error() = what; return rc; }

// Runs what a call does apart from computing (making its output, mostly): an exception there fails the call, where crossing
// the C boundary would end the process. failed is returned for one.
template <class R, class F>
R guarded(R failed, F && body) noexcept {
    try {
        return body();
    } catch (const std::exception & e) {
        try { error() = e.what(); } catch (...) { error().clear(); }
    } catch (...) {
        try { error() = "an unknown exception"; } catch (...) { error().clear(); }
    }
    return failed;
}

inline char * dup(const std::string & s) {
    char * p = (char *) malloc(s.size() + 1);
    if (!p) throw std::bad_alloc();
    memcpy(p, s.c_str(), s.size() + 1);
    return p;
}

/** A parsed JSON object (the config or a request), freed with it. */
class Json {
public:
    explicit Json(const char * text) : doc_(text ? yyjson_read(text, strlen(text), 0) : nullptr) {
        root_ = doc_ ? yyjson_doc_get_root(doc_) : nullptr;
        if (root_ && !yyjson_is_obj(root_)) root_ = nullptr;
    }
    ~Json() { if (doc_) yyjson_doc_free(doc_); }
    Json(const Json &) = delete;
    Json & operator=(const Json &) = delete;

    bool ok() const { return root_ != nullptr; }
    std::string str(const char * key, const std::string & dflt = "") const {
        yyjson_val * v = get(key);
        return v && yyjson_is_str(v) ? std::string(yyjson_get_str(v)) : dflt;
    }
    int64_t num(const char * key, int64_t dflt) const {
        yyjson_val * v = get(key);
        return v && yyjson_is_num(v) ? (int64_t) yyjson_get_num(v) : dflt;
    }
    double real(const char * key, double dflt) const {
        yyjson_val * v = get(key);
        return v && yyjson_is_num(v) ? yyjson_get_num(v) : dflt;
    }
    bool flag(const char * key, bool dflt) const {
        yyjson_val * v = get(key);
        return v && yyjson_is_bool(v) ? yyjson_get_bool(v) : dflt;
    }

private:
    yyjson_val * get(const char * key) const { return root_ ? yyjson_obj_get(root_, key) : nullptr; }
    yyjson_doc * doc_;
    yyjson_val * root_ = nullptr;
};

/** A JSON string literal for s, quotes and escapes included, for building a small response or info object. */
inline std::string quote(const std::string & s) {
    std::string q = "\"";
    for (unsigned char c : s) {
        switch (c) {
            case '"':  q += "\\\""; break;
            case '\\': q += "\\\\"; break;
            case '\n': q += "\\n";  break;
            case '\r': q += "\\r";  break;
            case '\t': q += "\\t";  break;
            default:
                if (c < 0x20) { char b[8]; snprintf(b, sizeof b, "\\u%04x", c); q += b; }
                else q += (char) c;
        }
    }
    return q + "\"";
}

/** Fills out with planar audio (copied into malloc'd memory, for P_free) and the response JSON, if any. */
inline void set_output(fornax_engine_output * out, const float * planar, int64_t frames, int32_t channels,
                       int32_t sample_rate, const std::string & json) {
    out->frames = frames;
    out->channels = channels;
    out->sample_rate = sample_rate;
    size_t n = (size_t) frames * (size_t) channels;
    out->samples = n ? (float *) malloc(n * sizeof(float)) : nullptr;
    if (n && !out->samples) throw std::bad_alloc();
    if (n) memcpy(out->samples, planar, n * sizeof(float));
    out->json = json.empty() ? nullptr : dup(json);
}

inline void clear_output(fornax_engine_output * out) { *out = fornax_engine_output{}; }

/** After a failure: what set_output had already allocated, freed, since the caller frees only a successful run's. */
inline void drop_output(fornax_engine_output * out) {
    free(out->json);
    free(out->samples);
    clear_output(out);
}

}  // namespace fornax_engine
