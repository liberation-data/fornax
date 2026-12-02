# Decision 0001: a request opens no files

- **Status:** accepted for now, 2026-11-29, by Jasper Blues. Advisories: GHSA-r9jq-35cq-f7jg, GHSA-3742-rg55-pm28.
- **Applies from:** 0.3.1 (stable-diffusion.cpp prompts; text-to-speech voices on the server). The other engines: 0.3.2.

## Context
Some engines read their input text as instructions. stable-diffusion.cpp opens the file named by `<image:PATH>` or `<embedding:PATH>` in a prompt. Our text-to-speech shim opens the file named by a voice `@PATH`, and `PATH.txt` beside it. Where that text comes from someone else (a server's client, a web app's user), they choose which file the process opens. The text decides which file; the model only decides whether the feature is available (`<image:>` needs an encoder with vision, `<embedding:>` an SD 1.x, 2.x or SDXL one).

## Decision
A request is plain values: text, images, audio, numbers. Native code opens only what the model's configuration names, plus the request's own LoRAs and hires upscaler path, which are explicit fields. For 0.3.1, prompts containing `<image:` or `<embedding:` are refused for every caller, with no opt-in, and the engine's file-access callback refuses behind that. The server refuses a voice starting with `@`, and any voice for a model with none, except OpenAI's names, which mean the default. `@` is refused before the model loads; the other only after, since the voices come from the loaded model. `TtsModel`'s own documented `@PATH` stays for Java callers until it has an explicit form. `<lora:` isn't affected: LoRAs are passed as a list.

## Options considered
- (a) Refuse by default, with a Java opt-in. Rejected: a switch that can be left on, and new API in a patch release.
- (b) Allow by default; the server, Studio and CLI refuse. Rejected: a web app on the Java API keeps the hole and wouldn't know.
- (c) Refuse, no opt-in. Chosen.

## Consequences
- Textual inversion through `<embedding:>` (SD 1.x, 2.x, SDXL) stops working, with no replacement yet. It was undocumented.
- Pictures in prompts through `<image:>` (Qwen-Image) stop working until they can be passed in. The engine's "image bindings" look like the way (read, not tried).
- Plain prompts that happen to contain those markers are refused; escaped markers pass.

## Known limits
- `TtsModel`'s `@PATH` is open to whoever an application lets choose the voice, 0.3.3 included, until it has an explicit form.
- A diffusers directory allows everything inside it.

## Revisit if
- someone needs textual inversion or prompt images before the explicit form exists;
- a legitimate prompt is refused by mistake;
- an engine gains another way for a request to open a file, or the callback turns out not to cover one;
- the rule costs more in some engine than it protects (for example, copying very large audio).

## Planned
Explicit inputs for prompt images, textual inversion, and voice clips with their transcript; a test per engine that watches file opens during a request (#209).
