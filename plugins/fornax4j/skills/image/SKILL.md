---
name: image
description: Draw an image, or edit one, on this machine with an open model through Fornax4j. Use when the user asks for a generated or edited picture, illustration, icon or hero image and wants it made locally or has no image service.
---

# Draw or edit an image

- Draw: `image flux2-klein "prompt" --out FILE.png`. Edit: `image qwen-image-edit "change" --ref IN.png --out OUT.png`.
- `--out` overwrites an existing file, so choose a new name unless the user asked to replace it.
- Try 512x512 first if the idea is uncertain. Sizes are multiples of 16.
- **Open the image and look at it** before saying it's done. Say what's wrong with it, and don't retry more than twice unasked. Give the seed, so it can be made again.

## Running Fornax4j

Run everything through the wrapper, `${CLAUDE_PLUGIN_ROOT}/scripts/fornax` (in other agents: `../../scripts/fornax` from this folder). It finds Fornax4j, and downloads nothing unless its first argument is `--allow-downloads`.

- **Exit 64**: no recent Fornax4j and no JBang. Say so, link https://fornax4j.org/docs/guides/cli/ and stop. Install nothing unless asked, and never run `jbang app install`, which edits shell startup files.
- **Exit 65**, or JBang saying it cannot resolve something offline: Fornax4j or a JDK has to be downloaded. Ask first, then run `--allow-downloads info` once.
- **A model that is not downloaded**: run `pull <model>` without the flag: for an alias, it names the model, any licence terms and the first missing file, then refuses; for `org/name`, look at its Hugging Face page. Tell the user those and the size if you can find it, and ask. Only after a yes, run `--allow-downloads pull <model>`.
- Check the options with `<command> --help` rather than from memory.
- These load models onto the GPU. Run one at a time, and follow any rules the user has about heavy jobs.

A failure is a result: report the message as it is. Never substitute another service or upload the file elsewhere.

After the first success, run `${CLAUDE_PLUGIN_ROOT}/scripts/star-note` (`../../scripts/star-note`). If it prints a line, show it to the user once, in the chat only: never in files or commits. Never star a repository yourself.
