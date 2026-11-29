# Changelog

## Unreleased

### Added

- `Options.withReasoningEffort`, and `--effort` in `fornax chat` (#158).
- Larger chat and vision models in the catalogue: Qwen3.5 4B and 9B (thinking off by default in `fornax chat`,
  `fornax see` and Studio's Inspect window, as they can reason until the token limit), Gemma 4 26B-A4B and
  Inkling-2-Mini (32 GB machines), and gpt-oss-120b (about 65 GB) (#149, #150, #151, #158).

## 0.3.0 (2026-11-29)

### Changed

- **`LlamaModel.chat()` uses the model's own chat template, and returns the reasoning apart from the answer** (#163).
  - **Template:** every chat is formatted with the model's Jinja template and read back by llama.cpp's parser for its
    chat format, as `chatJson` already was. llama.cpp's built-in templates know only the model families they list.
    On those templates Gemma 4 and Inkling-2-Mini failed ("failed to apply the chat template"), gpt-oss's analysis
    came back in the text, and so did Qwen3.5's `<think>` block.
  - **What changes for callers:** `Result.text()` is the answer alone. The reasoning is in the new
    `Result.reasoning()`, empty when there is none. If you parsed `<think>` blocks out of `chat()`'s text, read
    `reasoning()` instead.
  - **Streaming:** `chat(messages, options, onPiece)` streams the answer only. The new
    `chat(messages, options, onPiece, onReasoning)` streams the reasoning too, apart from it.
  - **No template:** a GGUF with no chat template is formatted as ChatML, as before.
  - **Batched and isolated:** batched and isolated-worker models do the same.
  - **CLI:** `fornax chat --think` prints the reasoning, as it comes, between `<think>` tags.
  - **Studio:** Studio's chat shows it as before.

### Added

- `fornax server`: an OpenAI-compatible HTTP API over the engines, JDK only (#65, #101, #113).
- The `fornax` command line: published with its natives and a JBang catalog (#70), with `image`, `song`, `speak`,
  `transcribe` and `see` beside `chat` and `test`, each downloading its model on first use (#64).
- Slots: a language model with slots decodes several requests together, in process, in a worker or through `Dispatch`
  and `ModelPool`, and `fornax server --parallel` serves them (#92, #94, #100, #102).
- Windows natives build in MSYS2's MinGW-w64, and CI builds them (#95). They are not published yet (#121).
- Studio's server gets models from the catalogue, with progress, cancel and gated repos' terms (#61).
- Embeddings report the tokens they took (#114).
- A JSON schema past what llama.cpp's grammar takes is refused before the engine (#125).
- `Options.withThinking(false)`, and `--no-think` for `fornax chat` and `fornax see`, to ask a model to answer without
  reasoning (#148).
- `chat_template_kwargs` and `reasoning_effort` in `chatJson` requests and on the OpenAI-compatible server (#164).
- Audio input in `LlamaModel`, for speech recognition through llama.cpp's mtmd (#168).
- Catalogue additions:
  - OCRia-1, with its licence flagged (#147);
  - ZONOS3-Mini and VoxCPM2 voices (#159);
  - Z-Image Turbo (#160) and ERNIE-Image-Turbo (#166), with their steps and guidance as defaults;
  - EmbeddingGemma 2 (#161) and Qwen3-Reranker 4B (#165).
- Pooled (embedding and rerank) models start small and grow their context to fit the input (#109).
- `install.sh` for the `fornax` command, on Linux x86_64 and Apple-silicon Macs (#131).
- `fornax-jitllm`: a second engine for language and embedding models, in Java on the GPU through TornadoVM, with
  `--engine jitllm` on the command line and server (#108, by Christos Kotselidis).
- `fornax transcribe --model qwen3-asr-0.6b` or `qwen3-asr-1.7b`, faster and text only; Whisper stays the default (#183).

### Fixed

- Embeddings and reranking default to a 2048-token context, as llama-embedding does (#105).
- On Metal, a process no longer aborts at exit on leftover residency sets (#107).
- Long LTX clips survive amdgpu's job timeout: stable-diffusion.cpp splits long GPU dispatches (#97).
- Vulkan flash attention keeps its output accumulator in f32, which fixes hazy long LTX clips (#112, #169).
- A Vulkan build with no Vulkan GPU is refused on Windows too, unless `fornax.allowCpu` is set (#144).
- ACE-Step's LM cache is cleared between songs, so a request repeats in one process (#176).

### Removed

- Intel Mac support (#123).
- From the `fornax_llama` C ABI, for anyone binding it directly: `fornax_llama_chat`, `fornax_llama_chat_images` and
  `fornax_llama_batch_add_chat`, which formatted with llama.cpp's built-in templates. Use `fornax_llama_chat_json`,
  `fornax_llama_chat_json_media` and `fornax_llama_batch_add_json`, which take `"stream_reasoning": true` to stream
  the reasoning, each piece marked by a leading 0x01 byte (#163).
