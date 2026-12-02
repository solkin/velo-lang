package integration

import Terminal
import compiler.VeloCompiler
import core.NativeRegistry
import core.SerializedProgram
import core.SocketSession
import core.VeloSocket
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.PrintStream
import java.net.ServerSocket
import java.net.Socket as JSocket
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * End-to-end tests of the reworked `Socket` native (sync & push bytes/UTF-8,
 * `connectTls`, `startTls` inside `onData`, and `try/catch` error handling)
 * compiled once and executed on all three VMs (`velo-vm`, `velo-vm2`, `velo-vm3`).
 */
class SocketIntegrationTest {

    private val tlsContext by lazy { createLocalTlsContext() }

    private fun createLocalTlsContext(): SSLContext {
        val ksFile = File.createTempFile("velo-sock-int", ".p12").apply { delete() }
        val pass = "changeit"
        try {
            val keytool = File(System.getProperty("java.home"), "bin/keytool").absolutePath
            val proc = ProcessBuilder(
                keytool, "-genkeypair",
                "-alias", "test",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost,ip:127.0.0.1",
                "-keystore", ksFile.absolutePath,
                "-storetype", "PKCS12",
                "-storepass", pass,
                "-keypass", pass,
                "-validity", "1",
            ).redirectErrorStream(true).start()
            val log = proc.inputStream.bufferedReader().readText()
            check(proc.waitFor() == 0) { "keytool failed:\n$log" }

            val ks = KeyStore.getInstance("PKCS12")
            FileInputStream(ksFile).use { ks.load(it, pass.toCharArray()) }

            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(ks, pass.toCharArray())
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(ks)

            return SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, tmf.trustManagers, null)
            }
        } finally {
            ksFile.delete()
        }
    }

    private fun compileRegistry() = NativeRegistry()
        .register(Terminal::class)
        .register("Socket", VeloSocket::class)

    private fun runRegistry(session: SocketSession) = NativeRegistry()
        .register(Terminal::class)
        .register("Socket", VeloSocket::class) { VeloSocket.create(session) }

    private fun compile(source: String): SerializedProgram {
        val tmp = File.createTempFile("velo-sock", ".vel")
        tmp.writeText(source)
        return try {
            VeloCompiler(compileRegistry()).compile(tmp.path) ?: fail("compilation failed")
        } finally {
            tmp.delete()
        }
    }

    private fun capture(block: () -> Unit): String {
        val baos = ByteArrayOutputStream()
        val old = System.out
        System.setOut(PrintStream(baos, true, "UTF-8"))
        try {
            block()
        } finally {
            System.setOut(old)
        }
        return baos.toString(Charsets.UTF_8).lineSequence()
            .filterNot { it.isBlank() || it.startsWith("✓") || it.startsWith("⏹") || it.startsWith("!!") }
            .joinToString("\n")
    }

    private data class Backend(val name: String, val run: (SerializedProgram, NativeRegistry) -> Unit)

    private val backends = listOf(
        Backend("velo-vm") { p, r -> vm.VeloRuntime(r).run(p) },
        Backend("velo-vm2") { p, r -> vm2.VeloRuntime(r).run(p) },
        Backend("velo-vm3") { p, r -> vm3.VeloRuntime(r).run(p) },
    )

    private fun runOnAllBackends(
        source: String,
        useTlsFactory: Boolean = false,
        serveOnce: (JSocket) -> Unit,
    ): String {
        val outputs = mutableListOf<Pair<String, String>>()
        for (backend in backends) {
            val serverErr = AtomicReference<Throwable?>()
            ServerSocket(0).use { srv ->
                val serverThread = Thread {
                    try {
                        srv.accept().use(serveOnce)
                    } catch (t: Throwable) {
                        serverErr.set(t)
                    }
                }.apply { start() }

                val program = compile(source.replace("__PORT__", srv.localPort.toString()))
                val session = if (useTlsFactory) SocketSession(tlsContext.socketFactory) else SocketSession()
                val out = try {
                    capture { backend.run(program, runRegistry(session)) }
                } finally {
                    session.closeAll()
                }
                serverThread.join(5000)
                serverErr.get()?.let { throw AssertionError("[${backend.name}] server failed", it) }
                outputs += backend.name to out
            }
        }
        val distinct = outputs.map { it.second }.distinct()
        if (distinct.size > 1) {
            fail("backends diverge:\n" + outputs.joinToString("\n") { "--- ${it.first} ---\n${it.second}" })
        }
        return distinct.first()
    }

    @Test
    fun `sync bytes and utf8 text round-trip across all VMs`() {
        val src = """
            Terminal term = new Terminal()
            Socket sock = new Socket()
            sock.connect("127.0.0.1", __PORT__)
            sock.writeLine("Привет")
            str line = sock.readLine()
            array[byte] out = new array[byte](4)
            out[0] = 0.byte()
            out[1] = 65.byte()
            out[2] = 127.byte()
            out[3] = (-1).byte()
            sock.writeBytes(out)
            array[byte] got = sock.readBytes(4)
            term.println(line)
            term.println(got.len().str() + ":" + got[0].int().str() + "," + got[1].int().str() + "," + got[2].int().str() + "," + got[3].int().str())
            sock.close()
        """.trimIndent()

        val result = runOnAllBackends(src) { peer ->
            val r = peer.inputStream.bufferedReader(Charsets.UTF_8)
            val line = r.readLine()
            peer.outputStream.write("ok:$line\n".toByteArray(Charsets.UTF_8))
            peer.outputStream.flush()
            val buf = ByteArray(4)
            var off = 0
            while (off < 4) {
                val n = peer.inputStream.read(buf, off, 4 - off)
                if (n == -1) break
                off += n
            }
            peer.outputStream.write(buf)
            peer.outputStream.flush()
        }

        assertEquals("ok:Привет\n4:0,65,127,-1", result)
    }

    @Test
    fun `async onBytes receives raw binary chunks and keeps event loop alive across all VMs`() {
        val src = """
            Terminal term = new Terminal()
            Socket sock = new Socket()
            int total = 0
            int checksum = 0
            sock.onBytes(func(array[byte] chunk) void {
                int i = 0
                while (i < chunk.len()) {
                    total = total + 1
                    checksum = checksum + chunk[i].int()
                    i = i + 1
                }
            })
            sock.onClose(func() void {
                term.println("bytes=" + total.str() + ",sum=" + checksum.str())
            })
            sock.connect("127.0.0.1", __PORT__)
        """.trimIndent()

        val result = runOnAllBackends(src) { peer ->
            peer.outputStream.write(byteArrayOf(0, 10, 20))
            peer.outputStream.flush()
            Thread.sleep(20)
            peer.outputStream.write(byteArrayOf(-1, 127))
            peer.outputStream.flush()
        }

        assertEquals("bytes=5,sum=156", result)
    }

    @Test
    fun `async onData with in-callback startTls works across all VMs`() {
        val src = """
            Terminal term = new Terminal()
            Socket sock = new Socket()
            bool tls = false
            str inbox = ""
            sock.onData(func(str chunk) void {
                if (!tls) {
                    if (chunk == "<proceed/>\n") {
                        sock.startTls("localhost")
                        tls = true
                        sock.writeLine("<hello/>")
                    }
                } else {
                    inbox = inbox + chunk
                }
            })
            sock.onClose(func() void {
                term.println("tls=" + tls.str() + "|" + inbox)
            })
            sock.connect("127.0.0.1", __PORT__)
            sock.writeLine("<starttls/>")
        """.trimIndent()

        val result = runOnAllBackends(src, useTlsFactory = true) { raw ->
            val r = raw.inputStream.bufferedReader(Charsets.UTF_8)
            val line = r.readLine()
            check(line == "<starttls/>") { "unexpected plaintext line: $line" }
            raw.outputStream.write("<proceed/>\n".toByteArray(Charsets.UTF_8))
            raw.outputStream.flush()

            val ssl = tlsContext.socketFactory.createSocket(raw, null, raw.port, true) as SSLSocket
            ssl.useClientMode = false
            ssl.startHandshake()
            val sr = ssl.inputStream.bufferedReader(Charsets.UTF_8)
            val enc = sr.readLine()
            check(enc == "<hello/>") { "unexpected tls line: $enc" }
            ssl.outputStream.write("<welcome>мир</welcome>".toByteArray(Charsets.UTF_8))
            ssl.outputStream.flush()
            ssl.close()
        }

        assertEquals("tls=true|<welcome>мир</welcome>", result)
    }

    @Test
    fun `connectTls works end-to-end across all VMs`() {
        val outputs = mutableListOf<Pair<String, String>>()
        for (backend in backends) {
            val serverErr = AtomicReference<Throwable?>()
            (tlsContext.serverSocketFactory.createServerSocket(0) as SSLServerSocket).use { srv ->
                val serverThread = Thread {
                    try {
                        (srv.accept() as SSLSocket).use { ssl ->
                            ssl.startHandshake()
                            val line = ssl.inputStream.bufferedReader(Charsets.UTF_8).readLine()
                            ssl.outputStream.write("secure:$line\n".toByteArray(Charsets.UTF_8))
                            ssl.outputStream.flush()
                        }
                    } catch (t: Throwable) {
                        serverErr.set(t)
                    }
                }.apply { start() }

                val src = """
                    Terminal term = new Terminal()
                    Socket sock = new Socket()
                    sock.connectTls("localhost", ${srv.localPort})
                    sock.writeLine("ping")
                    term.println(sock.readLine())
                    sock.close()
                """.trimIndent()
                val program = compile(src)
                val session = SocketSession(tlsContext.socketFactory)
                val out = try {
                    capture { backend.run(program, runRegistry(session)) }
                } finally {
                    session.closeAll()
                }
                serverThread.join(5000)
                serverErr.get()?.let { throw AssertionError("[${backend.name}] TLS server failed", it) }
                outputs += backend.name to out
            }
        }
        for ((name, out) in outputs) {
            assertEquals("secure:ping", out, "mismatch on $name")
        }
    }

    @Test
    fun `connect failure is catchable via try catch across all VMs`() {
        val src = """
            Terminal term = new Terminal()
            Socket sock = new Socket()
            sock.setTimeout(500)
            try {
                sock.connect("127.0.0.1", 1)
                term.println("UNEXPECTED")
            } catch (Error e) {
                term.println("caught:" + e.kind)
            }
        """.trimIndent()
        val program = compile(src)
        for (backend in backends) {
            val session = SocketSession()
            val out = try {
                capture { backend.run(program, runRegistry(session)) }
            } finally {
                session.closeAll()
            }
            assertEquals("caught:native", out, "mismatch on ${backend.name}")
        }
    }

    @Test
    fun `tls callback example from standard library docs compiles cleanly`() {
        val src = """
            Terminal term = new Terminal()
            Socket sock = new Socket()
            sock.onData(func(str chunk) void {
                term.print(chunk)
            })
            sock.onError(func(str err) void {
                term.println("error: " + err)
            })
            sock.onClose(func() void {
                term.println("closed")
            })
            sock.connectTls("example.com", 443)
            sock.write("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n")
        """.trimIndent()
        compile(src)
    }

    @Test
    fun `onClose arity mismatch releases callbacks and exits without hanging across all VMs`() {
        val src = """
            Terminal term = new Terminal()
            Socket sock = new Socket()
            sock.onData(func(str chunk) void {
                term.println("got:" + chunk)
            })
            sock.onClose(func(int unexpected) void {
                term.println("UNREACHABLE")
            })
            sock.connect("127.0.0.1", __PORT__)
        """.trimIndent()

        for (backend in backends) {
            ServerSocket(0).use { srv ->
                val serverThread = Thread {
                    runCatching {
                        srv.accept().use { peer ->
                            peer.outputStream.write("hi".toByteArray(Charsets.UTF_8))
                            peer.outputStream.flush()
                        }
                    }
                }.apply { start() }

                val program = compile(src.replace("__PORT__", srv.localPort.toString()))
                val session = SocketSession()
                try {
                    // May succeed with diagnostic on stderr (velo-vm eager validation) or fail cleanly (velo-vm3),
                    // but must never hang with leaked retained callbacks on any backend.
                    runCatching { capture { backend.run(program, runRegistry(session)) } }
                } finally {
                    session.closeAll()
                    serverThread.join(5000)
                }
            }
        }
    }

    @Test
    fun `unhandled error inside onClose fails VM loudly instead of being swallowed`() {
        val src = """
            Terminal term = new Terminal()
            Socket sock = new Socket()
            sock.onData(func(str chunk) void {
                term.println("got:" + chunk)
            })
            sock.onClose(func() void {
                throw "close exploded"
            })
            sock.connect("127.0.0.1", __PORT__)
        """.trimIndent()

        // Verify both shipping runtimes: CLI (velo-vm) and Android (velo-vm3).
        val shipping = backends.filter { it.name == "velo-vm" || it.name == "velo-vm3" }
        for (backend in shipping) {
            ServerSocket(0).use { srv ->
                val serverThread = Thread {
                    runCatching {
                        srv.accept().use { peer ->
                            peer.outputStream.write("hi".toByteArray(Charsets.UTF_8))
                            peer.outputStream.flush()
                        }
                    }
                }.apply { start() }

                val program = compile(src.replace("__PORT__", srv.localPort.toString()))
                val session = SocketSession()
                var threw: Throwable? = null
                try {
                    capture { backend.run(program, runRegistry(session)) }
                } catch (t: Throwable) {
                    threw = t
                } finally {
                    session.closeAll()
                    serverThread.join(5000)
                }
                if (threw == null) {
                    fail("[${backend.name}] expected unhandled error inside onClose to fail VM")
                }
            }
        }
    }
}
