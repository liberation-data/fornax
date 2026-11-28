# Changelog

## Unreleased

### Changed

- **`LlamaModel.chat()` uses the model's own chat template, and returns the reasoning apart from the answer** (#163).
  - **Template:** every chat is formatted with the model's Jinja template and read back by llama.cpp's parser for its
    chat format, as `chatJson` already was. llama.cpp's built-in templates know only the model families they list.
    On those templates Gemma 4 and Inkling-2-Mini failed ("failed to apply the chat template"), gpt-oss's analysis
    came back in the text, and Qwen3.5 4B could reason for every token it had.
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
- `install.sh` for the `fornax` command (#131).

### Fixed

- Vulkan flash attention keeps its output accumulator in f32, which fixes hazy long LTX clips (#112, #169).
- ACE-Step's LM cache is cleared between songs, so a request repeats in one process (#176).

### Removed

- Intel Mac support (#123).
