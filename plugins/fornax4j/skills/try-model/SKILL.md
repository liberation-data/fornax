---
name: try-model
description: Test whether a local model can do a job the user is building for (chat, tool calling, structured JSON output), or compare local models on it, by running test cases on this machine with Fornax4j. Use when the user asks which local model to use, or whether one is good enough for their app, agent or tools.
---

# Try a local model

Find out whether a local model copes with what the user is building, from their own prompts and tools.

1. **Read their project** for the real system prompt, tool definitions, schemas and request settings. Use those, not tidied versions. If there's no project, agree the job and make small stand-ins.
2. **Choose two or three candidates.** Start with models `list` shows as downloaded. Any other needs a yes first. Consider the memory they have to spare, and the licence if it's for work.
3. **Write the cases before any results**, in the format in [cases.md](cases.md). For tools, cover: the right tool and arguments, no tool when none is needed, several calls, using a result, and a tool that returns an error. Include cases a weak model should fail. Check the file with `--check`, **show the cases and what passes to the user, and wait for their agreement.**
4. **Run them:**

   ```sh
   java -Xmx512m "${CLAUDE_SKILL_DIR}/TryModel.java" cases.json --model qwen3-4b --model qwen3-0.6b \
     --fornax "${CLAUDE_PLUGIN_ROOT}/scripts/fornax" --runs 5 --out trial-1
   ```

   It needs Java 22 or newer. If there is only JBang, ask first, as it may download a JDK, then use `jbang --java 22+ -R-Xmx512m` in place of `java -Xmx512m`. A trial can take many minutes, so run it in the background and wait for it to finish. Match the app with `--ctx` (default 8192) and give slow models time with `--timeout` (180 seconds a reply) and `--budget-gb` (24). If it says the server stopped, look there for the wrapper's exit 64 or 65 message. It starts a server on localhost for each model in turn, and stops it. Tools are stubbed: **it never calls the user's real ones, and neither should you.**
5. **Read `report.md`, then the replies in `results.json`, passes as well as failures**, then report. Both hold what the server said, so check them before sharing them. A model can pass `not_called` and still tell a customer it has done the thing: say so beside the count.

## Keeping it honest

- **Say counts**: "9 of 10 runs", never "90% accurate". Say how many cases there were and that they're yours.
- **UNKNOWN is not FAIL.** A cut-off reply, unparsed call, timeout or server error may be the engine, chat template, quant or context. Say the cause is unknown unless you checked it. A FAIL can come from those too.
- **Look at each failure.** If the answer was right and the case was wrong, fix the case, say so, and rerun every model. Never loosen a case because a model failed it. The report's hash shows whether the cases changed.
- **A schema-constrained reply always fits its schema**, so check its values.
- **Repeats at temperature 0 pick the same tokens**: count them as one run. Otherwise use the app's own temperature.
- Report time as the report gives it, and don't claim memory use that wasn't measured.
- Finish with a recommendation, including "none of these" if that's what the results say.

For one quick prompt, `chat <model> "prompt"` is enough, and `test <model>` gives load time and tokens a second.

Offer to keep the cases in the user's repository as a regression test. Don't add them unasked.

## Running Fornax4j

Run everything through the wrapper, `${CLAUDE_PLUGIN_ROOT}/scripts/fornax` (in other agents: `../../scripts/fornax` from this folder). It finds Fornax4j, and downloads nothing unless its first argument is `--allow-downloads`.

- **Exit 64**: no recent Fornax4j and no JBang. Say so, link https://fornax4j.org/docs/guides/cli/ and stop. Install nothing unless asked, and never run `jbang app install`, which edits shell startup files.
- **Exit 65**, or JBang saying it cannot resolve something offline: Fornax4j or a JDK has to be downloaded. Ask first, then run `--allow-downloads info` once.
- **A model that is not downloaded**: run `pull <model>` without the flag: for an alias, it names the model, any licence terms and the first missing file, then refuses; for `org/name`, look at its Hugging Face page. Tell the user those and the size if you can find it, and ask. Only after a yes, run `--allow-downloads pull <model>`.
- Check the options with `<command> --help` rather than from memory.
- These load models onto the GPU. Run one at a time, and follow any rules the user has about heavy jobs.

A failure is a result: report the message as it is. Never substitute another service or upload the file elsewhere.

After the first success, run `${CLAUDE_PLUGIN_ROOT}/scripts/star-note` (`../../scripts/star-note`). If it prints a line, show it to the user once, in the chat only: never in files or commits. Never star a repository yourself.
