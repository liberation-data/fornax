package org.liberationdata.fornax;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The worker process with {@link TestService}: calls, streaming, shared memory, cancel, and recovery from real native
 * crashes (abort, segfault), a hang and the parent's death. No engine, model or GPU.
 */
class WorkerTest {
    static final Worker.Options FAST = Worker.Options.DEFAULT.withBackoff(Duration.ofMillis(50), Duration.ofSeconds(1));
    static final String SERVICE = TestService.class.getName();

    final List<Worker> workers = new ArrayList<>();

    Worker worker(Worker.Options o) {
        Worker w = new Worker("test", o);
        workers.add(w);
        return w;
    }

    @AfterEach
    void closeWorkers() { workers.forEach(Worker::close); }

    static byte[] str(String s) { return new Wire.Out().string(s).toBytes(); }
    static byte[] num(int n) { return new Wire.Out().integer(n).toBytes(); }
    static long pid(Worker.Instance i) { return new Wire.In(i.invoke("pid", null)).longValue(); }

    @Test
    void startsLazilyAndCallsTheService() {
        Worker w = worker(FAST);
        assertFalse(w.isRunning());
        var svc = w.open(SERVICE, null);
        assertTrue(w.isRunning());
        assertEquals("hello", new Wire.In(svc.invoke("echo", str("hello"))).string());
        assertEquals(w.pid(), pid(svc));
        assertNotEquals(ProcessHandle.current().pid(), w.pid());
        assertTrue(w.ping().toMillis() < 1000);
    }

    @Test
    void theWorkersExceptionArrivesAsTheSameClassWithItsStack() {
        var svc = worker(FAST).open(SERVICE, null);
        var e = assertThrows(IllegalArgumentException.class, () -> svc.invoke("throw", str("x")));
        assertEquals("bad argument: x", e.getMessage());
        assertEquals(TestService.class.getName(), e.getStackTrace()[0].getClassName());
        assertThrows(UnsupportedOperationException.class, () -> svc.invoke("nope", null));
        assertEquals("ok", new Wire.In(svc.invoke("echo", str("ok"))).string(), "the service is fine after it threw");
    }

    @Test
    void aServiceThatFailsToOpenFailsOpen() {
        Worker w = worker(FAST);
        var e = assertThrows(IllegalStateException.class, () -> w.open(SERVICE, str("fail")));
        assertEquals("bad config", e.getMessage());
        assertEquals("ok", new Wire.In(w.open(SERVICE, null).invoke("echo", str("ok"))).string());
    }

    @Test
    void eventsStreamInOrderBeforeTheResult() {
        var svc = worker(FAST).open(SERVICE, null);
        List<Integer> got = new ArrayList<>();
        byte[] r = svc.invoke("stream", num(1000), null, b -> got.add(new Wire.In(b).integer()));
        assertEquals("done", new Wire.In(r).string());
        assertEquals(1000, got.size());
        for (int i = 0; i < 1000; i++) assertEquals(i, got.get(i));
    }

    @Test
    void aConsumerThatThrowsStopsTheCallAndItsExceptionSurfaces() {
        var svc = worker(FAST).open(SERVICE, null);
        var boom = new IllegalStateException("consumer failed");
        var e = assertThrows(IllegalStateException.class, () -> svc.invoke("spin", null, null, b -> { throw boom; }));
        assertSame(boom, e);
        assertEquals("ok", new Wire.In(svc.invoke("echo", str("ok"))).string());
    }

    @Test
    void largePayloadsGoThroughSharedMemoryBothWays() throws Exception {
        Worker w = worker(FAST.withSharedMemoryThreshold(1024));
        var svc = w.open(SERVICE, null);
        long sentBefore = Frames.SHARED_PAYLOADS.get();
        byte[] big = TestService.pattern(8 << 20);
        assertArrayEquals(big, svc.invoke("echo", big));                       // 8 MB there and back
        assertArrayEquals(TestService.pattern(3 << 20), svc.invoke("big", num(3 << 20)));
        assertEquals(sentBefore + 1, Frames.SHARED_PAYLOADS.get(), "the parent sent one payload through shared memory");
        assertEquals(2, new Wire.In(svc.invoke("sharedPayloads", null)).longValue(), "and the worker two");
        for (int i = 0; i < 20; i++) assertArrayEquals(big, svc.invoke("echo", big));
        try (var files = Files.list(w.sharedDir())) {
            assertEquals(2, files.count(), "one slot each way, reused for every payload");
        }
        assertEquals("small", new Wire.In(svc.invoke("echo", str("small"))).string());
    }

    /**
     * A reply whose write fails with something other than an IOException, as writing a shared-memory slot does on a
     * full /dev/shm (the fault arrives as an InternalError): the call fails at once rather than waiting forever.
     */
    @Test
    void aReplyThatFailsToWriteFailsTheCallInsteadOfHanging() throws Exception {
        Worker w = worker(FAST.withSharedMemoryThreshold(1024));
        var svc = w.open(SERVICE, null);
        assertArrayEquals(TestService.pattern(512 << 10), svc.invoke("big", num(512 << 10)));  // maps the worker's slot
        try (var files = Files.list(w.sharedDir())) {
            for (var slot : files.filter(p -> p.getFileName().toString().startsWith("w")).toList()) {
                try (var fc = java.nio.channels.FileChannel.open(slot, java.nio.file.StandardOpenOption.WRITE)) {
                    fc.truncate(4096);  // the slot's state survives; writing the payload past it faults
                }
            }
        }
        var e = assertTimeoutPreemptively(Duration.ofSeconds(20),
                () -> assertThrows(RuntimeException.class, () -> svc.invoke("big", num(512 << 10))));
        System.out.println(e);
        assertTrue(e.getMessage().contains("InternalError"), "the failure travels back as an error: " + e);
        assertEquals("ok", new Wire.In(svc.invoke("echo", str("ok"))).string(), "the worker still answers");
        assertEquals(1, w.starts());
    }

    @Test
    void concurrentLargePayloadsUseSeveralSlotsAndFilesOfTheirOwn() throws Exception {
        Worker w = worker(FAST.withSharedMemoryThreshold(1024));
        List<Worker.Instance> svcs = new ArrayList<>();
        for (int i = 0; i < 8; i++) svcs.add(w.open(SERVICE, null));
        List<CompletableFuture<Void>> all = new ArrayList<>();
        for (int i = 0; i < svcs.size(); i++) {
            var svc = svcs.get(i);
            byte[] mine = TestService.pattern((1 << 20) * (i + 1) + i);   // sizes that grow, so slots get replaced
            all.add(CompletableFuture.runAsync(() -> {
                for (int j = 0; j < 10; j++) assertArrayEquals(mine, svc.invoke("echo", mine));
            }));
        }
        for (var f : all) f.get(120, TimeUnit.SECONDS);
        try (var files = Files.list(w.sharedDir())) {
            long n = files.count();
            assertTrue(n <= 2 * Frames.MAX_SLOTS, n + " files left: the one-off ones should be deleted");
        }
    }

    @Test
    void cancelStopsTheCallInTheWorker() {
        var svc = worker(FAST).open(SERVICE, null);
        byte[] r = svc.invoke("spin", null, null, started -> svc.cancel());
        assertEquals("stopped", new Wire.In(r).string());
    }

    /** What an isolated model does: a parent ModelThread whose native cancel is the instance's. */
    @Test
    void throughAModelThreadCancelAndFuturesWorkAsInProcess() throws Exception {
        var svc = worker(FAST).open(SERVICE, null);
        try (var model = new ModelThread("isolated", svc::close, svc::cancel, null)) {
            var started = new CompletableFuture<Void>();
            CompletableFuture<byte[]> f = model.submit(c -> svc.invoke("spin", null, c, b -> started.complete(null)));
            started.get(30, TimeUnit.SECONDS);
            model.cancel();
            assertEquals("stopped", new Wire.In(f.get(30, TimeUnit.SECONDS)).string());

            var started2 = new CompletableFuture<Void>();
            CompletableFuture<byte[]> g = model.submit(c -> svc.invoke("spin", null, c, b -> started2.complete(null)));
            started2.get(30, TimeUnit.SECONDS);
            g.cancel(true);
            assertThrows(CancellationException.class, g::join);
            // the worker's call stopped too: the next one runs at once
            assertEquals("next", new Wire.In(model.submit(c -> svc.invoke("echo", str("next"), c, null)).get(30, TimeUnit.SECONDS)).string());
        }
    }

    /**
     * A cancel that reaches the worker before its call has started there (it was cancelled as it was sent) still
     * stops the call the way the engine's own cancel does, as in-process: the result, not a CancellationException.
     */
    @Test
    void aCancelThatArrivesBeforeTheWorkerStartsTheCallStillReturnsItsResult() {
        var svc = worker(FAST).open(SERVICE, null);
        try (var model = new ModelThread("isolated", svc::close, svc::cancel, null)) {
            for (int i = 0; i < 20; i++) {
                byte[] r = model.run(c -> { c.cancel(); return svc.invoke("spin", null, c, null); });
                assertEquals("stopped", new Wire.In(r).string(), "round " + i);
            }
        }
    }

    /**
     * What an isolated model with slots does: an instance with lanes, under a parent ModelThread with as many, whose
     * per-call cancel is the instance's. Both spins start together (one lane would hold the second back until the first
     * stopped), and cancelling one leaves the other running.
     */
    @Test
    void anInstanceWithLanesRunsItsCallsTogetherAndStopsEachOnItsOwn() throws Exception {
        var svc = worker(FAST).open(SERVICE, str("lanes:2"), 2);
        assertEquals(2, svc.lanes());
        try (var model = new ModelThread("isolated", 2, svc::close, svc::cancel)) {
            var aStarted = new CompletableFuture<Void>();
            var bStarted = new CompletableFuture<Void>();
            CompletableFuture<byte[]> a = model.submit(c -> svc.invoke("spin", null, c, x -> aStarted.complete(null)));
            CompletableFuture<byte[]> b = model.submit(c -> svc.invoke("spin", null, c, x -> bStarted.complete(null)));
            CompletableFuture.allOf(aStarted, bStarted).get(30, TimeUnit.SECONDS);

            a.cancel(true);
            assertThrows(CancellationException.class, a::join);
            // a's call stopped in the worker, so its lane is free while b still spins
            assertEquals("free", new Wire.In(model.submit(c -> svc.invoke("echo", str("free"), c, null)).get(30, TimeUnit.SECONDS)).string());
            assertFalse(b.isDone(), "the other call runs on");

            model.cancel();
            assertEquals("stopped", new Wire.In(b.get(30, TimeUnit.SECONDS)).string());
        }
    }

    /** A cancel before the call is sent reaches it through the per-call cancel, as with one lane through the instance's. */
    @Test
    void onAnInstanceWithLanesACancelBeforeTheCallIsSentStillStopsIt() {
        var svc = worker(FAST).open(SERVICE, str("lanes:2"), 2);
        try (var model = new ModelThread("isolated", 2, svc::close, svc::cancel)) {
            for (int i = 0; i < 20; i++) {
                byte[] r = model.run(c -> { c.cancel(); return svc.invoke("spin", null, c, null); });
                assertEquals("stopped", new Wire.In(r).string(), "round " + i);
            }
        }
    }

    /** Closing an instance with lanes stops every call in flight, and frees it once they have returned. */
    @Test
    void closingAnInstanceWithLanesStopsEveryCallInFlight() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, str("lanes:2"), 2);
        var started = new CountDownLatch(2);
        List<CompletableFuture<byte[]>> spins = new ArrayList<>();
        for (int i = 0; i < 2; i++)
            spins.add(CompletableFuture.supplyAsync(() -> svc.invoke("spin", null, null, x -> started.countDown())));
        assertTrue(started.await(30, TimeUnit.SECONDS));
        svc.close();
        for (var f : spins) assertEquals("stopped", new Wire.In(f.get(30, TimeUnit.SECONDS)).string());
        assertThrows(IllegalStateException.class, () -> svc.invoke("echo", null));
    }

    @Test
    void lanesMustBeAtLeastOne() {
        assertThrows(IllegalArgumentException.class, () -> worker(FAST).open(SERVICE, null, 0));
    }

    // ---- crashes ----

    /** A crash with several calls in flight on an instance with lanes fails all of them; the next call reloads it. */
    @Test
    void aCrashFailsEveryCallInFlightOnAnInstanceWithLanes() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, str("lanes:2"), 2);
        long first = pid(svc);
        var started = new CompletableFuture<Void>();
        CompletableFuture<byte[]> spin = CompletableFuture.supplyAsync(() -> svc.invoke("spin", null, null, x -> started.complete(null)));
        started.get(30, TimeUnit.SECONDS);
        assertThrows(WorkerCrashedException.class, () -> svc.invoke("abort", null));
        var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> spin.get(30, TimeUnit.SECONDS));
        assertInstanceOf(WorkerCrashedException.class, e.getCause());
        assertNotEquals(first, pid(svc), "the next call started a new worker");
    }

    @Test
    void anAbortFailsTheCallAndTheNextCallRestartsTheWorker() {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        long first = pid(svc);
        var e = assertThrows(WorkerCrashedException.class, () -> svc.invoke("abort", null));
        System.out.println(e.getMessage());
        assertEquals(first, e.pid());
        assertEquals(6, e.signal().orElseThrow(), "SIGABRT");
        assertTrue(e.getMessage().contains("SIGABRT"), e.getMessage());
        assertFalse(w.isRunning());
        assertFalse(ProcessHandle.of(first).map(ProcessHandle::isAlive).orElse(false), "the crashed worker is gone");

        assertEquals("again", new Wire.In(svc.invoke("echo", str("again"))).string());  // reopened in a new worker
        assertNotEquals(first, pid(svc));
        assertEquals(2, w.starts());
    }

    @Test
    void aSegfaultInNativeCodeFailsTheCallAndTheNextCallRestartsTheWorker() {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        long first = pid(svc);
        var e = assertThrows(WorkerCrashedException.class, () -> svc.invoke("segv", null));
        System.out.println(e.getMessage());
        assertEquals("SIGSEGV", e.fatalSignal(), e.getMessage());
        assertNotEquals(0, e.exitCode(), "the JVM's crash handler ends the process (exit 1, as core dumps are off)");
        assertTrue(e.getMessage().contains("SIGSEGV"), e.getMessage());
        assertFalse(e.lastOutput().isEmpty());

        assertEquals("again", new Wire.In(svc.invoke("echo", str("again"))).string());
        assertNotEquals(first, pid(svc));
    }

    @Test
    void anExitIsACrashToo() {
        var svc = worker(FAST).open(SERVICE, null);
        var e = assertThrows(WorkerCrashedException.class, () -> svc.invoke("exit", null));
        assertEquals(3, e.exitCode());
        assertTrue(e.signal().isEmpty());
        assertEquals("ok", new Wire.In(svc.invoke("echo", str("ok"))).string());
    }

    @Test
    void aCrashFailsEveryCallInFlightAndEveryInstanceReloads() throws Exception {
        Worker w = worker(FAST);
        var spinner = w.open(SERVICE, null);
        var crasher = w.open(SERVICE, null);
        var started = new CompletableFuture<Void>();
        var inFlight = CompletableFuture.supplyAsync(() -> spinner.invoke("spin", null, null, b -> started.complete(null)));
        started.get(30, TimeUnit.SECONDS);
        assertThrows(WorkerCrashedException.class, () -> crasher.invoke("abort", null));
        var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> inFlight.get(30, TimeUnit.SECONDS));
        assertInstanceOf(WorkerCrashedException.class, e.getCause());

        assertEquals("a", new Wire.In(spinner.invoke("echo", str("a"))).string());
        assertEquals("b", new Wire.In(crasher.invoke("echo", str("b"))).string());
        assertEquals(pid(spinner), pid(crasher), "both reopened in the one new worker");
        assertEquals(2, w.starts());
    }

    @Test
    void aServiceThatCrashesAsItOpensFailsOpenWithoutTakingThisJvm() {
        Worker w = worker(FAST);
        var e = assertThrows(WorkerCrashedException.class, () -> w.open(SERVICE, str("abort")));
        assertEquals(6, e.signal().orElseThrow());
        assertEquals("ok", new Wire.In(w.open(SERVICE, null).invoke("echo", str("ok"))).string());
    }

    @Test
    void restartsBackOff() {
        Worker w = worker(Worker.Options.DEFAULT.withBackoff(Duration.ofMillis(400), Duration.ofSeconds(5)));
        var svc = w.open(SERVICE, null);
        assertThrows(WorkerCrashedException.class, () -> svc.invoke("abort", null));
        long start = System.nanoTime();
        assertThrows(WorkerCrashedException.class, () -> svc.invoke("abort", null));   // waited 400 ms first
        long firstRestart = (System.nanoTime() - start) / 1_000_000;
        start = System.nanoTime();
        svc.invoke("echo", null);                                                     // waited 800 ms: two in a row
        long secondRestart = (System.nanoTime() - start) / 1_000_000;
        assertTrue(firstRestart >= 380, "restarted after " + firstRestart + " ms");
        assertTrue(secondRestart >= 780, "restarted after " + secondRestart + " ms");
        assertEquals(Duration.ZERO, w.nextBackoff(), "a success resets the backoff");
        assertThrows(WorkerCrashedException.class, () -> svc.invoke("abort", null));
        // The crash is counted before the call fails, so this is exact: 400 ms, not the 1600 ms of three in a row.
        // Checked as state rather than timed, since a loaded machine's JVM starts vary by seconds.
        assertEquals(Duration.ofMillis(400), w.nextBackoff(), "a crash after a success backs off from the start again");
        svc.invoke("echo", null);
    }

    @Test
    void aWorkerThatStopsAnsweringIsKilled() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)));
        var svc = w.open(SERVICE, null);
        long pid = pid(svc);
        assertEquals(0, new ProcessBuilder("kill", "-STOP", Long.toString(pid)).start().waitFor());
        var e = assertThrows(WorkerCrashedException.class, () -> svc.invoke("echo", str("hello?")));
        assertTrue(e.getMessage().contains("stopped answering"), e.getMessage());
        assertEquals(9, e.signal().orElseThrow());
        assertEquals("ok", new Wire.In(svc.invoke("echo", str("ok"))).string());
    }

    /** The worker's reader answers pings while a call keeps the service busy for longer than the timeout. */
    @Test
    void aWorkerBusyInALongCallIsNotKilled() {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)));
        var svc = w.open(SERVICE, null);
        long pid = pid(svc);
        byte[] r = svc.invoke("spin", null, null, started ->
                CompletableFuture.delayedExecutor(3, TimeUnit.SECONDS).execute(svc::cancel));
        assertEquals("stopped", new Wire.In(r).string());
        assertEquals(pid, pid(svc), "the same worker, three heartbeat timeouts later");
        assertEquals(1, w.starts());
    }

    /** A call that takes longer to copy than the timeout: the worker is heard from after it, and it wasn't silent. */
    @Test
    void aLongCopyDoesntKillTheWorker() {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)));
        var svc = w.open(SERVICE, null);
        w.beforeCopy = p -> { if (p != null) pause(3000); };
        assertEquals("a", new Wire.In(svc.invoke("echo", str("a"))).string());
        assertEquals(1, w.starts());
    }

    /** Calls that wait for a copy: the ping goes next, before them, and only one however long the copy took. */
    @Test
    void aPingGoesAheadOfTheCallsThatWait() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(50), Duration.ofSeconds(30)));
        var svc = w.open(SERVICE, str("lanes:8"), 8);
        var sent = java.util.Collections.synchronizedList(new ArrayList<String>());
        var go = new CountDownLatch(1);
        w.beforeCopy = p -> {
            sent.add(p == null ? "ping" : "call");
            if (p != null) await(go);
        };
        var calls = whileFirstIsCopied(svc, 8);
        Thread.sleep(1000);   // twenty beats
        go.countDown();
        for (var c : calls) c.get(30, TimeUnit.SECONDS);
        var all = List.copyOf(sent);
        int first = all.indexOf("call"), second = first + 1 + all.subList(first + 1, all.size()).indexOf("call");
        int pings = second - first - 1;
        assertTrue(pings >= 1 && pings < 5, () -> "between the first call and the second: " + all);
        assertEquals(8, all.stream().filter("call"::equals).count());
    }

    /** Copies don't hide a worker that has stopped: its silence after them counts. */
    @Test
    void aWorkerThatStopsIsKilledThoughCopiesGoOn() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)));
        var svc = w.open(SERVICE, str("lanes:8"), 8);
        long pid = pid(svc);
        var go = new CountDownLatch(1);
        w.beforeCopy = p -> { if (p != null) { await(go); pause(200); } };
        var calls = whileFirstIsCopied(svc, 8);
        assertEquals(0, new ProcessBuilder("kill", "-STOP", Long.toString(pid)).start().waitFor());
        go.countDown();
        for (var c : calls) {
            var e = assertThrows(ExecutionException.class, () -> c.get(30, TimeUnit.SECONDS));
            assertTrue(e.getCause().getMessage().contains("stopped answering"), e.toString());
        }
    }

    /** n calls at once, all of them sent, while what copies the first is held. */
    private static List<CompletableFuture<byte[]>> whileFirstIsCopied(Worker.Instance svc, int n) throws Exception {
        var threads = new ArrayList<Thread>();
        var calls = new ArrayList<CompletableFuture<byte[]>>();
        for (int i = 0; i < n; i++) {
            var c = new CompletableFuture<byte[]>();
            calls.add(c);
            Thread t = new Thread(() -> {
                try { c.complete(svc.invoke("echo", str("a"))); } catch (Throwable e) { c.completeExceptionally(e); }
            });
            t.setDaemon(true);
            t.start();
            threads.add(t);
        }
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!threads.stream().allMatch(WorkerTest::awaitsItsAnswer)) {
            assertTrue(System.nanoTime() < end, "calls are sent");
            Thread.sleep(10);
        }
        return calls;
    }

    private static boolean awaitsItsAnswer(Thread t) {
        return java.util.Arrays.stream(t.getStackTrace()).anyMatch(f -> f.getClassName().endsWith("Worker$Pending") && f.getMethodName().equals("await"));
    }

    private static void await(CountDownLatch l) {
        try { assertTrue(l.await(30, TimeUnit.SECONDS)); } catch (InterruptedException e) { throw new AssertionError(e); }
    }

    /** More than the socket holds, so that nothing more is written, pings included: the wait for it to be read counts. */
    @Test
    void aWorkerThatStopsReadingIsKilled() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)).withSharedMemoryThreshold(16 << 20));
        var svc = w.open(SERVICE, str("lanes:2"), 2);
        long pid = pid(svc);
        var go = new CountDownLatch(1);
        w.beforeCopy = p -> { if (p != null) await(go); };
        var call = new CompletableFuture<byte[]>();
        Thread t = new Thread(() -> {
            try { call.complete(svc.invoke("echo", TestService.pattern(8 << 20))); } catch (Throwable e) { call.completeExceptionally(e); }
        });
        t.setDaemon(true);
        t.start();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!awaitsItsAnswer(t)) {
            assertTrue(System.nanoTime() < end, "the call is sent");
            Thread.sleep(10);
        }
        assertEquals(0, new ProcessBuilder("kill", "-STOP", Long.toString(pid)).start().waitFor());
        go.countDown();
        var e = assertThrows(ExecutionException.class, () -> call.get(30, TimeUnit.SECONDS));
        assertTrue(e.getCause().getMessage().contains("stopped answering"), e.toString());
    }

    /** The call runs on in the worker: one that can't be told to stop isn't one that failed. */
    @Test
    void aCancelThatCantBeSentLeavesTheCallRunning() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofSeconds(20), Duration.ofSeconds(60)));
        var svc = w.open(SERVICE, null);
        var started = new CountDownLatch(1);
        var spin = CompletableFuture.supplyAsync(() -> svc.invoke("spin", null, null, b -> started.countDown()));
        assertTrue(started.await(20, TimeUnit.SECONDS));
        var failed = new CountDownLatch(1);
        w.beforeCopy = p -> { w.beforeCopy = q -> {}; failed.countDown(); throw new OutOfMemoryError("for the test"); };
        svc.cancel();
        assertTrue(failed.await(20, TimeUnit.SECONDS));
        svc.cancel();   // behind the first: that has been dealt with when this is
        assertEquals("stopped", new Wire.In(spin.get(20, TimeUnit.SECONDS)).string());
    }

    private static void pause(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { throw new AssertionError(e); }
    }

    @Test
    void closeEndsTheWorkerAndFailsTheCallInFlight() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        long pid = w.pid();
        var started = new CompletableFuture<Void>();
        var failure = new AtomicReference<Throwable>();
        Thread t = Thread.ofVirtual().start(() -> {
            try { svc.invoke("spin", null, null, b -> started.complete(null)); } catch (Throwable e) { failure.set(e); }
        });
        started.get(30, TimeUnit.SECONDS);
        w.close();
        t.join(30_000);
        assertInstanceOf(IllegalStateException.class, failure.get());
        assertFalse(failure.get() instanceof WorkerCrashedException);
        ProcessHandle.of(pid).ifPresent(h -> h.onExit().orTimeout(10, TimeUnit.SECONDS).join());
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "the worker is gone");
        assertThrows(IllegalStateException.class, () -> svc.invoke("echo", null));
        w.close();  // idempotent
    }

    @Test
    void closingAnInstanceFreesItAndKeepsTheWorker() {
        Worker w = worker(FAST);
        var a = w.open(SERVICE, null);
        var b = w.open(SERVICE, null);
        long pid = w.pid();
        a.close();
        a.close();
        assertThrows(IllegalStateException.class, () -> a.invoke("echo", null));
        assertEquals("b", new Wire.In(b.invoke("echo", str("b"))).string());
        assertEquals(pid, w.pid());
    }

    @Test
    void theWorkerDiesWithItsParent() throws Exception {
        var r = ForkedJvm.run(ForkedMains.WorkerParent.class, List.of());
        long pid = ForkedJvm.value(r.output(), "worker");
        var handle = ProcessHandle.of(pid);
        if (handle.isPresent()) handle.get().onExit().get(15, TimeUnit.SECONDS);
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "worker " + pid + " outlived its parent");
    }

    @Test
    void isolationIsASetting() {
        assertEquals(Isolation.IN_PROCESS, Isolation.parse(null));
        assertEquals(Isolation.IN_PROCESS, Isolation.parse("inprocess"));
        assertEquals(Isolation.IN_PROCESS, Isolation.parse("in-process"));
        assertEquals(Isolation.PROCESS, Isolation.parse("PROCESS"));
        assertThrows(IllegalArgumentException.class, () -> Isolation.parse("thread"));
    }

    /** A name nobody can have put a link at beforehand: the temporary directory is everyone's. */
    @Test void aWorkersErrorFileHasANameThatCantBeGuessed() {
        var a = Worker.errorFile();
        assertNotEquals(a, Worker.errorFile());
        assertTrue(a.getFileName().toString().matches("fornax-worker-[0-9a-f-]{36}-hs_err_pid%p\\.log"), a.toString());
    }

    // ---- an interrupted caller is its own business: never another call's ----

    /** Runs body on a thread that is interrupted before it starts. What it throws, if anything. */
    static Throwable interrupted(Runnable body) throws InterruptedException {
        var thrown = new AtomicReference<Throwable>();
        var flag = new java.util.concurrent.atomic.AtomicBoolean();
        Thread t = new Thread(() -> {
            Thread.currentThread().interrupt();
            try { body.run(); } catch (Throwable e) { thrown.set(e); }
            flag.set(Thread.currentThread().isInterrupted());
        });
        t.start();
        t.join(45_000);
        assertFalse(t.isAlive(), "still at it");
        assertTrue(flag.get(), "its interrupt is kept for it to see");
        return thrown.get();
    }

    /** The worker with a call of one model running in it, while what follows happens to it. */
    private void whileAnotherRuns(java.util.function.BiConsumer<Worker, Worker.Instance> what) throws Exception {
        Worker w = worker(FAST);
        var other = w.open(SERVICE, null);
        var mine = w.open(SERVICE, null);
        long pid = w.pid();
        var started = new CountDownLatch(1);
        var spin = CompletableFuture.supplyAsync(() -> other.invoke("spin", null, null, b -> started.countDown()));
        assertTrue(started.await(20, TimeUnit.SECONDS));
        what.accept(w, mine);
        assertFalse(spin.isDone(), () -> "the other model's call: " + spin);
        assertEquals(pid, w.pid());
        other.cancel();
        assertEquals("stopped", new Wire.In(spin.get(20, TimeUnit.SECONDS)).string());
        assertEquals(1, w.starts());
    }

    @Test void anInterruptedCallersCallLeavesTheWorkerAlone() throws Exception {
        whileAnotherRuns((w, mine) -> {
            try { assertNull(interrupted(() -> assertEquals("a", new Wire.In(mine.invoke("echo", str("a"))).string()))); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        });
    }

    @Test void anInterruptedCallersBigCallLeavesTheWorkerAlone() throws Exception {
        byte[] big = TestService.pattern(3 << 20);
        whileAnotherRuns((w, mine) -> {
            try { assertNull(interrupted(() -> assertArrayEquals(big, mine.invoke("echo", big)))); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        });
    }

    @Test void anInterruptedCloseOfAModelLeavesTheWorkerAlone() throws Exception {
        whileAnotherRuns((w, mine) -> {
            try { assertNull(interrupted(mine::close)); } catch (InterruptedException e) { throw new AssertionError(e); }
        });
    }

    @Test void anInterruptedPingLoadOrCancelLeavesTheWorkerAlone() throws Exception {
        whileAnotherRuns((w, mine) -> {
            try {
                assertNull(interrupted(w::ping));
                assertNull(interrupted(() -> w.open(SERVICE, null).invoke("echo", str("a"))));
                assertNull(interrupted(mine::cancel));
            } catch (InterruptedException e) { throw new AssertionError(e); }
        });
    }

    @Test void interruptsThatKeepComingLeaveTheWorkerAlone() throws Exception {
        byte[] big = TestService.pattern(60 << 10);   // through the socket: a write long enough to land in
        whileAnotherRuns((w, mine) -> {
            var end = new java.util.concurrent.atomic.AtomicBoolean();
            var thrown = new AtomicReference<Throwable>();
            Thread t = new Thread(() -> {
                try { for (int i = 0; i < 2000; i++) mine.invoke("echo", big); } catch (Throwable e) { thrown.set(e); }
            });
            t.start();
            while (t.isAlive() && !end.get()) { t.interrupt(); Thread.yield(); }
            assertNull(thrown.get());
        });
    }

    @Test void anInterruptedCallerStartsAWorker() throws Exception {
        Worker w = worker(FAST);
        assertNull(interrupted(() -> assertEquals("a", new Wire.In(w.open(SERVICE, null).invoke("echo", str("a"))).string())));
        assertEquals(1, w.starts());
    }

    @Test void anInterruptedCloseOfTheWorkerEndsIt() throws Exception {
        Worker w = worker(FAST);
        long pid = pid(w.open(SERVICE, null));
        assertNull(interrupted(w::close));
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "it has gone when close returns");
    }

    // ---- what a worker is given, and leaves ----

    @Test void aWorkerIsGivenNoneOfTheAppsOwnEnvironment() {
        assertNotNull(System.getenv("FORNAX_TEST_SECRET"), "build.gradle sets it, to be kept from the worker");
        var names = new Wire.In(worker(FAST).open(SERVICE, null).invoke("env", null)).string().split("\n");
        for (String n : names) assertTrue(WorkerEnvironment.passes(n), n);
        assertTrue(List.of(names).contains("PATH"));
        assertTrue(List.of(names).contains("HOME") || List.of(names).contains("USERPROFILE"));
    }

    @Test void aWorkerIsGivenWhatTheAppPassesIt() {
        var o = FAST.withEnvironment(java.util.Map.of("MY_SETTING", "mine", "TZ", "Antarctica/Troll"));
        var svc = worker(o.withEchoOutput(false).withJvmArgs().withClassPath(null).withSharedMemoryThreshold(1 << 10)
                .withHeartbeat(Duration.ofSeconds(2), Duration.ofSeconds(30)).withBackoff(Duration.ofMillis(50), Duration.ofSeconds(1))).open(SERVICE, null);
        assertEquals("mine", new Wire.In(svc.invoke("var", str("MY_SETTING"))).string());
        assertEquals("Antarctica/Troll", new Wire.In(svc.invoke("var", str("TZ"))).string(), "in place of this JVM's");
        assertFalse(o.toString().contains("mine"), o.toString());
        assertTrue(o.toString().contains("MY_SETTING"), o.toString());
    }

    @Test void theEnvironmentPassedIsAListOfWhatPasses() {
        for (String n : List.of("PATH", "HOME", "LC_ALL", "LD_LIBRARY_PATH", "XDG_CACHE_HOME", "XDG_RUNTIME_DIR", "VK_ICD_FILENAMES", "VK_DRIVER_FILES",
                "GGML_VK_VISIBLE_DEVICES", "GGML_VK_MAX_NODES_PER_SUBMIT", "GGML_CUDA_DISABLE_GRAPHS", "HSA_OVERRIDE_GFX_VERSION", "HIP_VISIBLE_DEVICES",
                "CUDA_VISIBLE_DEVICES", "MESA_VK_DEVICE_SELECT", "RADV_DEBUG", "DRI_PRIME", "FORNAX_VERBOSE", "FORNAX_LIBRARY_PATH", "HF_HUB_CACHE",
                "ASAN_OPTIONS", "MALLOC_ARENA_MAX", "NODEVICE_SELECT", "DISABLE_LAYER_AMD_SWITCHABLE_GRAPHICS_1", "ENABLE_LAYER_MESA_X", "ROCBLAS_LAYER", "TENSILE_DB", "LIBGL_DEBUG", "GALLIUM_HUD", "ACO_DEBUG", "AMDVLK_ENABLE_DEVELOPING_EXT"))
            assertTrue(WorkerEnvironment.passes(n, false), n);
        for (String n : List.of("HF_TOKEN", "HUGGING_FACE_HUB_TOKEN", "HF_TOKEN_PATH", "FORNAX_API_KEY", "FORNAX_STUDIO_SECRET", "AWS_SECRET_ACCESS_KEY",
                "GITHUB_TOKEN", "DATABASE_URL", "PGPASSWORD", "NVIDIA_API_KEY", "LLAMA_API_KEY", "LLAMA_ARG_HF_TOKEN", "AMD_PASSWORD", "INTEL_CREDENTIALS",
                "http_proxy", "SSH_AUTH_SOCK", "JAVA_TOOL_OPTIONS", "FORNAX_ANYTHING_ELSE", "FORNAX_ISOLATION", "HF_ANYTHING_ELSE", "GGML_my_token", "path", "NGC_CLI"))
            assertFalse(WorkerEnvironment.passes(n, false), n);
        assertTrue(WorkerEnvironment.passes("SystemRoot", true));
        assertTrue(WorkerEnvironment.passes("Path", true));
        assertFalse(WorkerEnvironment.passes("llama_api_key", true));
    }

    @Test void macOSsTextEncodingPassesOnMacOSAndNothingLikeIt() {
        assertTrue(WorkerEnvironment.passes("__CF_USER_TEXT_ENCODING", false, true));
        assertFalse(WorkerEnvironment.passes("__CF_USER_TEXT_ENCODING", false, false));
        assertFalse(WorkerEnvironment.passes("__CF_USER_TEXT_ENCODING", true, false));
        for (String n : List.of("__CF_USER_TEXT_ENCODING_X", "__cf_user_text_encoding", "__CF_OTHER", "__CFPREFERENCES_AVOID_DAEMON", "Apple_PubSub_Socket_Render",
                "APPLE_ID_PASSWORD", "SECURITYSESSIONID", "__CFBundleIdentifier", "XPC_SERVICE_NAME"))
            assertFalse(WorkerEnvironment.passes(n, false, true), n);
    }

    /** A limit of 1 and not 0: see WorkerMain. */
    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void aWorkerTurnsItsCoreDumpsOff() throws Exception {
        String limits = new Wire.In(worker(FAST).open(SERVICE, null).invoke("limits", null)).string();
        String core = limits.lines().filter(l -> l.startsWith("Max core file size")).findFirst().orElseThrow();
        String here = Files.readString(java.nio.file.Path.of("/proc/self/limits"));
        String most = here.lines().filter(l -> l.startsWith("Max core file size")).findFirst().orElseThrow().trim().split(" +")[5];
        String set = most.equals("0") ? "0" : "1";   // a hard limit of 0 can't be raised
        assertTrue(core.matches("Max core file size +" + set + " +" + set + " .*"), core);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void aPayloadThatCantBeSentFailsItsCallAndNoMore() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var was = Files.getPosixFilePermissions(w.sharedDir());
        Files.setPosixFilePermissions(w.sharedDir(), java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"));
        org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(w.sharedDir()), "root");
        var e = assertThrows(IllegalStateException.class, () -> svc.invoke("echo", new byte[3 << 20]));
        assertTrue(e.getMessage().contains("could not send"), e.getMessage());
        assertEquals("a", new Wire.In(svc.invoke("echo", str("a"))).string());
        Files.setPosixFilePermissions(w.sharedDir(), was);
        assertEquals(3 << 20, svc.invoke("echo", new byte[3 << 20]).length);
        assertEquals(1, w.starts());
    }

    @Test void jvmOptionsFromTheEnvironmentAreSaidNotToPass() {
        var none = java.util.Set.<String>of();
        assertNull(WorkerEnvironment.message(java.util.Set.of("PATH", "HF_TOKEN"), none));
        String m = WorkerEnvironment.message(java.util.Set.of("PATH", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS"), none);
        assertTrue(m.startsWith("JAVA_TOOL_OPTIONS and JDK_JAVA_OPTIONS are set"), m);
        assertNull(WorkerEnvironment.message(java.util.Set.of("JAVA_TOOL_OPTIONS"), java.util.Set.of("JAVA_TOOL_OPTIONS")), "passed after all");
    }

    @Test void aClosedWorkersThreadsEnd() throws Exception {
        Worker w = new Worker("threads", FAST);
        pid(w.open(SERVICE, null));
        java.util.function.Supplier<List<String>> threads = () -> Thread.getAllStackTraces().keySet().stream().map(Thread::getName)
                .filter(n -> n.startsWith("fornax-worker-") && n.endsWith("-threads")).toList();
        assertEquals(3, threads.get().size(), () -> "its output, its reader and its writer: " + threads.get());
        w.close();
        for (int i = 0; i < 100 && !threads.get().isEmpty(); i++) Thread.sleep(50);
        assertEquals(List.of(), threads.get());
    }

    @Test void aWorkerThatCantStartSaysWhoStartedIt() {
        Worker w = worker(FAST.withJvmArgs("-XX:NoSuchOption"));
        var e = assertThrows(WorkerCrashedException.class, () -> w.open(SERVICE, null));
        assertTrue(java.util.Arrays.stream(e.getSuppressed()).flatMap(t -> java.util.Arrays.stream(t.getStackTrace()))
                .anyMatch(f -> f.getMethodName().contains("aWorkerThatCantStartSaysWhoStartedIt")), () -> java.util.Arrays.toString(e.getSuppressed()));
    }

    @Test void anEnvironmentThatCantBeIsRefusedWhereItIsMade() {
        for (String n : List.of("", "A=B", "=A", "A\0B"))
            assertThrows(IllegalArgumentException.class, () -> FAST.withEnvironment(java.util.Map.of(n, "v")), n);
        var e = assertThrows(IllegalArgumentException.class, () -> FAST.withEnvironment(java.util.Map.of("A", "sec\0ret")));
        assertFalse(e.getMessage().contains("sec"), e.getMessage());
        FAST.withEnvironment(java.util.Map.of("A", "", "B", "x=y"));
    }

    @Test void aStartThatFailsForAnyReasonLeavesNothing() throws Exception {
        Worker w = worker(FAST.withJvmArgs("no\0argument"));   // ProcessBuilder's IOException
        var before = workerDirs();
        assertThrows(RuntimeException.class, () -> w.open(SERVICE, null));
        Worker v = worker(FAST.withHeartbeat(Duration.ofSeconds(Long.MAX_VALUE), Duration.ofSeconds(30)));   // ArithmeticException, after it connected
        assertThrows(ArithmeticException.class, () -> v.open(SERVICE, null));
        assertFalse(v.isRunning());
        java.util.Set<java.nio.file.Path> left = workerDirs();
        for (int i = 0; i < 100; i++) {   // another process on this machine may start and end one meanwhile
            left.removeAll(before);
            left.retainAll(workerDirs());
            if (left.isEmpty()) break;
            Thread.sleep(50);
        }
        assertEquals(java.util.Set.of(), left);
        for (int i = 0; i < 100 && ProcessHandle.current().children().anyMatch(ProcessHandle::isAlive); i++) Thread.sleep(50);
        assertEquals(0, ProcessHandle.current().children().filter(ProcessHandle::isAlive).count(), "nor the process");
    }

    private static java.util.Set<java.nio.file.Path> workerDirs() throws java.io.IOException {
        var dirs = new java.util.TreeSet<java.nio.file.Path>();
        for (var d : List.of(java.nio.file.Path.of(System.getProperty("java.io.tmpdir")), java.nio.file.Path.of("/dev/shm")))
            if (Files.isDirectory(d)) try (var s = Files.list(d)) { s.filter(f -> f.getFileName().toString().startsWith("fornax-worker-") && Files.isDirectory(f)).forEach(dirs::add); }
        return dirs;
    }
}
