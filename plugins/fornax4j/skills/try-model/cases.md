# The cases file

```json
{
  "system": "You help with the weather.",
  "request": { "temperature": 0.7, "max_tokens": 1024 },
  "tools": [ { "type": "function", "function": { "name": "get_weather",
    "parameters": { "type": "object", "properties": { "city": { "type": "string" } }, "required": ["city"] } } } ],
  "cases": [
    { "id": "one-call", "user": "Is it raining in Cairns?", "steps": [
      { "calls": [ { "name": "get_weather", "args": { "city": { "$matches": "(?i)cairns" } } } ],
        "results": { "get_weather": { "rain": true } } },
      { "no_calls": true, "matches": "(?i)yes|rain" } ] },
    { "id": "no-tool", "user": "Thanks, that's all.", "steps": [ { "no_calls": true } ] }
  ]
}
```

- **suite**: `system`, `tools` and `request` (any other chat-completions fields, such as `response_format`, `tool_choice` or `chat_template_kwargs`) apply to every case. A case can replace `system` and `tools`, and add to or override `request`. It can't set `model`, `messages`, `tools`, `seed`, `stream` or `n`; Fornax4j ignores fields it doesn't know. A `tool_choice` that forces a call applies to every step, so each must want one.
- **case**: an `id`, one of `user` (a string) and `messages` (a list), and `steps`, one for each reply.
- **step**, all of which must hold:
  - `calls`: exactly these calls, in any order. `args` may be left out; keys it doesn't name are allowed
  - `no_calls: true`
  - `not_called`: tools it must not call, when others are fine
  - `contains`, `not_contains`: lists of text, ignoring case. `matches`: a Java regular expression found in the reply; case counts, unless it starts with `(?i)`
  - `json`: the reply parses as JSON and matches this
  - `results`: what each tool returns, by name, before the next step. A tool with none returns `{"ok": true}`, and two calls to one tool get the same
- **in `args` and `json`**: values must be equal, numbers by value. An object may have more keys than you name. `{"$matches": "regex"}`, `{"$one_of": [...]}`, `{"$any": true}` (present and not null), `{"$absent": true}` (missing or null), `{"$unordered": [...]}` (a list in any order). `$matches` is for strings only.

Every call is also checked against its tool's parameters: `type`, `required`, `enum`, `properties`, `items` and `additionalProperties: false`. Other JSON Schema keywords aren't checked.

A reply that is empty, cut off, oddly finished, or looks like an unparsed tool call is UNKNOWN. So is one that only mentions such markup.

**Prefer checking calls to checking words.** There are many right ways to say something, and a word list passes wrong ones. Use `not_called` for what must not happen, and read the replies.

Run N uses seed 1000 + N - 1. Unknown keys and steps that check nothing are refused.

`--base-url http://127.0.0.1:8080/v1` tests a server that's already running, with a key from `TRY_MODEL_API_KEY`. Only point it at one the user named: the prompts and tools are sent to it.
