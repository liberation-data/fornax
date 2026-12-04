///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 22+
// Runs test cases against local models through `fornax server` (or any OpenAI-compatible server), and says what
// passed. JDK only. See cases.md for the case format.
import java.io.*;
import java.math.BigDecimal;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

public class TryModel {
    /** What a run came to. UNKNOWN is no verdict on the model: the server, parser, context or timeout may be at fault. */
    enum Outcome { PASS, FAIL, UNKNOWN }

    record Result(String model, String id, int run, long seed, Outcome outcome, String why, double seconds, long tokens,
                  List<Object> exchanges, boolean timedOut) {}

    static volatile boolean stopping;
    /** Guards starting a server against the shutdown hook, which stops the one that's running. */
    static final Object LOCK = new Object();
    static Server current;

    /** Set before the first server starts, so there's no moment when an interrupt would leave one running. */
    static void stopOnExit() {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            stopping = true;
            synchronized (LOCK) { if (current != null) current.stop(); }
        }));
    }

    static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    public static void main(String[] a) throws Exception {
        try {
            System.exit(run(a));
        } catch (Usage e) {
            System.err.println("TryModel: " + e.getMessage());
            System.err.println("usage: TryModel.java cases.json --model M [--model M2] (--fornax PATH | --base-url URL)"
                    + " [--runs N] [--out DIR] [--ctx N] [--budget-gb N] [--timeout SECONDS] [--check]");
            System.exit(2);
        }
    }

    static int run(String[] a) throws Exception {
        String cases = null, fornax = null, base = null, out = "try-model-results";
        var models = new ArrayList<String>();
        int runs = 5, ctx = 8192, timeout = 180, budget = 24;
        boolean check = false;
        for (int i = 0; i < a.length; i++) {
            String s = a[i];
            if (s.equals("--check")) { check = true; continue; }
            if (!s.startsWith("--")) {
                if (cases != null) throw new Usage("one cases file, not " + s + " as well");
                cases = s;
                continue;
            }
            if (i + 1 >= a.length) throw new Usage(s + " needs a value");
            String v = a[++i];
            switch (s) {
                case "--model" -> models.add(v);
                case "--fornax" -> fornax = v;
                case "--base-url" -> base = v.replaceAll("/+$", "");
                case "--out" -> out = v;
                case "--runs" -> runs = positive(s, v);
                case "--ctx" -> ctx = positive(s, v);
                case "--timeout" -> timeout = positive(s, v);
                case "--budget-gb" -> budget = positive(s, v);
                default -> throw new Usage("unknown option " + s);
            }
        }
        if (cases == null) throw new Usage("no cases file");
        byte[] bytes;
        try { bytes = Files.readAllBytes(Path.of(cases)); }
        catch (NoSuchFileException e) { throw new Usage("no such file: " + cases); }
        Map<String, Object> suite;
        try {
            suite = map(Json.parse(new String(bytes, StandardCharsets.UTF_8)));
            checkSuite(suite);
        } catch (IllegalArgumentException e) { throw new Usage(cases + ": " + e.getMessage()); }
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).substring(0, 16);
        System.out.println(list(suite.get("cases")).size() + " cases, sha256 " + hash);
        if (check) return 0;
        if (new HashSet<>(models).size() < models.size()) throw new Usage("the same --model twice");
        if (models.isEmpty()) throw new Usage("no --model");
        if ((fornax == null) == (base == null)) throw new Usage("give one of --fornax and --base-url");

        if (base != null) key = key();
        Path dir = Path.of(out);
        if (Files.exists(dir)) throw new Usage(out + " exists already; choose another --out");
        Files.createDirectories(dir);
        if (fornax != null) {
            try { stopOnExit(); } catch (IllegalStateException e) { return 1; }   // this JVM is already stopping
        }
        var results = new ArrayList<Result>();
        var notes = new ArrayList<String>();
        for (String m : models) {
            if (stopping) return 1;
            System.out.println("\n" + m);
            boolean restart = false;
            Server server = null;
            try {
                server = base != null ? new Server(base, null) : Server.start(fornax, m, ctx, budget, dir);
                for (Object c : list(suite.get("cases")))
                    for (int r = 0; r < runs; r++) {
                        if (stopping) return 1;
                        if (restart) {   // it may still be answering the run that timed out, which would slow this one
                            server.close();
                            server = null;
                            server = Server.start(fornax, m, ctx, budget, dir);
                            restart = false;
                        }
                        Result x = runCase(server.url, m, suite, map(c), r, timeout);
                        if (stopping) return 1;   // the server is being stopped: this run says nothing
                        results.add(x);
                        if (server.p != null && !server.p.isAlive()) throw new IOException("the server died during " + x.id + " #" + x.run
                                + ", so its remaining runs weren't made: " + clip(tail(server.log)));
                        restart = x.timedOut && server.p != null;
                        if (x.timedOut && server.p == null) {
                            String slow = m + " timed out on a server this can't restart, so the runs after it may have waited for it";
                            if (!notes.contains(slow)) notes.add(slow);
                        }
                        System.out.printf(Locale.ROOT, "  %-7s %s #%d (%.1f s) %s%n", x.outcome, x.id, r + 1, x.seconds, x.why);
                        save(dir, hash, results, notes, suite, runs, false);
                    }
            } catch (IOException e) {
                notes.add(m + " wasn't fully tested: " + e.getMessage());
                System.out.println("  not fully tested: " + e.getMessage());
            } finally {
                if (server != null) server.close();
            }
        }
        if (stopping) return 1;
        save(dir, hash, results, notes, suite, runs, true);
        System.out.println("\n" + Files.readString(dir.resolve("report.md")) + "\nWritten to " + dir.toAbsolutePath());
        return notes.isEmpty() && results.stream().allMatch(r -> r.outcome == Outcome.PASS) ? 0 : 1;
    }

    // ---- one case ----

    static Result runCase(String url, String model, Map<String, Object> suite, Map<String, Object> c, int run, int timeout)
            throws InterruptedException {
        String id = (String) c.get("id");
        long seed = 1000 + run;
        var log = new ArrayList<Object>();
        long t0 = System.nanoTime(), tokens = 0;
        boolean timedOut = false;
        Outcome outcome = Outcome.PASS;
        String why = "";
        try {
            var messages = new ArrayList<Object>();
            Object system = c.containsKey("system") ? c.get("system") : suite.get("system");
            if (system != null) messages.add(Json.obj("role", "system", "content", system));
            if (c.get("messages") != null) messages.addAll(list(c.get("messages")));
            else messages.add(Json.obj("role", "user", "content", c.get("user")));
            List<Object> tools = list(c.containsKey("tools") ? c.get("tools") : suite.get("tools"));

            for (Object so : list(c.get("steps"))) {
                Map<String, Object> step = map(so);
                var body = request(suite, c);
                body.put("model", model);
                body.put("seed", seed);
                body.put("messages", messages);
                if (!tools.isEmpty()) body.put("tools", tools);
                Map<String, Object> reply = post(url, body, timeout, log);
                tokens += num(map(reply.get("usage")).get("completion_tokens"));
                Map<String, Object> choice = map(list(reply.get("choices")).getFirst());
                Map<String, Object> message = map(choice.get("message"));
                var calls = new ArrayList<Object>();
                for (Object call : list(message.get("tool_calls"))) calls.add(normal(map(call)));
                String content = text(message.get("content"));
                Object finish = choice.get("finish_reason");
                if ("length".equals(finish)) throw new Unknown("cut off at max_tokens or the context");
                if (!"stop".equals(finish) && !"tool_calls".equals(finish)) throw new Unknown("finished with " + finish);
                if (calls.isEmpty() && ("tool_calls".equals(finish) || message.get("function_call") != null))
                    throw new Unknown("the server says it called a tool, but gave no call in tool_calls");
                if (calls.isEmpty() && content.isBlank()) throw new Unknown("an empty reply"
                        + (text(message.get("reasoning_content")).isBlank() ? "" : " after its thinking"));
                if (content.contains("<think>")) throw new Unknown("its thinking isn't closed");
                if (!tools.isEmpty() && looksLikeCall(content, tools))
                    throw new Unknown("the text looks like a tool call that wasn't parsed: " + clip(content));
                String bad = checkStep(step, calls, content, tools);
                if (bad != null) { outcome = Outcome.FAIL; why = bad; break; }
                messages.add(message);
                Map<String, Object> stubs = map(step.get("results"));
                for (Object co : calls) {
                    Map<String, Object> call = map(co);
                    String name = (String) map(call.get("function")).get("name");
                    Object r = stubs.containsKey(name) ? stubs.get(name) : Json.obj("ok", true);
                    messages.add(Json.obj("role", "tool", "tool_call_id", call.get("id"), "content",
                            r instanceof String s ? s : Json.write(r)));
                }
            }
        } catch (Unknown e) {
            timedOut = e.timedOut;
            outcome = Outcome.UNKNOWN;
            why = e.getMessage();
        } catch (IOException | RuntimeException | StackOverflowError e) {
            outcome = Outcome.UNKNOWN;
            why = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        return new Result(model, id, run + 1, seed, outcome, why, (System.nanoTime() - t0) / 1e9, tokens, log, timedOut);
    }

    /** The key to send: null for a server this starts, which needs none. */
    static String key;

    /** The API key, if it's set. The HTTP client's own refusal of one would quote it, so it's refused here, without it. */
    static String key() {
        String key = System.getenv("TRY_MODEL_API_KEY");
        if (key != null && !key.chars().allMatch(c -> c > ' ' && c < 127))
            throw new Usage("TRY_MODEL_API_KEY holds a character that can't be sent: a space, a line break, or something other than plain ASCII");
        return key;
    }

    static Map<String, Object> post(String url, Map<String, Object> body, int timeout, List<Object> log)
            throws IOException, InterruptedException {
        var entry = Json.obj("request", Json.parse(Json.write(body)));
        log.add(entry);
        var req = HttpRequest.newBuilder(URI.create(url + "/chat/completions")).timeout(Duration.ofSeconds(timeout))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(Json.write(body)));
        if (key != null) req.header("Authorization", "Bearer " + key);
        HttpResponse<String> r;
        try {
            // the request's own timeout ends at the headers, so the body needs this one
            var reply = HTTP.sendAsync(req.build(), HttpResponse.BodyHandlers.ofString());
            try { r = reply.get(timeout, TimeUnit.SECONDS); } finally { reply.cancel(true); }
        } catch (TimeoutException e) {
            entry.put("error", "timeout");
            throw new Unknown("no answer within " + timeout + " s", true);
        } catch (ExecutionException e) {
            entry.put("error", String.valueOf(e.getCause()));
            if (e.getCause() instanceof HttpTimeoutException) throw new Unknown("no answer within " + timeout + " s", true);
            throw new IOException("" + e.getCause());
        }
        entry.put("status", (long) r.statusCode());
        entry.put("response", r.body());
        if (r.statusCode() != 200) throw new Unknown("HTTP " + r.statusCode() + ": " + clip(r.body()));
        return map(Json.parse(r.body()));
    }

    static boolean looksLikeCall(String s, List<Object> tools) {
        for (Object t : tools) {
            String name = Pattern.quote(String.valueOf(map(map(t).get("function")).get("name")));
            if (find("\\b" + name + "\\s*(\\(|(\\[ARGS]\\s*)?\\{)|Action:\\s*`?" + name + "\\b|to=functions\\." + name + "|\"" + name + "\"[^}]*\"(arguments|parameters|args)\"|"
                    + "\"(arguments|parameters|args)\".*\"" + name + "\"", s)) return true;
        }
        return find("<tool_call>|<function_call>|<[|｜]tool|<\\|python_tag|\\[TOOL_CALLS]|<function=|<invoke |<start_function_call>|```tool_c|[|｜]DSML|"
                + "\"name\"\\s*:\\s*\"[^\"]*\"\\s*,\\s*\"(arguments|parameters)\"\\s*:", s);
    }

    /** The suite's request fields, with the case's over them. */
    static Map<String, Object> request(Map<String, Object> suite, Map<String, Object> c) {
        var r = new LinkedHashMap<String, Object>(map(suite.get("request")));
        r.putAll(map(c.get("request")));
        return r;
    }

    /** A message's text: a string or OpenAI's list of parts, without the thinking some servers leave inline. */
    static String text(Object content) {
        String s = "";
        if (content instanceof String x) s = x;
        else if (content instanceof List<?> parts) for (Object p : parts) if (map(p).get("text") instanceof String x) s += x;
        int end = s.lastIndexOf("</think>");
        return end >= 0 ? s.substring(end + 8).stripLeading() : s;
    }

    /** A call with its arguments as JSON text: some servers send an object, or nothing for a tool with no parameters. */
    static Map<String, Object> normal(Map<String, Object> call) {
        var f = new LinkedHashMap<>(map(call.get("function")));
        Object a = f.get("arguments");
        f.put("arguments", a == null || a.equals("") ? "{}" : a instanceof String ? a : Json.write(a));
        var c = new LinkedHashMap<>(call);
        c.put("function", f);
        return c;
    }

    /** Whether the regex is found in the text. A runaway regex is stopped after 5 s and gives no verdict. */
    static boolean find(String regex, String s) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        record Timed(CharSequence s, long end) implements CharSequence {
            public char charAt(int i) {
                if (System.nanoTime() > end) throw new Unknown("the regular expression took over 5 s");
                return s.charAt(i);
            }
            public int length() { return s.length(); }
            public CharSequence subSequence(int a, int b) { return new Timed(s.subSequence(a, b), end); }
            public String toString() { return s.toString(); }
        }
        return Pattern.compile(regex, Pattern.DOTALL).matcher(new Timed(s, end)).find();
    }

    /** Why this step's reply fails, or null if it passes. */
    static String checkStep(Map<String, Object> step, List<Object> calls, String content, List<Object> tools) {
        var got = new ArrayList<String>();
        for (Object co : calls) {
            Map<String, Object> f = map(map(co).get("function"));
            got.add(f.get("name") + "(" + f.get("arguments") + ")");
        }
        for (Object co : calls) {
            Map<String, Object> f = map(map(co).get("function"));
            String bad = validCall((String) f.get("name"), f.get("arguments"), tools);
            if (bad != null) return bad;
        }
        if (Boolean.TRUE.equals(step.get("no_calls")) && !calls.isEmpty()) return "called " + got + ", and should call nothing";
        for (Object co : calls) {
            Object name = map(map(co).get("function")).get("name");
            if (list(step.get("not_called")).contains(name)) return "called " + got + ", and mustn't call " + name;
        }
        if (step.get("calls") != null) {
            List<Object> want = list(step.get("calls"));
            if (want.size() != calls.size()) return "expected " + want.size() + " calls, got " + got;
            if (!assign(want, calls, 0, new boolean[calls.size()])) return "expected " + Json.write(want) + ", got " + got;
        }
        for (Object s : list(step.get("contains")))
            if (!content.toLowerCase(Locale.ROOT).contains(s.toString().toLowerCase(Locale.ROOT)))
                return "reply lacks \"" + s + "\": " + clip(content);
        for (Object s : list(step.get("not_contains")))
            if (content.toLowerCase(Locale.ROOT).contains(s.toString().toLowerCase(Locale.ROOT)))
                return "reply has \"" + s + "\": " + clip(content);
        if (step.get("matches") instanceof String re && !find(re, content))
            return "reply doesn't match " + re + ": " + clip(content);
        if (step.containsKey("json")) {
            Object v;
            try { v = Json.parse(content); }
            catch (IllegalArgumentException e) { return "reply isn't JSON: " + clip(content); }
            if (!matches(step.get("json"), v)) return "expected JSON " + Json.write(step.get("json")) + ", got " + clip(content);
        }
        return null;
    }

    /** Whether the wanted calls can each be paired with a different actual one, in any order. */
    static boolean assign(List<Object> want, List<Object> calls, int i, boolean[] used) {
        if (i == want.size()) return true;
        Map<String, Object> w = map(want.get(i));
        for (int j = 0; j < calls.size(); j++) {
            if (used[j]) continue;
            Map<String, Object> f = map(map(calls.get(j)).get("function"));
            if (!w.get("name").equals(f.get("name"))) continue;
            if (w.get("args") != null && !matches(w.get("args"), Json.parse((String) f.get("arguments")))) continue;
            used[j] = true;
            if (assign(want, calls, i + 1, used)) return true;
            used[j] = false;
        }
        return false;
    }

    static String validCall(String name, Object arguments, List<Object> tools) {
        for (Object t : tools) {
            Map<String, Object> f = map(map(t).get("function"));
            if (!Objects.equals(name, f.get("name"))) continue;
            Object v;
            try { v = Json.parse((String) arguments); }
            catch (RuntimeException e) { return name + "'s arguments aren't JSON: " + clip(String.valueOf(arguments)); }
            String bad = f.get("parameters") == null ? null : schema(map(f.get("parameters")), v, name);
            return bad == null ? null : bad + " in " + arguments;
        }
        return "called " + name + ", which isn't among the tools";
    }

    /** The common part of JSON Schema: type, required, properties, additionalProperties: false, items, enum. */
    static String schema(Map<String, Object> s, Object v, String at) {
        var types = s.get("type") instanceof List<?> l ? l : s.get("type") == null ? List.of() : List.of(s.get("type"));
        if (!types.isEmpty() && types.stream().noneMatch(t -> isType((String) t, v))) return at + " isn't " + s.get("type");
        if (s.get("enum") != null && list(s.get("enum")).stream().noneMatch(e -> same(e, v)))
            return at + " isn't one of " + Json.write(s.get("enum"));
        if (v instanceof Map<?, ?>) {
            Map<String, Object> m = map(v), props = map(s.get("properties"));
            for (Object r : list(s.get("required"))) if (!m.containsKey(r)) return at + " lacks " + r;
            for (var e : m.entrySet()) {
                if (props.get(e.getKey()) instanceof Map<?, ?> p) {
                    String bad = schema(map(p), e.getValue(), at + "." + e.getKey());
                    if (bad != null) return bad;
                } else if (Boolean.FALSE.equals(s.get("additionalProperties")) && !props.containsKey(e.getKey()) && s.get("patternProperties") == null) return at + " has an unknown " + e.getKey();
            }
        }
        if (v instanceof List<?> l && s.get("items") instanceof Map<?, ?> items)
            for (Object x : l) {
                String bad = schema(map(items), x, at + "[]");
                if (bad != null) return bad;
            }
        return null;
    }

    static boolean isType(String t, Object v) {
        return switch (t) {
            case "string" -> v instanceof String;
            case "boolean" -> v instanceof Boolean;
            case "null" -> v == null;
            case "object" -> v instanceof Map;
            case "array" -> v instanceof List;
            case "number" -> v instanceof Number;
            case "integer" -> v instanceof Number n && new BigDecimal(n.toString()).stripTrailingZeros().scale() <= 0;
            default -> true;
        };
    }

    /** An object matches if each wanted key does (others are allowed); a list, item by item; $-matchers as cases.md says. */
    static boolean matches(Object want, Object got) {
        if (want instanceof Map<?, ?>) {
            Map<String, Object> w = map(want);
            if (w.size() == 1) {
                var e = w.entrySet().iterator().next();
                switch (e.getKey()) {
                    case "$any": return got != null && got != MISSING;
                    case "$absent": return got == null || got == MISSING;
                    case "$matches": return got instanceof String s && find((String) e.getValue(), s);
                    case "$unordered": return got instanceof List<?> g && g.size() == list(e.getValue()).size()
                            && pair(list(e.getValue()), g, 0, new boolean[g.size()]);
                    case "$one_of": return list(e.getValue()).stream().anyMatch(x -> matches(x, got));
                    default:
                }
            }
            if (!(got instanceof Map<?, ?>)) return false;
            Map<String, Object> g = map(got);
            for (var e : w.entrySet())
                if (!matches(e.getValue(), g.containsKey(e.getKey()) ? g.get(e.getKey()) : MISSING)) return false;
            return true;
        }
        if (want instanceof List<?> w) {
            if (!(got instanceof List<?> g) || w.size() != g.size()) return false;
            for (int i = 0; i < w.size(); i++) if (!matches(w.get(i), g.get(i))) return false;
            return true;
        }
        return same(want, got);
    }

    static final Object MISSING = new Object();

    static boolean pair(List<Object> want, List<?> got, int i, boolean[] used) {
        if (i == want.size()) return true;
        for (int j = 0; j < got.size(); j++) {
            if (used[j] || !matches(want.get(i), got.get(j))) continue;
            used[j] = true;
            if (pair(want, got, i + 1, used)) return true;
            used[j] = false;
        }
        return false;
    }

    static boolean same(Object a, Object b) {
        if (a instanceof List<?> x && b instanceof List<?> y) {
            if (x.size() != y.size()) return false;
            for (int i = 0; i < x.size(); i++) if (!same(x.get(i), y.get(i))) return false;
            return true;
        }
        if (a instanceof Map<?, ?> x && b instanceof Map<?, ?> y)
            return x.keySet().equals(y.keySet()) && x.keySet().stream().allMatch(k -> same(x.get(k), y.get(k)));
        if (a instanceof Number x && b instanceof Number y) return new BigDecimal(x.toString()).compareTo(new BigDecimal(y.toString())) == 0;
        return Objects.equals(a, b);
    }

    // ---- the suite ----

    static final Set<String> SUITE = Set.of("about", "system", "tools", "request", "cases"),
            CASE = Set.of("id", "about", "system", "user", "messages", "tools", "request", "steps"),
            STEP = Set.of("calls", "no_calls", "not_called", "contains", "not_contains", "matches", "json", "results");

    static void checkSuite(Map<String, Object> s) {
        keys(s, SUITE, "the suite");
        var ids = new HashSet<String>();
        if (list(s.get("cases")).isEmpty()) throw new IllegalArgumentException("no cases");
        for (Object co : list(s.get("cases"))) {
            Map<String, Object> c = map(co);
            if (!(c.get("id") instanceof String id) || !ids.add(id)) throw new IllegalArgumentException("a case has no id, or another's: " + c.get("id"));
            keys(c, CASE, id);
            if ((c.get("user") == null) == (c.get("messages") == null)) throw new IllegalArgumentException(id + " needs one of user and messages");
            type(c.get("user"), String.class, id + "'s user");
            if (c.get("messages") != null && list(c.get("messages")).isEmpty()) throw new IllegalArgumentException(id + "'s messages are empty");
            Map<String, Object> req = request(s, c);
            for (String k : List.of("model", "messages", "tools", "seed", "stream", "n"))
                if (req.containsKey(k)) throw new IllegalArgumentException(id + ": request can't set " + k);
            var names = new HashSet<Object>();
            for (Object t : list(c.containsKey("tools") ? c.get("tools") : s.get("tools"))) names.add(map(map(t).get("function")).get("name"));
            boolean forced = req.get("tool_choice") != null && !List.of("auto", "none").contains(req.get("tool_choice"));
            List<Object> steps = list(c.get("steps"));
            if (steps.isEmpty()) throw new IllegalArgumentException(id + " has no steps");
            for (int i = 0; i < steps.size(); i++) {
                Map<String, Object> st = map(steps.get(i));
                keys(st, STEP, id + " step " + (i + 1));
                String at = id + " step " + (i + 1);
                for (String k : List.of("contains", "not_contains", "not_called"))
                    for (Object x : list(st.get(k)))
                        if (!(x instanceof String t) || t.isBlank()) throw new IllegalArgumentException(at + ": " + k + " needs non-empty strings");
                type(st.get("matches"), String.class, at + "'s matches");
                type(st.get("no_calls"), Boolean.class, at + "'s no_calls");
                for (Object n : list(st.get("not_called"))) if (!names.contains(n)) throw new IllegalArgumentException(at + ": no tool is called " + n);
                for (Object n : map(st.get("results")).keySet()) if (!names.contains(n)) throw new IllegalArgumentException(at + ": no tool is called " + n);
                matcher(st.get("json"), at);
                if (forced && list(st.get("calls")).isEmpty()) throw new IllegalArgumentException(at + " wants no particular call, but tool_choice forces one");
                boolean calls = !list(st.get("calls")).isEmpty();
                if ("none".equals(req.get("tool_choice")) && (calls || st.get("no_calls") != null || st.get("not_called") != null))
                    throw new IllegalArgumentException(at + " checks calls, but tool_choice none allows none");
                if (req.get("tool_choice") instanceof Map<?, ?> only)
                    for (Object w : list(st.get("calls")))
                        if (!Objects.equals(map(w).get("name"), map(only.get("function")).get("name")))
                            throw new IllegalArgumentException(at + " wants " + map(w).get("name") + ", but tool_choice forces another");
                boolean checks = calls || Boolean.TRUE.equals(st.get("no_calls")) || st.containsKey("json") || st.get("matches") != null
                        || !list(st.get("contains")).isEmpty() || !list(st.get("not_contains")).isEmpty() || !list(st.get("not_called")).isEmpty();
                if (!checks) throw new IllegalArgumentException(id + " step " + (i + 1) + " checks nothing, so it would always pass");
                if (calls && Boolean.TRUE.equals(st.get("no_calls"))) throw new IllegalArgumentException(id + " step " + (i + 1) + " wants calls and no calls");
                if (i + 1 < steps.size() && !calls) throw new IllegalArgumentException(id + " step " + (i + 1) + " needs calls, as another step follows");
                for (Object w : list(st.get("calls"))) {
                    if (!(map(w).get("name") instanceof String)) throw new IllegalArgumentException(id + ": a call has no name");
                    keys(map(w), Set.of("name", "args"), id + " call");
                    if (!names.contains(map(w).get("name"))) throw new IllegalArgumentException(at + ": no tool is called " + map(w).get("name"));
                    if (map(w).get("args") != null) matcher(map(map(w).get("args")), at);
                }
                if (st.get("matches") instanceof String re) Pattern.compile(re);
            }
        }
    }

    static void type(Object v, Class<?> t, String what) {
        if (v != null && !t.isInstance(v)) throw new IllegalArgumentException(what + " isn't a " + t.getSimpleName().toLowerCase(Locale.ROOT));
    }

    /** Refuses a $-matcher that would be ignored, or would never match. */
    static void matcher(Object m, String at) {
        if (m instanceof List<?> l) for (Object x : l) matcher(x, at);
        if (!(m instanceof Map<?, ?>)) return;
        for (var e : map(m).entrySet()) {
            String k = e.getKey();
            Object v = e.getValue();
            if (k.startsWith("$")) {
                boolean ok = map(m).size() == 1 && switch (k) {
                    case "$any", "$absent" -> Boolean.TRUE.equals(v);
                    case "$matches" -> v instanceof String s && Pattern.compile(s) != null;
                    case "$one_of", "$unordered" -> v instanceof List<?> l && !l.isEmpty();
                    default -> false;
                };
                if (!ok) throw new IllegalArgumentException(at + ": bad matcher " + Json.write(m));
            }
            matcher(v, at);
        }
    }

    static void keys(Map<String, Object> m, Set<String> known, String where) {
        for (String k : m.keySet()) if (!known.contains(k)) throw new IllegalArgumentException(where + " has an unknown key: " + k);
    }

    // ---- the report ----

    static void save(Path dir, String hash, List<Result> results, List<String> notes, Map<String, Object> suite, int runs, boolean done) throws IOException {
        var raw = new ArrayList<Object>();
        for (Result r : results)
            raw.add(Json.obj("model", r.model, "case", r.id, "run", (long) r.run, "seed", r.seed, "outcome", r.outcome.name(),
                    "why", r.why, "seconds", r.seconds, "completion_tokens", r.tokens, "exchanges", r.exchanges));
        write(dir.resolve("results.json"), Json.write(Json.obj("cases_sha256", hash, "finished", done, "notes", notes, "results", raw)));

        var ids = new LinkedHashSet<String>();
        var models = new LinkedHashSet<String>();
        for (Result r : results) { ids.add(r.id); models.add(r.model); }
        var md = new StringBuilder("# Model trial\n\n" + (done ? "" : "**Unfinished: this trial was stopped, or is still running.**\n\n") + "Cases sha256 " + hash + ", " + runs + " runs each.\n\n| Case |");
        for (String m : models) md.append(' ').append(m).append(" |");
        md.append("\n|---|").append("---|".repeat(models.size())).append('\n');
        for (String id : ids) {
            md.append("| ").append(id).append(" |");
            for (String m : models) md.append(' ').append(tally(results.stream().filter(r -> r.id.equals(id) && r.model.equals(m)).toList())).append(" |");
            md.append('\n');
        }
        md.append("| **All** |");
        for (String m : models) md.append(" **").append(tally(results.stream().filter(r -> r.model.equals(m)).toList())).append("** |");
        md.append("\n| Median seconds a run |");
        for (String m : models) {
            double[] s = results.stream().filter(r -> r.model.equals(m)).mapToDouble(Result::seconds).sorted().toArray();
            md.append(String.format(Locale.ROOT, " %.1f |", s.length == 0 ? 0 : (s[(s.length - 1) / 2] + s[s.length / 2]) / 2));
        }
        md.append("\n\nA pass means only that its checks held: a reply can still say something false, so read the passes in results.json too.\n\nUnknown runs aren't verdicts on the model: the server, the tool-call parser, the context or the timeout may be at fault.\n");
        // temperature 0 in the suite or any case means that case's repeats show nothing new
        boolean greedy = false;
        for (Object c : list(suite.get("cases"))) greedy |= greedy(request(suite, map(c)));
        if (greedy && runs > 1) md.append("\nTemperature 0 or top_k 1 for some or all cases: those repeats pick the same tokens, so count them as one run.\n");
        for (String n : notes) md.append("\n**").append(n).append("**\n");
        var bad = results.stream().filter(r -> r.outcome != Outcome.PASS).toList();
        if (!bad.isEmpty()) md.append("\n## What didn't pass\n\n");
        for (Result r : bad) md.append("- ").append(r.outcome).append(' ').append(r.model).append(' ').append(r.id)
                .append(" #").append(r.run).append(": ").append(r.why.replace("\n", " ")).append('\n');
        write(dir.resolve("report.md"), md.toString());
    }

    static boolean greedy(Map<String, Object> request) {
        return request.get("temperature") instanceof Number t && t.doubleValue() == 0 || request.get("top_k") instanceof Number k && k.intValue() == 1;
    }

    static String tally(List<Result> rs) {
        long pass = rs.stream().filter(r -> r.outcome == Outcome.PASS).count(), unknown = rs.stream().filter(r -> r.outcome == Outcome.UNKNOWN).count();
        return pass + " of " + rs.size() + (unknown == 0 ? "" : " (" + unknown + " unknown)");
    }

    // ---- the server ----

    /** A fornax server on a free loopback port, stopped when closed and when this JVM exits. */
    static final class Server implements Closeable {
        final String url;
        final Process p;
        Path log;
        static int count;
        /** Every child the launcher has been seen with: one outlives a launcher that dies first. */
        final Set<ProcessHandle> seen = java.util.concurrent.ConcurrentHashMap.newKeySet();

        Server(String url, Process p) { this.url = url; this.p = p; }

        static Server start(String fornax, String model, int ctx, int budget, Path dir) throws IOException, InterruptedException {
            int port;
            try (var s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { port = s.getLocalPort(); }
            Path log = dir.resolve("server-" + ++count + "-" + model.replaceAll("[^A-Za-z0-9._-]", "_") + ".log");
            var pb = new ProcessBuilder(fornax, "server", "-m", model, "--port", "" + port, "--ctx", "" + ctx, "--budget-gb", "" + budget)
                    .redirectErrorStream(true).redirectOutput(log.toFile());
            pb.environment().remove("FORNAX_API_KEY");
            pb.environment().remove("TRY_MODEL_API_KEY");
            Server server;
            synchronized (LOCK) {
                if (stopping) throw new IOException("stopped");
                server = new Server("http://127.0.0.1:" + port + "/v1", pb.start());
                server.log = log;
                current = server;
            }
            var health = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health")).timeout(Duration.ofSeconds(5)).build();
            for (long end = System.nanoTime() + TimeUnit.MINUTES.toNanos(10); System.nanoTime() < end; Thread.sleep(250)) {
                server.look();
                if (!server.p.isAlive()) {
                    server.close();
                    throw new IOException("the server stopped: " + clip(tail(log)));
                }
                try {
                    if (HTTP.send(health, HttpResponse.BodyHandlers.ofString()).statusCode() == 200) return server;
                } catch (IOException e) { /* not up yet */ }
            }
            server.close();
            throw new IOException("the server wasn't ready in 10 minutes; see " + log);
        }

        void look() { if (p != null) p.descendants().forEach(seen::add); }

        void stop() {
            if (p == null) return;
            look();
            var all = new ArrayList<ProcessHandle>(seen);
            all.add(p.toHandle());
            all.forEach(ProcessHandle::destroy);
            for (var h : all) {
                try { h.onExit().get(10, TimeUnit.SECONDS); }
                catch (Exception e) {
                    h.destroyForcibly();
                    try { h.onExit().get(5, TimeUnit.SECONDS); } catch (Exception x) { /* nothing more to try */ }
                }
            }
        }

        @Override public void close() { stop(); }
    }

    // ---- small things ----

    static final class Usage extends RuntimeException { Usage(String m) { super(m); } }
    static final class Unknown extends RuntimeException {
        final boolean timedOut;
        Unknown(String m) { this(m, false); }
        Unknown(String m, boolean timedOut) { super(m); this.timedOut = timedOut; }
    }

    static int positive(String o, String v) {
        try { int n = Integer.parseInt(v); if (n > 0) return n; } catch (NumberFormatException e) { /* below */ }
        throw new Usage(o + " must be a whole number above 0, not " + v);
    }

    static String tail(Path p) throws IOException { String s = new String(Files.readAllBytes(p), StandardCharsets.UTF_8).strip(); return s.substring(Math.max(0, s.length() - 280)); }
    /** Replaces half an emoji (a clipped reply, or a model's own escapes), which writeString throws on. */
    static void write(Path p, String s) throws IOException { Files.write(p, s.getBytes(StandardCharsets.UTF_8)); }
    static String clip(String s) { return s.length() > 300 ? s.substring(0, 300) + "..." : s; }
    static long num(Object o) { return o instanceof Number n ? n.longValue() : 0; }

    @SuppressWarnings("unchecked") static Map<String, Object> map(Object o) {
        if (o == null) return Map.of();
        if (o instanceof Map<?, ?> m) return (Map<String, Object>) m;
        throw new IllegalArgumentException("expected an object, not " + Json.write(o));
    }

    @SuppressWarnings("unchecked") static List<Object> list(Object o) {
        if (o == null) return List.of();
        if (o instanceof List<?> l) return (List<Object>) l;
        throw new IllegalArgumentException("expected a list, not " + Json.write(o));
    }

    static final class Json {
        final String s;
        int i, depth;

        Json(String s) { this.s = s; }

        static Map<String, Object> obj(Object... kv) {
            var m = new LinkedHashMap<String, Object>();
            for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
            return m;
        }

        static Object parse(String s) {
            var j = new Json(s);
            Object v = j.value();
            j.ws();
            if (j.i < s.length()) throw j.bad("text after the end");
            return v;
        }

        IllegalArgumentException bad(String m) { return new IllegalArgumentException("not JSON at " + i + ": " + m); }
        void ws() { while (i < s.length() && " \t\r\n".indexOf(s.charAt(i)) >= 0) i++; }
        char peek() { if (i >= s.length()) throw bad("ends early"); return s.charAt(i); }
        void need(char c) { if (peek() != c) throw bad("expected " + c); i++; }

        Object value() {
            if (++depth > 200) throw bad("nested over 200 deep");
            try { return value1(); } finally { depth--; }
        }

        Object value1() {
            ws();
            char c = peek();
            if (c == '{') {
                var m = new LinkedHashMap<String, Object>();
                i++; ws();
                if (peek() == '}') { i++; return m; }
                while (true) {
                    ws();
                    String k = string();
                    ws(); need(':');
                    if (m.containsKey(k)) throw bad("duplicate key " + k);
                    m.put(k, value());
                    ws();
                    if (peek() == '}') { i++; return m; }
                    need(',');
                }
            }
            if (c == '[') {
                var l = new ArrayList<Object>();
                i++; ws();
                if (peek() == ']') { i++; return l; }
                while (true) {
                    l.add(value());
                    ws();
                    if (peek() == ']') { i++; return l; }
                    need(',');
                }
            }
            if (c == '"') return string();
            for (String w : List.of("true", "false", "null"))
                if (s.startsWith(w, i)) { i += w.length(); return w.equals("null") ? null : (Object) w.equals("true"); }
            var m = Pattern.compile("-?(0|[1-9]\\d*)(\\.\\d+)?([eE][+-]?\\d+)?").matcher(s).region(i, s.length());
            if (!m.lookingAt()) throw bad("unexpected " + c);
            i = m.end();
            return new BigDecimal(m.group());
        }

        String string() {
            need('"');
            var b = new StringBuilder();
            while (true) {
                char c = peek();
                i++;
                if (c == '"') return b.toString();
                if (c < 0x20) throw bad("a raw control character in a string");
                if (c != '\\') { b.append(c); continue; }
                char e = peek();
                i++;
                switch (e) {
                    case '"', '\\', '/' -> b.append(e);
                    case 'n' -> b.append('\n');
                    case 't' -> b.append('\t');
                    case 'r' -> b.append('\r');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'u' -> {
                        if (i + 4 > s.length() || !s.substring(i, i + 4).matches("[0-9a-fA-F]{4}")) throw bad("bad \\u");
                        b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                    }
                    default -> throw bad("bad escape");
                }
            }
        }

        static String write(Object o) {
            var b = new StringBuilder();
            write(o, b);
            return b.toString();
        }

        static void write(Object o, StringBuilder b) {
            if (o instanceof Map<?, ?> m) {
                b.append('{');
                String sep = "";
                for (var e : m.entrySet()) { b.append(sep); write(e.getKey(), b); b.append(':'); write(e.getValue(), b); sep = ","; }
                b.append('}');
            } else if (o instanceof List<?> l) {
                b.append('[');
                String sep = "";
                for (Object x : l) { b.append(sep); write(x, b); sep = ","; }
                b.append(']');
            } else if (o instanceof String s) {
                b.append('"');
                for (char c : s.toCharArray()) {
                    if (c == '"' || c == '\\') b.append('\\').append(c);
                    else if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
                b.append('"');
            } else b.append(o);
        }
    }
}
