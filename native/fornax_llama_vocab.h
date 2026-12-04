// Vocabularies that llama.cpp loads, or starts to, and then ends the process on (a GGML_ASSERT or GGML_ABORT, a division
// by zero, or a loop that grows until memory runs out), for the llama and tts shims to refuse with an error first.
// Header-only, compiled into each; nothing exported.
#pragma once
#include "gguf.h"
#include "llama.h"

#include <algorithm>
#include <bitset>
#include <cstdint>
#include <memory>
#include <string>
#include <unordered_set>

namespace fornax_vocab {

constexpr int32_t TOKEN_TYPE_BYTE = 6;  // llama.cpp's LLAMA_TOKEN_TYPE_BYTE, in tokenizer.ggml.token_type

inline std::string no_vocabulary(const char * path) {
    return std::string("the model has no vocabulary (its tokenizer is \"no_vocab\" or \"none\"), so it can't take text: ") + path;
}

// A token's text as llama.cpp keeps it (llama_vocab::impl::load): read up to its first NUL, and an empty one renamed.
inline std::string token_text(const gguf_context * g, int64_t key, size_t i) {
    std::string word = gguf_get_arr_str(g, key, i);
    return word.empty() ? "[EMPTY_" + std::to_string(i) + "]" : word;
}

// An RWKV token's bytes, as llama.cpp's llama_unescape_rwkv_token reads them.
inline std::string rwkv_bytes(const std::string & escaped) {
    std::string out;
    bool escaping = false;
    uint8_t hex_remaining = 0, hex_acc = 0;
    for (const char c : escaped) {
        if (hex_remaining != 0) {
            hex_acc = (uint8_t) ((hex_acc << 4) + ((c >= 'a') ? (c - 'a' + 10) : (c - '0')));
            if (--hex_remaining == 0) { out.push_back((char) hex_acc); hex_acc = 0; }
        } else if (escaping) {
            if (c == 'x') hex_remaining = 2;
            else out.push_back(c == 't' ? '\t' : c == 'n' ? '\n' : c == 'r' ? '\r' : c);
            escaping = false;
        } else if (c == '\\') {
            escaping = true;
        } else {
            out.push_back(c);
        }
    }
    return out;
}

// Why the GGUF at path would end the process as llama.cpp loads it or at the first token, from its header alone, or empty
// if it wouldn't. A header that can't be read, or a vocabulary llama.cpp refuses itself, is left to the load, which says why.
// - tokenizer "no_vocab" or "none": loads, then the first thing that reads a token asserts: common_chat_templates_init
//   reading each token's attributes (llama_vocab::impl::token_get_attr), or, with no llama.vocab_size, the first tokenizing.
// - no tokens: tokenizer "test" divides by the vocabulary's size as it loads; and no model of no tokens can take text.
// - tokenizer "bert" (WordPiece) with a token of type byte: the load turns every token into text, and a WordPiece byte
//   token aborts there (llama_vocab::impl::token_to_byte).
// - two tokens of the same text (as llama.cpp reads it, up to a NUL): the load asserts each text has one id.
// - tokenizer "rwkv" where a byte starts a token but isn't one: the RWKV tokenizer, finding no token at that byte, starts
//   the text again from its first byte and never ends, adding a token each time until memory runs out; the load itself
//   tokenizes a newline (llm_tokenizer_rwkv_session::tokenize).
inline std::string header_refusal(const char * path) {
    gguf_init_params gp = {/*.no_alloc =*/ true, /*.ctx =*/ nullptr};
    std::unique_ptr<gguf_context, decltype(&gguf_free)> owned(gguf_init_from_file(path, gp), &gguf_free);
    gguf_context * g = owned.get();
    if (!g) return {};
    const int64_t km = gguf_find_key(g, "tokenizer.ggml.model");
    if (km < 0 || gguf_get_kv_type(g, km) != GGUF_TYPE_STRING) return {};
    const std::string model = gguf_get_val_str(g, km);
    if (model == "no_vocab" || model == "none") return no_vocabulary(path);
    const int64_t kt = gguf_find_key(g, "tokenizer.ggml.tokens");
    if (kt < 0 || gguf_get_kv_type(g, kt) != GGUF_TYPE_ARRAY || gguf_get_arr_type(g, kt) != GGUF_TYPE_STRING) return {};
    const size_t n_tokens = gguf_get_arr_n(g, kt);
    if (n_tokens == 0) return std::string("the model's vocabulary has no tokens, so it can't take text: ") + path;
    std::unordered_set<std::string> seen;
    seen.reserve(n_tokens);
    std::bitset<256> starts, whole;  // RWKV: the bytes that start a token, and those that are one
    for (size_t i = 0; i < n_tokens; i++) {
        std::string text = token_text(g, kt, i);
        if (model == "rwkv") {
            const std::string bytes = rwkv_bytes(text);
            if (!bytes.empty()) starts.set((uint8_t) bytes[0]);
            if (bytes.size() == 1) whole.set((uint8_t) bytes[0]);
        }
        if (!seen.insert(std::move(text)).second)
            return "the model's vocabulary can't be read: token " + std::to_string(i) + " has the text of an earlier one: "
                   + path;
    }
    if (const std::bitset<256> missing = starts & ~whole; missing.any()) {
        int b = 0;
        while (!missing.test(b)) b++;
        return "the model's vocabulary can't take text: an RWKV token starts with byte " + std::to_string(b)
               + ", which isn't a token itself: " + path;
    }
    const int64_t ky = gguf_find_key(g, "tokenizer.ggml.token_type");
    if (model == "bert" && ky >= 0 && gguf_get_kv_type(g, ky) == GGUF_TYPE_ARRAY && gguf_get_arr_type(g, ky) == GGUF_TYPE_INT32) {
        const size_t n = std::min(n_tokens, gguf_get_arr_n(g, ky));  // llama.cpp reads a type for each token, no more
        const int32_t * types = (const int32_t *) gguf_get_arr_data(g, ky);
        for (size_t i = 0; i < n; i++)
            if (types[i] == TOKEN_TYPE_BYTE)
                return "the model's vocabulary can't be read: a WordPiece (\"bert\") tokenizer has no byte tokens, and token "
                       + std::to_string(i) + " is one: " + path;
    }
    return {};
}

// Why a loaded vocabulary can't take text, or empty if it can: of type none however the file said it (the header check
// should have refused it), or missing a token that tokenizing with its special tokens asserts it has
// (llama_vocab::impl::tokenize): BOS and SEP for WordPiece, a BOS or EOS it says to add for the others but RWKV and test.
// Each shim tokenizes so: the llama one for a chat, a completion and an embedding, and the tts one for some models' speech
// (ZONOS3's prompt, in mtmd-helper-gen.cpp).
inline std::string loaded_refusal(const llama_vocab * v, const char * path) {
    const auto type = llama_vocab_type(v);
    if (type == LLAMA_VOCAB_TYPE_NONE) return no_vocabulary(path);
    if (type == LLAMA_VOCAB_TYPE_RWKV || type == LLAMA_VOCAB_TYPE_TEST) return {};
    const bool no_bos = llama_vocab_bos(v) == LLAMA_TOKEN_NULL, no_eos = llama_vocab_eos(v) == LLAMA_TOKEN_NULL;
    const char * missing = nullptr;
    if (type == LLAMA_VOCAB_TYPE_WPM) missing = no_bos ? "BOS" : llama_vocab_sep(v) == LLAMA_TOKEN_NULL ? "SEP" : nullptr;
    else missing = llama_vocab_get_add_bos(v) && no_bos ? "BOS" : llama_vocab_get_add_eos(v) && no_eos ? "EOS" : nullptr;
    if (!missing) return {};
    return std::string("the model's vocabulary can't take text: it has no ") + missing + " token (or one out of its range), "
           "which its tokenizer adds: " + path;
}

}  // namespace fornax_vocab
