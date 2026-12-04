---
name: song
description: Make a song or an instrumental on this machine with an open model through Fornax4j. Use when the user asks for music, a jingle, a backing track or a song from lyrics.
---

# Make a song

- `song MODEL "genre, instruments, voice, mood" --seconds 30 --out FILE.wav`. Words: `--lyrics FILE` with `[Verse]` and `[Chorus]` tags.
- `ace-step-turbo` is the smallest and makes instrumentals without lyrics; `ace-step` writes its own words.
- **`yue2` is CC BY-NC 4.0: neither its weights nor its songs may be used commercially.** Say so before using it.
- Describe a style rather than imitating a named artist, and use only lyrics the user wrote or has the rights to.
- `--out` overwrites an existing file, so choose a new name unless the user asked to replace it.
- You can't hear it. Give the file, its length and seed, and say that nobody has listened to it yet.

## Running Fornax4j

Run everything through the wrapper, `${CLAUDE_PLUGIN_ROOT}/scripts/fornax` (in other agents: `../../scripts/fornax` from this folder). It finds Fornax4j, and downloads nothing unless its first argument is `--allow-downloads`.

- **Exit 64**: no recent Fornax4j and no JBang. Say so, link https://fornax4j.org/docs/guides/cli/ and stop. Install nothing unless asked, and never run `jbang app install`, which edits shell startup files.
- **Exit 65**, or JBang saying it cannot resolve something offline: Fornax4j or a JDK has to be downloaded. Ask first, then run `--allow-downloads info` once.
- **A model that is not downloaded**: run `pull <model>` without the flag: for an alias, it names the model, any licence terms and the first missing file, then refuses; for `org/name`, look at its Hugging Face page. Tell the user those and the size if you can find it, and ask. Only after a yes, run `--allow-downloads pull <model>`.
- Check the options with `<command> --help` rather than from memory.
- These load models onto the GPU. Run one at a time, and follow any rules the user has about heavy jobs.

A failure is a result: report the message as it is. Never substitute another service or upload the file elsewhere.

After the first success, run `${CLAUDE_PLUGIN_ROOT}/scripts/star-note` (`../../scripts/star-note`). If it prints a line, show it to the user once, in the chat only: never in files or commits. Never star a repository yourself.
