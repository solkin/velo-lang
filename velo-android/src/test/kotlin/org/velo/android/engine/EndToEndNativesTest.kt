package org.velo.android.engine

import compiler.VeloCompiler
import core.BagReader
import core.BagWriter
import core.Bytecode
import core.NativeRegistry
import core.VeloAssets
import core.VeloBundle
import core.VeloSocket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import vm3.VeloRuntime
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end host test: compiles a `.vel` program that exercises Terminal + Time +
 * FileSystem against the app's natives, then runs it on [VeloRuntime] with the same
 * registry — exactly the path a file-picked `.vbc` takes on the device, minus Android.
 * Proves the natives both link and execute, not just that they introspect.
 */
class EndToEndNativesTest {

    private fun registry() = NativeRegistry()
        .register("Terminal", AndroidTerminal::class)
        .register("Time", VeloTime::class)
        .register("FileSystem", VeloFileSystem::class)
        .register("Http", VeloHttp::class)
        .register("Socket", VeloSocket::class)
        .register("Assets", VeloAssets::class)

    @Test
    fun runsProgramUsingTerminalAndFileSystem() {
        val dataFile = File.createTempFile("velo-e2e", ".txt").apply { delete() }
        val path = dataFile.absolutePath.replace("\\", "\\\\")

        val source = """
            Terminal term = new Terminal();
            FileSystem fs = new FileSystem();
            Time time = new Time();
            time.sleep(1);
            fs.write("$path", "hello-velo");
            term.print(fs.read("$path"));
        """.trimIndent()

        val velFile = File.createTempFile("velo-e2e", ".vel").apply { writeText(source) }

        try {
            val registry = registry()
            val program = VeloCompiler(registry).compile(velFile.absolutePath)
                ?: error("compilation failed")

            val output = StringBuilder()
            val binding = TerminalBinding(onOutput = { output.append(it) }, stdin = HostStdin())
            AndroidTerminal.current.set(binding)
            try {
                VeloRuntime(registry).run(program)
            } finally {
                AndroidTerminal.current.remove()
            }

            assertEquals("hello-velo", output.toString())
        } finally {
            velFile.delete()
            dataFile.delete()
        }
    }

    @Test
    fun runsBagBundleWithAssetsFromMainAndActorThreads() {
        val source = """
            Terminal term = new Terminal();
            Assets assets = new Assets();

            actor class Loader() {
                func readHeader() int {
                    Assets a = new Assets();
                    array[byte] raw = a.readBytes("sprites/tile.bin");
                    return raw.len() * 100 + raw[0].int();
                };
            };

            term.print(assets.exists("text/greeting.txt").str());
            term.print("|");
            term.print(assets.readText("text/greeting.txt"));
            term.print("|");
            term.print(assets.list("").len().str());
            term.print("|");
            actor[Loader] loader = new Loader();
            int code = await async loader.readHeader();
            term.print(code.str());
        """.trimIndent()

        val velFile = File.createTempFile("velo-bag-e2e", ".vel").apply { writeText(source) }
        try {
            val registry = registry()
            val compiled = VeloCompiler(registry).compile(velFile.absolutePath)
                ?: error("compilation failed")
            val vbcBytes = ByteArrayOutputStream().also { baos ->
                DataOutputStream(baos).use { Bytecode.write(compiled, it) }
            }.toByteArray()

            val bagBytes = ByteArrayOutputStream().also { baos ->
                BagWriter.write(
                    mapOf(
                        VeloBundle.ENTRY_MAIN to vbcBytes,
                        "assets/text/greeting.txt" to "hi-bag".toByteArray(),
                        "assets/sprites/tile.bin" to byteArrayOf(7, 8, 9),
                    ),
                    baos,
                )
            }.toByteArray()

            val output = StringBuilder()
            BagReader.open(bagBytes).use { bag ->
                val loaded = VeloBundle.readMainProgram(bag)
                val store = VeloBundle.assetStore(bag)
                val runRegistry = registry()
                    .register("Assets", VeloAssets::class) { VeloAssets.create(store) }
                val binding = TerminalBinding(onOutput = { output.append(it) }, stdin = HostStdin())
                AndroidTerminal.current.set(binding)
                try {
                    VeloRuntime(runRegistry)
                        .actorPlacement { AndroidActorDispatcherFactory(parallelism = 1) }
                        .run(loaded)
                } finally {
                    AndroidTerminal.current.remove()
                }
            }

            assertEquals("true|hi-bag|2|307", output.toString())
        } finally {
            velFile.delete()
        }
    }

    @Test
    fun programSourceStaysOpenUntilActiveRunReleases() {
        val closes = AtomicInteger(0)
        val source = ProgramSource(
            bytecode = ByteArray(0),
            backing = Closeable { closes.incrementAndGet() },
        )

        assertTrue(source.retain())
        // Owner closes (e.g. Activity.onDestroy) while background run still holds a ref.
        source.close()
        source.close() // idempotent
        assertEquals(0, closes.get())

        // Background run finishes and releases -> backing closes exactly once.
        source.release()
        assertEquals(1, closes.get())
        assertFalse(source.retain())
    }

    @Test
    fun archiveStaysOpenForInFlightActorReadAfterSessionStopAndOwnerClose() {
        val actorSource = """
            Terminal term = new Terminal();
            Time time = new Time();
            Assets assets = new Assets();

            actor class Reader() {
                Time t = new Time();
                func slowRead() str {
                    Assets a = new Assets();
                    t.sleep(150);
                    return a.readText("data.txt");
                };
            };

            actor[Reader] r = new Reader();
            future[str] f = async r.slowRead();
            term.print("READY");
            str got = await f;
            term.print(got);
        """.trimIndent()

        val velFile = File.createTempFile("velo-actor-close", ".vel").apply { writeText(actorSource) }
        try {
            val compiled = VeloCompiler(registry()).compile(velFile.absolutePath)
                ?: error("compilation failed")
            val vbcBytes = ByteArrayOutputStream().also { baos ->
                DataOutputStream(baos).use { Bytecode.write(compiled, it) }
            }.toByteArray()

            val bagFile = File.createTempFile("velo-actor-close", ".bag")
            try {
                BagWriter.write(
                    mapOf(
                        VeloBundle.ENTRY_MAIN to vbcBytes,
                        "assets/data.txt" to "actor-ok".toByteArray(),
                    ),
                    bagFile,
                )

                val bagClosed = CountDownLatch(1)
                val actorReadDone = CountDownLatch(1)
                val actorReadResult = AtomicReference<String?>()
                val actorReadError = AtomicReference<Throwable?>()
                val bag = BagReader.open(bagFile)
                val innerStore = VeloBundle.assetStore(bag)
                val observingStore = object : core.AssetStore by innerStore {
                    override fun readText(path: String): String = try {
                        innerStore.readText(path).also { actorReadResult.set(it) }
                    } catch (t: Throwable) {
                        actorReadError.set(t)
                        throw t
                    } finally {
                        actorReadDone.countDown()
                    }
                }
                val trackedClose = Closeable {
                    bag.close()
                    bagClosed.countDown()
                }
                val source = ProgramSource(VeloBundle.readMainBytecode(bag), observingStore, trackedClose)

                val ready = CountDownLatch(1)
                val finished = CountDownLatch(1)
                val runFailure = AtomicReference<Throwable?>()
                val session = VeloTerminalSession(
                    onOutput = { chunk -> if (chunk.contains("READY")) ready.countDown() },
                    onFinished = { err, _ ->
                        runFailure.set(err)
                        finished.countDown()
                    },
                )
                session.start(source)
                assertTrue("actor should have started", ready.await(5, TimeUnit.SECONDS))

                // Simulate TerminalActivity.onDestroy() while the actor is still in slowRead().
                session.stop()
                source.close()

                // Main thread stops, actor finishes reading cleanly, then bag closes.
                assertTrue("main session should exit", finished.await(5, TimeUnit.SECONDS))
                assertTrue("actor read should complete", actorReadDone.await(5, TimeUnit.SECONDS))
                assertTrue("bag should close once actor pool terminates", bagClosed.await(5, TimeUnit.SECONDS))
                assertEquals(null, runFailure.get())
                assertEquals(null, actorReadError.get())
                assertEquals("actor-ok", actorReadResult.get())
            } finally {
                bagFile.delete()
            }
        } finally {
            velFile.delete()
        }
    }

    @Test
    fun stopDuringFileReadDoesNotBreakRerunOnSameProgramSource() {
        val sourceCode = """
            Terminal term = new Terminal();
            Assets assets = new Assets();
            int i = 0;
            while (i < 200) {
                str s = assets.readText("payload.txt");
                if (i == 0) { term.print(s); };
                i = i + 1;
            };
        """.trimIndent()

        val velFile = File.createTempFile("velo-stop-rerun", ".vel").apply { writeText(sourceCode) }
        val bagFile = File.createTempFile("velo-stop-rerun", ".bag")
        try {
            val compiled = VeloCompiler(registry()).compile(velFile.absolutePath)
                ?: error("compilation failed")
            val vbcBytes = ByteArrayOutputStream().also { baos ->
                DataOutputStream(baos).use { Bytecode.write(compiled, it) }
            }.toByteArray()
            BagWriter.write(
                mapOf(
                    VeloBundle.ENTRY_MAIN to vbcBytes,
                    "assets/payload.txt" to "rerun-ok".toByteArray(),
                ),
                bagFile,
            )

            val source = ProgramSource.fromBag(BagReader.open(bagFile))
            try {
                // First run: interrupt right while it is reading from the `.bag` file.
                val firstSeen = CountDownLatch(1)
                val firstDone = CountDownLatch(1)
                val firstSession = VeloTerminalSession(
                    onOutput = { firstSeen.countDown() },
                    onFinished = { _, _ -> firstDone.countDown() },
                )
                firstSession.start(source)
                assertTrue(firstSeen.await(5, TimeUnit.SECONDS))
                firstSession.stop()
                assertTrue(firstDone.await(5, TimeUnit.SECONDS))

                // Second run ("Run again") on the exact same ProgramSource must still succeed.
                val secondOut = StringBuilder()
                val secondDone = CountDownLatch(1)
                val secondErr = AtomicReference<Throwable?>()
                val secondSession = VeloTerminalSession(
                    onOutput = { secondOut.append(it) },
                    onFinished = { err, _ ->
                        secondErr.set(err)
                        secondDone.countDown()
                    },
                )
                secondSession.start(source)
                assertTrue(secondDone.await(5, TimeUnit.SECONDS))
                assertEquals(null, secondErr.get())
                assertEquals("rerun-ok", secondOut.toString())
            } finally {
                source.close()
            }
        } finally {
            velFile.delete()
            bagFile.delete()
        }
    }

    @Test
    fun stopUnblocksGuestBlockedOnSocketRead() {
        java.net.ServerSocket(0).use { srv ->
            val accepted = AtomicReference<java.net.Socket?>()
            val serverThread = Thread {
                runCatching {
                    val peer = srv.accept()
                    accepted.set(peer)
                    Thread.sleep(5000)
                }
            }.apply { start() }

            val sourceCode = """
                Terminal term = new Terminal();
                Socket sock = new Socket();
                sock.connect("127.0.0.1", ${srv.localPort});
                term.print("CONNECTED");
                array[byte] buf = sock.readBytes(16);
                term.print(buf.len().str());
            """.trimIndent()
            val velFile = File.createTempFile("velo-sock-stop", ".vel").apply { writeText(sourceCode) }
            try {
                val compiled = VeloCompiler(registry()).compile(velFile.absolutePath)
                    ?: error("compilation failed")
                val vbcBytes = ByteArrayOutputStream().also { baos ->
                    DataOutputStream(baos).use { Bytecode.write(compiled, it) }
                }.toByteArray()

                val connected = CountDownLatch(1)
                val finished = CountDownLatch(1)
                val runErr = AtomicReference<Throwable?>()
                val session = VeloTerminalSession(
                    onOutput = { chunk -> if (chunk.contains("CONNECTED")) connected.countDown() },
                    onFinished = { err, _ ->
                        runErr.set(err)
                        finished.countDown()
                    },
                )
                session.start(vbcBytes)
                assertTrue("socket should connect", connected.await(5, TimeUnit.SECONDS))

                session.stop()
                assertTrue("session.stop() should unblock socket read and finish", finished.await(5, TimeUnit.SECONDS))
                assertEquals(null, runErr.get())
            } finally {
                velFile.delete()
                accepted.get()?.close()
                serverThread.join(2000)
            }
        }
    }

    @Test
    fun actorOwnedOnCloseRunsBeforeSessionExitsWhileActorWasBusyOnSecondSocket() {
        java.net.ServerSocket(0).use { srv1 ->
            java.net.ServerSocket(0).use { srv2 ->
                val peer2 = AtomicReference<java.net.Socket?>()
                val sock1Closed = CountDownLatch(1)
                val sock2Accepted = CountDownLatch(1)
                val t1 = Thread {
                    runCatching {
                        srv1.accept().use { _ ->
                            // Wait until actor is blocked reading socket 2, then close socket 1 to trigger onClose.
                            sock2Accepted.await(5, TimeUnit.SECONDS)
                            Thread.sleep(50)
                        }
                        sock1Closed.countDown()
                    }
                }.apply { start() }
                val t2 = Thread {
                    runCatching {
                        val p = srv2.accept()
                        peer2.set(p)
                        sock2Accepted.countDown()
                        // Keep actor blocked on socket 2 until after socket 1's reader has posted onClose & released its retain.
                        sock1Closed.await(5, TimeUnit.SECONDS)
                        Thread.sleep(150)
                        p.outputStream.write("done\n".toByteArray(Charsets.UTF_8))
                        p.outputStream.flush()
                        p.close()
                    }
                }.apply { start() }

                val sourceCode = """
                    Terminal term = new Terminal();

                    actor class NetWorker() {
                        Socket s1 = new Socket();
                        Socket s2 = new Socket();

                        func open(func[(str) void] report) void {
                            s1.onData(func(str chunk) void { });
                            s1.onClose(func() void {
                                report("ON_CLOSE_RAN");
                            });
                            s1.connect("127.0.0.1", ${srv1.localPort});
                            s2.connect("127.0.0.1", ${srv2.localPort});
                        };

                        func waitSecond(func[(str) void] report) void {
                            str reply = s2.readLine();
                            report("S2:" + reply);
                            s2.close();
                        };
                    };

                    func log(str msg) void {
                        term.println(msg);
                    };

                    actor[NetWorker] w = new NetWorker();
                    await async w.open(log);
                    async w.waitSecond(log);
                """.trimIndent()

                val velFile = File.createTempFile("velo-actor-onclose", ".vel").apply { writeText(sourceCode) }
                try {
                    val compiled = VeloCompiler(registry()).compile(velFile.absolutePath)
                        ?: error("compilation failed")
                    val vbcBytes = ByteArrayOutputStream().also { baos ->
                        DataOutputStream(baos).use { Bytecode.write(compiled, it) }
                    }.toByteArray()

                    val output = StringBuilder()
                    val finished = CountDownLatch(1)
                    val runErr = AtomicReference<Throwable?>()
                    val session = VeloTerminalSession(
                        onOutput = { chunk -> synchronized(output) { output.append(chunk) } },
                        onFinished = { err, _ ->
                            runErr.set(err)
                            finished.countDown()
                        },
                    )
                    session.start(vbcBytes)
                    assertTrue("session should finish cleanly", finished.await(5, TimeUnit.SECONDS))
                    assertEquals(null, runErr.get())
                    val text = synchronized(output) { output.toString() }
                    assertTrue("expected S2:done in output, got: $text", text.contains("S2:done"))
                    assertTrue("expected ON_CLOSE_RAN before session exit, got: $text", text.contains("ON_CLOSE_RAN"))
                } finally {
                    velFile.delete()
                    peer2.get()?.close()
                    t1.join(2000)
                    t2.join(2000)
                }
            }
        }
    }
}
