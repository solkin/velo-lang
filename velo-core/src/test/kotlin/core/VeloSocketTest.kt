package core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.ServerSocket
import java.net.Socket as JSocket
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VeloSocketTest {

    /**
     * Minimal in-memory [VeloFunction] double that executes callbacks on a single
     * dedicated "owner" thread (mirroring a Velo actor / main dispatcher) and tracks
     * strict 1:1 retain/release balance.
     */
    private class StubCallback(
        private val owner: java.util.concurrent.ExecutorService,
        private val handler: (Array<out Any?>) -> Unit = {},
    ) : VeloFunction {
        val retainCount = AtomicInteger(0)
        val releaseCount = AtomicInteger(0)
        val balance: Int get() = retainCount.get() - releaseCount.get()

        override fun post(vararg args: Any?) {
            owner.execute { handler(args) }
        }

        override fun call(vararg args: Any?): CompletableFuture<Any?> {
            val cf = CompletableFuture<Any?>()
            owner.execute {
                try {
                    handler(args)
                    cf.complete(null)
                } catch (t: Throwable) {
                    cf.completeExceptionally(t)
                }
            }
            return cf
        }

        override fun retain() {
            retainCount.incrementAndGet()
        }

        override fun release() {
            releaseCount.incrementAndGet()
        }
    }

    /** Generates a temporary PKCS12 keystore + SSLContext with the given SAN extension via JDK `keytool`. */
    private class TestTlsContext(sanExt: String) {
        val sslContext: SSLContext

        init {
            val ksFile = File.createTempFile("velo-tls-test", ".p12").apply { delete() }
            val pass = "changeit"
            try {
                val keytool = File(System.getProperty("java.home"), "bin/keytool").absolutePath
                val proc = ProcessBuilder(
                    keytool, "-genkeypair",
                    "-alias", "test",
                    "-keyalg", "RSA",
                    "-keysize", "2048",
                    "-dname", "CN=localhost",
                    "-ext", "SAN=$sanExt",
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

                sslContext = SSLContext.getInstance("TLS")
                sslContext.init(kmf.keyManagers, tmf.trustManagers, null)
            } finally {
                ksFile.delete()
            }
        }

        fun clientFactory(): SSLSocketFactory = sslContext.socketFactory

        fun createServerSocket(): SSLServerSocket =
            sslContext.serverSocketFactory.createServerSocket(0) as SSLServerSocket

        fun wrapServerSocket(raw: JSocket): SSLSocket {
            val ssl = sslContext.socketFactory.createSocket(raw, null, raw.port, true) as SSLSocket
            ssl.useClientMode = false
            return ssl
        }
    }

    companion object {
        private val localhostTls by lazy { TestTlsContext("dns:localhost,ip:127.0.0.1") }
        private val wrongHostTls by lazy { TestTlsContext("dns:other.example.com") }
    }

    // ---- Sync TCP text & binary ----

    @Test
    fun `sync tcp exchanges utf8 text and full byte range`() {
        val session = SocketSession()
        val server = VeloSocket.create(session)
        server.bind(0)
        val port = server.localPort()
        assertTrue(port > 0)

        val payload = ByteArray(256) { it.toByte() } // 0x00 .. 0xFF including NUL and negative signed bytes
        val serverErr = AtomicReference<Throwable?>()
        val serverThread = Thread {
            try {
                val peer = server.accept()
                assertTrue(peer.connected())
                assertTrue(peer.remoteAddress().isNotEmpty())
                assertTrue(peer.remotePort() > 0)

                val line = peer.readLine()
                peer.writeLine("echo:$line")

                val got = readExact(peer, payload.size)
                peer.writeBytes(got)
                peer.writeBytes(ByteArray(0)) // empty write is a safe no-op
                peer.close()
            } catch (t: Throwable) {
                serverErr.set(t)
            }
        }.apply { start() }

        val client = VeloSocket.create(session)
        client.connect("127.0.0.1", port)
        assertTrue(client.connected())
        assertEquals(port, client.remotePort())
        assertTrue(client.localPort() > 0)

        val utf8 = "Привет, Velo 🌍!"
        client.writeLine(utf8)
        assertEquals("echo:$utf8", client.readLine())

        client.writeBytes(payload)
        assertContentEquals(payload, readExact(client, payload.size))

        // Corner cases: size <= 0 and EOF
        assertEquals("", client.read(0))
        assertEquals("", client.read(-5))
        assertContentEquals(ByteArray(0), client.readBytes(0))
        assertContentEquals(ByteArray(0), client.readBytes(-1))
        assertContentEquals(ByteArray(0), client.readBytes(16)) // peer closed -> EOF

        client.close()
        assertFalse(client.connected())
        client.close() // idempotent

        serverThread.join(5000)
        server.close()
        assertEquals(null, serverErr.get())
    }

    @Test
    fun `setTimeout triggers SocketTimeoutException on sync read`() {
        ServerSocket(0).use { srv ->
            val accepted = AtomicReference<JSocket?>()
            val t = Thread { runCatching { accepted.set(srv.accept()) } }.apply { start() }
            val client = VeloSocket()
            try {
                client.setTimeout(100)
                client.connect("127.0.0.1", srv.localPort)
                assertFailsWith<SocketTimeoutException> {
                    client.readBytes(16)
                }
            } finally {
                client.close()
                accepted.get()?.close()
                t.join(2000)
            }
        }
    }

    // ---- TLS: connectTls, hostname verification, SNI, startTls ----

    @Test
    fun `connectTls verifies dns hostname with SNI and ip literal without SNI error`() {
        val observedSni = AtomicReference<String?>()
        localhostTls.createServerSocket().use { srv ->
            val serverThread = Thread {
                repeat(2) {
                    val ssl = srv.accept() as SSLSocket
                    ssl.use {
                        it.startHandshake()
                        // Inspect SNI from handshake session (ExtendedSSLSession on JDK 11+).
                        val ext = it.session as? javax.net.ssl.ExtendedSSLSession
                        val sni = ext?.requestedServerNames?.filterIsInstance<SNIHostName>()?.firstOrNull()?.asciiName
                        if (sni != null) observedSni.set(sni)
                        val line = it.inputStream.bufferedReader(Charsets.UTF_8).readLine()
                        it.outputStream.write("tls:$line\n".toByteArray(Charsets.UTF_8))
                        it.outputStream.flush()
                    }
                }
            }.apply { start() }

            val session = SocketSession(localhostTls.clientFactory())
            try {
                // 1) DNS hostname: sends SNI and verifies DNS SAN.
                val dnsClient = VeloSocket.create(session)
                dnsClient.connectTls("localhost", srv.localPort)
                dnsClient.writeLine("hello-dns")
                assertEquals("tls:hello-dns", dnsClient.readLine())
                dnsClient.close()

                // 2) IP literal: skips SNI (no IllegalArgumentException) and verifies IP SAN.
                val ipClient = VeloSocket.create(session)
                ipClient.connectTls("127.0.0.1", srv.localPort)
                ipClient.writeLine("hello-ip")
                assertEquals("tls:hello-ip", ipClient.readLine())
                ipClient.close()
            } finally {
                session.closeAll()
                serverThread.join(5000)
            }
        }
        assertEquals("localhost", observedSni.get())
    }

    @Test
    fun `connectTls rejects mismatched certificate hostname`() {
        wrongHostTls.createServerSocket().use { srv ->
            val serverThread = Thread {
                runCatching {
                    (srv.accept() as SSLSocket).use { it.startHandshake() }
                }
            }.apply { start() }

            val session = SocketSession(wrongHostTls.clientFactory())
            val client = VeloSocket.create(session)
            try {
                assertFailsWith<SSLHandshakeException> {
                    client.connectTls("localhost", srv.localPort)
                }
            } finally {
                session.closeAll()
                serverThread.join(5000)
            }
        }
    }

    @Test
    fun `startTls upgrades plain tcp connection in sync mode`() {
        ServerSocket(0).use { srv ->
            val serverErr = AtomicReference<Throwable?>()
            val serverThread = Thread {
                try {
                    srv.accept().use { raw ->
                        val r = raw.inputStream.bufferedReader(Charsets.UTF_8)
                        val w = raw.outputStream
                        assertEquals("<starttls/>", r.readLine())
                        w.write("<proceed/>\n".toByteArray(Charsets.UTF_8))
                        w.flush()

                        val ssl = localhostTls.wrapServerSocket(raw)
                        ssl.startHandshake()
                        val sr = ssl.inputStream.bufferedReader(Charsets.UTF_8)
                        val sw = ssl.outputStream
                        assertEquals("<auth>секрет</auth>", sr.readLine())
                        sw.write("<success/>\n".toByteArray(Charsets.UTF_8))
                        sw.flush()
                        ssl.close()
                    }
                } catch (t: Throwable) {
                    serverErr.set(t)
                }
            }.apply { start() }

            val session = SocketSession(localhostTls.clientFactory())
            val client = VeloSocket.create(session)
            try {
                // Connect by IP, upgrade verifying DNS name "localhost" (XMPP style).
                client.connect("127.0.0.1", srv.localPort)
                client.writeLine("<starttls/>")
                assertEquals("<proceed/>", client.readLine())
                client.startTls("localhost")
                client.writeLine("<auth>секрет</auth>")
                assertEquals("<success/>", client.readLine())

                // Calling startTls twice must fail cleanly.
                assertFailsWith<IllegalStateException> {
                    client.startTls("localhost")
                }
            } finally {
                session.closeAll()
                serverThread.join(5000)
            }
            assertEquals(null, serverErr.get())
        }
    }

    // ---- Callback push mode: onData, onBytes, onClose, onError, startTls inside callback ----

    @Test
    fun `onData reassembles multi-byte utf8 split across tcp writes and fires onClose`() {
        val owner = Executors.newSingleThreadExecutor()
        val received = StringBuilder()
        val closedLatch = CountDownLatch(1)
        val errors = CopyOnWriteArrayList<String>()

        ServerSocket(0).use { srv ->
            val text = "Привет, мир! 🌍🚀 — проверка UTF-8"
            val utf8Bytes = text.toByteArray(Charsets.UTF_8)

            val serverThread = Thread {
                srv.accept().use { peer ->
                    // Send 1 byte at a time so multi-byte sequences split across TCP reads.
                    for (b in utf8Bytes) {
                        peer.outputStream.write(byteArrayOf(b))
                        peer.outputStream.flush()
                        Thread.sleep(2)
                    }
                }
            }.apply { start() }

            val session = SocketSession()
            val client = VeloSocket.create(session)
            val dataCb = StubCallback(owner) { args -> received.append(args[0] as String) }
            val closeCb = StubCallback(owner) { closedLatch.countDown() }
            val errCb = StubCallback(owner) { args -> errors.add(args[0] as String) }

            try {
                // Register callbacks BEFORE connect() and also verify setTimeout doesn't kill idle push listener.
                client.setTimeout(50)
                client.onData(dataCb)
                client.onClose(closeCb)
                client.onError(errCb)
                client.connect("127.0.0.1", srv.localPort)

                assertTrue(closedLatch.await(5, TimeUnit.SECONDS))
                assertEquals(text, received.toString())
                assertFalse(received.toString().contains('\uFFFD'))
                assertTrue(errors.isEmpty())
            } finally {
                session.closeAll()
                serverThread.join(5000)
                owner.shutdownNow()
            }

            // Wait briefly for reader finally block to finish releasing callbacks.
            waitUntil { dataCb.balance == 0 && closeCb.balance == 0 && errCb.balance == 0 }
            assertEquals(1, dataCb.retainCount.get())
            assertEquals(0, dataCb.balance)
            assertEquals(0, closeCb.balance)
            assertEquals(0, errCb.balance)
        }
    }

    @Test
    fun `onBytes delivers exact binary chunks including NUL and high bytes across large payload`() {
        val owner = Executors.newSingleThreadExecutor()
        val expected = ByteArray(65_536) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val collected = ByteArrayOutputStream()
        val closedLatch = CountDownLatch(1)

        ServerSocket(0).use { srv ->
            val serverThread = Thread {
                srv.accept().use { peer ->
                    // Send in awkward chunk sizes (including 0x00 and 0xFF boundaries).
                    var off = 0
                    while (off < expected.size) {
                        val len = minOf(1373, expected.size - off)
                        peer.outputStream.write(expected, off, len)
                        peer.outputStream.flush()
                        off += len
                    }
                }
            }.apply { start() }

            val session = SocketSession()
            val client = VeloSocket.create(session)
            val bytesCb = StubCallback(owner) { args ->
                collected.write(args[0] as ByteArray)
            }
            val closeCb = StubCallback(owner) { closedLatch.countDown() }

            try {
                // Register callbacks AFTER connect().
                client.connect("127.0.0.1", srv.localPort)
                client.onClose(closeCb)
                client.onBytes(bytesCb)

                assertTrue(closedLatch.await(5, TimeUnit.SECONDS))
                assertContentEquals(expected, collected.toByteArray())
            } finally {
                session.closeAll()
                serverThread.join(5000)
                owner.shutdownNow()
            }

            waitUntil { bytesCb.balance == 0 && closeCb.balance == 0 }
            assertEquals(0, bytesCb.balance)
            assertEquals(0, closeCb.balance)
        }
    }

    @Test
    fun `startTls called from inside onData and onBytes upgrades cleanly without race`() {
        val owner = Executors.newSingleThreadExecutor()
        try {
            // 1) Text mode (XMPP-like)
            ServerSocket(0).use { srv ->
                val serverErr = AtomicReference<Throwable?>()
                val serverThread = Thread {
                    try {
                        srv.accept().use { raw ->
                            val r = raw.inputStream.bufferedReader(Charsets.UTF_8)
                            assertEquals("<starttls/>", r.readLine())
                            raw.outputStream.write("<proceed/>\n".toByteArray(Charsets.UTF_8))
                            raw.outputStream.flush()

                            val ssl = localhostTls.wrapServerSocket(raw)
                            ssl.startHandshake()
                            val sr = ssl.inputStream.bufferedReader(Charsets.UTF_8)
                            assertEquals("<ping/>", sr.readLine())
                            ssl.outputStream.write("<pong>привет</pong>\n".toByteArray(Charsets.UTF_8))
                            ssl.outputStream.flush()
                            ssl.close()
                        }
                    } catch (t: Throwable) {
                        serverErr.set(t)
                    }
                }.apply { start() }

                val session = SocketSession(localhostTls.clientFactory())
                val client = VeloSocket.create(session)
                val upgraded = AtomicBoolean(false)
                val tlsBuf = StringBuilder()
                val closedLatch = CountDownLatch(1)

                client.onData(StubCallback(owner) { args ->
                    val chunk = args[0] as String
                    if (!upgraded.get()) {
                        if (chunk.contains("<proceed/>")) {
                            client.startTls("localhost")
                            upgraded.set(true)
                            client.writeLine("<ping/>")
                        }
                    } else {
                        tlsBuf.append(chunk)
                    }
                })
                client.onClose(StubCallback(owner) { closedLatch.countDown() })
                client.connect("127.0.0.1", srv.localPort)
                client.writeLine("<starttls/>")

                assertTrue(closedLatch.await(5, TimeUnit.SECONDS))
                assertTrue(upgraded.get())
                assertEquals("<pong>привет</pong>\n", tlsBuf.toString())
                serverThread.join(5000)
                assertEquals(null, serverErr.get())
            }

            // 2) Binary mode (onBytes + startTls inside callback)
            ServerSocket(0).use { srv ->
                val secretBytes = byteArrayOf(0x00, 0x01, 0x7F, -128, -1, 0x42)
                val serverErr = AtomicReference<Throwable?>()
                val serverThread = Thread {
                    try {
                        srv.accept().use { raw ->
                            val req = ByteArray(2)
                            assertEquals(2, raw.inputStream.read(req))
                            assertContentEquals(byteArrayOf(0x10, 0x20), req)
                            raw.outputStream.write(byteArrayOf(0x30, 0x40))
                            raw.outputStream.flush()

                            val ssl = localhostTls.wrapServerSocket(raw)
                            ssl.startHandshake()
                            val got = ByteArray(secretBytes.size)
                            var off = 0
                            while (off < got.size) {
                                val n = ssl.inputStream.read(got, off, got.size - off)
                                if (n == -1) break
                                off += n
                            }
                            ssl.outputStream.write(got)
                            ssl.outputStream.flush()
                            ssl.close()
                        }
                    } catch (t: Throwable) {
                        serverErr.set(t)
                    }
                }.apply { start() }

                val session = SocketSession(localhostTls.clientFactory())
                val client = VeloSocket.create(session)
                val upgraded = AtomicBoolean(false)
                val plainBuf = ByteArrayOutputStream()
                val tlsBuf = ByteArrayOutputStream()
                val closedLatch = CountDownLatch(1)

                client.onBytes(StubCallback(owner) { args ->
                    val chunk = args[0] as ByteArray
                    if (!upgraded.get()) {
                        plainBuf.write(chunk)
                        if (plainBuf.size() >= 2) {
                            client.startTls("localhost")
                            upgraded.set(true)
                            client.writeBytes(secretBytes)
                        }
                    } else {
                        tlsBuf.write(chunk)
                    }
                })
                client.onClose(StubCallback(owner) { closedLatch.countDown() })
                client.connect("127.0.0.1", srv.localPort)
                client.writeBytes(byteArrayOf(0x10, 0x20))

                assertTrue(closedLatch.await(5, TimeUnit.SECONDS))
                assertContentEquals(secretBytes, tlsBuf.toByteArray())
                serverThread.join(5000)
                assertEquals(null, serverErr.get())
            }
        } finally {
            owner.shutdownNow()
        }
    }

    @Test
    fun `close from inside onData does not deadlock and fires onClose once`() {
        val owner = Executors.newSingleThreadExecutor()
        val closeCount = AtomicInteger(0)
        val closedLatch = CountDownLatch(1)
        val errors = CopyOnWriteArrayList<String>()

        ServerSocket(0).use { srv ->
            val serverThread = Thread {
                srv.accept().use { peer ->
                    peer.outputStream.write("stop-me\n".toByteArray(Charsets.UTF_8))
                    peer.outputStream.flush()
                    Thread.sleep(500)
                }
            }.apply { start() }

            val client = VeloSocket()
            val dataCb = StubCallback(owner) {
                client.close()
            }
            val closeCb = StubCallback(owner) {
                closeCount.incrementAndGet()
                closedLatch.countDown()
            }
            val errCb = StubCallback(owner) { args -> errors.add(args[0] as String) }

            try {
                client.onData(dataCb)
                client.onClose(closeCb)
                client.onError(errCb)
                client.connect("127.0.0.1", srv.localPort)

                assertTrue(closedLatch.await(5, TimeUnit.SECONDS))
                assertEquals(1, closeCount.get())
                assertTrue(errors.isEmpty())
            } finally {
                client.close()
                serverThread.join(5000)
                owner.shutdownNow()
            }

            waitUntil { dataCb.balance == 0 && closeCb.balance == 0 && errCb.balance == 0 }
            assertEquals(0, dataCb.balance)
        }
    }

    @Test
    fun `close from outside onData unblocks reader without spurious onError`() {
        val owner = Executors.newSingleThreadExecutor()
        val closedLatch = CountDownLatch(1)
        val errors = CopyOnWriteArrayList<String>()

        ServerSocket(0).use { srv ->
            val accepted = AtomicReference<JSocket?>()
            val serverThread = Thread {
                runCatching {
                    val p = srv.accept()
                    accepted.set(p)
                    Thread.sleep(2000)
                }
            }.apply { start() }

            val client = VeloSocket()
            val dataCb = StubCallback(owner)
            val closeCb = StubCallback(owner) { closedLatch.countDown() }
            val errCb = StubCallback(owner) { args -> errors.add(args[0] as String) }

            try {
                client.onData(dataCb)
                client.onClose(closeCb)
                client.onError(errCb)
                client.connect("127.0.0.1", srv.localPort)
                Thread.sleep(50)
                client.close()

                assertTrue(closedLatch.await(5, TimeUnit.SECONDS))
                assertTrue(errors.isEmpty(), "expected no errors on intentional close, got $errors")
            } finally {
                accepted.get()?.close()
                serverThread.join(5000)
                owner.shutdownNow()
            }

            waitUntil { dataCb.balance == 0 && closeCb.balance == 0 && errCb.balance == 0 }
            assertEquals(0, dataCb.balance)
        }
    }

    @Test
    fun `mode guardrails and failed connect do not leak retained callbacks`() {
        val owner = Executors.newSingleThreadExecutor()
        try {
            // Failed connect after registering onData must never leave callback retained.
            val failing = VeloSocket()
            val cb = StubCallback(owner)
            failing.onData(cb)
            assertEquals(0, cb.retainCount.get())
            assertFailsWith<Exception> {
                failing.connect("127.0.0.1", 1)
            }
            assertEquals(0, cb.balance)

            // Cannot mix onData and onBytes, nor call sync read* while callback is active.
            ServerSocket(0).use { srv ->
                val serverThread = Thread { runCatching { srv.accept().use { Thread.sleep(500) } } }.apply { start() }
                val sock = VeloSocket()
                try {
                    sock.connect("127.0.0.1", srv.localPort)
                    sock.onData(StubCallback(owner))
                    assertFailsWith<IllegalStateException> { sock.onBytes(StubCallback(owner)) }
                    assertFailsWith<IllegalStateException> { sock.read(16) }
                    assertFailsWith<IllegalStateException> { sock.readLine() }
                    assertFailsWith<IllegalStateException> { sock.readBytes(16) }
                    // Calling startTls from outside onData while reader is running must throw.
                    assertFailsWith<IllegalStateException> { sock.startTls("localhost") }
                } finally {
                    sock.close()
                    serverThread.join(2000)
                }
            }
        } finally {
            owner.shutdownNow()
        }
    }

    @Test
    fun `socketSession closeAll releases callbacks without firing onClose and closes accepted peers`() {
        val owner = Executors.newSingleThreadExecutor()
        val closeFired = AtomicBoolean(false)
        val errorFired = AtomicBoolean(false)

        val session = SocketSession()
        val server = VeloSocket.create(session)
        server.bind(0)
        val port = server.localPort()

        val acceptedReady = CountDownLatch(1)
        val serverThread = Thread {
            runCatching {
                val peer = server.accept()
                acceptedReady.countDown()
                // Block on read until session.closeAll() tears down the accepted socket too.
                peer.readBytes(16)
            }
        }.apply { start() }

        val client = VeloSocket.create(session)
        val dataCb = StubCallback(owner)
        val closeCb = StubCallback(owner) { closeFired.set(true) }
        val errCb = StubCallback(owner) { errorFired.set(true) }

        try {
            client.onData(dataCb)
            client.onClose(closeCb)
            client.onError(errCb)
            client.connect("127.0.0.1", port)
            assertTrue(acceptedReady.await(5, TimeUnit.SECONDS))

            session.closeAll()

            waitUntil { dataCb.balance == 0 && closeCb.balance == 0 && errCb.balance == 0 }
            serverThread.join(5000)
            assertFalse(serverThread.isAlive, "accepted peer read should have been unblocked by session.closeAll()")
            assertFalse(client.connected())
            assertFalse(closeFired.get(), "session shutdown should not invoke onClose")
            assertFalse(errorFired.get(), "session shutdown should not invoke onError")
            assertEquals(0, dataCb.balance)
        } finally {
            owner.shutdownNow()
        }
    }

    @Test
    fun `switching from sync readLine to onData or onBytes preserves buffered bytes`() {
        val owner = Executors.newSingleThreadExecutor()
        try {
            // 1) Switching from readLine() to onData() preserves buffered UTF-8 text.
            ServerSocket(0).use { srv ->
                val serverThread = Thread {
                    srv.accept().use { peer ->
                        peer.outputStream.write("line1\nline2\n".toByteArray(Charsets.UTF_8))
                        peer.outputStream.flush()
                    }
                }.apply { start() }

                val client = VeloSocket()
                val rest = StringBuilder()
                val closedLatch = CountDownLatch(1)
                client.connect("127.0.0.1", srv.localPort)
                assertEquals("line1", client.readLine())
                client.onClose(StubCallback(owner) { closedLatch.countDown() })
                client.onData(StubCallback(owner) { args -> rest.append(args[0] as String) })

                assertTrue(closedLatch.await(5, TimeUnit.SECONDS))
                assertEquals("line2\n", rest.toString())
                serverThread.join(5000)
            }

            // 2) Switching from readLine() to onBytes() preserves exact binary body bytes.
            ServerSocket(0).use { srv ->
                val body = byteArrayOf(0x00, 0x01, 0x7F, -128, -1, 0x42)
                val serverThread = Thread {
                    srv.accept().use { peer ->
                        val packet = ByteArrayOutputStream().apply {
                            write("HDR:6\r\n".toByteArray(Charsets.UTF_8))
                            write(body)
                        }.toByteArray()
                        peer.outputStream.write(packet)
                        peer.outputStream.flush()
                    }
                }.apply { start() }

                val client = VeloSocket()
                val collected = ByteArrayOutputStream()
                val closedLatch = CountDownLatch(1)
                client.connect("127.0.0.1", srv.localPort)
                assertEquals("HDR:6", client.readLine())
                client.onClose(StubCallback(owner) { closedLatch.countDown() })
                client.onBytes(StubCallback(owner) { args -> collected.write(args[0] as ByteArray) })

                assertTrue(closedLatch.await(5, TimeUnit.SECONDS))
                assertContentEquals(body, collected.toByteArray())
                serverThread.join(5000)
            }
        } finally {
            owner.shutdownNow()
        }
    }

    @Test
    fun `readLine and read share buffer with readBytes without losing bytes`() {
        ServerSocket(0).use { srv ->
            val body = byteArrayOf(0x00, 0x05, 0x7F, -128, -1)
            val serverThread = Thread {
                srv.accept().use { peer ->
                    val packet = ByteArrayOutputStream().apply {
                        write("POST /bin\r\n".toByteArray(Charsets.UTF_8))
                        write("Привет".toByteArray(Charsets.UTF_8))
                        write(body)
                    }.toByteArray()
                    peer.outputStream.write(packet)
                    peer.outputStream.flush()
                }
            }.apply { start() }

            val client = VeloSocket()
            try {
                client.connect("127.0.0.1", srv.localPort)
                assertEquals("POST /bin", client.readLine())
                assertEquals("Привет", client.read(6))
                assertTrue(client.available() >= body.size)
                assertContentEquals(body, readExact(client, body.size))
            } finally {
                client.close()
                serverThread.join(5000)
            }
        }
    }

    @Test
    fun `socket can reconnect after user close but not after session closeAll`() {
        ServerSocket(0).use { srv ->
            val serverThread = Thread {
                repeat(2) { i ->
                    srv.accept().use { peer ->
                        val line = peer.inputStream.bufferedReader(Charsets.UTF_8).readLine()
                        peer.outputStream.write("run$i:$line\n".toByteArray(Charsets.UTF_8))
                        peer.outputStream.flush()
                    }
                }
            }.apply { start() }

            val session = SocketSession()
            val client = VeloSocket.create(session)
            try {
                client.connect("127.0.0.1", srv.localPort)
                client.writeLine("first")
                assertEquals("run0:first", client.readLine())
                client.close()
                assertFalse(client.connected())

                // Reconnect on the same Socket instance after user close().
                client.connect("127.0.0.1", srv.localPort)
                client.writeLine("second")
                assertEquals("run1:second", client.readLine())
                client.close()

                // Session shutdown is permanent: connect() must fail afterwards.
                session.closeAll()
                assertFailsWith<IllegalStateException> {
                    client.connect("127.0.0.1", srv.localPort)
                }
            } finally {
                session.closeAll()
                serverThread.join(5000)
            }
        }
    }

    @Test
    fun `closeAll returns immediately while TLS write is blocked on full send buffer`() {
        localhostTls.createServerSocket().use { srv ->
            val serverPeer = AtomicReference<SSLSocket?>()
            val handshakeDone = CountDownLatch(1)
            val serverThread = Thread {
                runCatching {
                    val peer = srv.accept() as SSLSocket
                    serverPeer.set(peer)
                    peer.receiveBufferSize = 4096
                    peer.startHandshake()
                    handshakeDone.countDown()
                    // Never read so the client's TCP/TLS send buffer fills up and blocks write().
                    Thread.sleep(10_000)
                }
            }.apply { start() }

            val session = SocketSession(localhostTls.clientFactory())
            val client = VeloSocket.create(session)
            client.connectTls("localhost", srv.localPort)
            assertTrue(handshakeDone.await(5, TimeUnit.SECONDS))

            val writeBlocked = CountDownLatch(1)
            val writeDone = CountDownLatch(1)
            val writeErr = AtomicReference<Throwable?>()
            val writerThread = Thread {
                val bigChunk = ByteArray(64 * 1024) { 0x5A }
                try {
                    var count = 0
                    while (true) {
                        if (count == 2) writeBlocked.countDown()
                        client.writeBytes(bigChunk)
                        count++
                    }
                } catch (t: Throwable) {
                    writeErr.set(t)
                } finally {
                    writeBlocked.countDown()
                    writeDone.countDown()
                }
            }.apply { start() }

            try {
                assertTrue(writeBlocked.await(5, TimeUnit.SECONDS))
                Thread.sleep(150) // Let writerThread saturate the TCP send buffer and block in TLS write.

                val startNs = System.nanoTime()
                session.closeAll()
                val closeAllMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

                assertTrue(closeAllMs < 1500, "closeAll() must not hang on SSLSocketImpl.recordLock, took ${closeAllMs}ms")
                assertTrue(writeDone.await(2, TimeUnit.SECONDS), "blocked TLS write should unblock immediately")
                assertTrue(writeErr.get() is java.io.IOException, "expected IOException, got ${writeErr.get()}")
            } finally {
                serverPeer.get()?.close()
                writerThread.join(2000)
                serverThread.join(2000)
            }
        }
    }

    @Test
    fun `onError is never dispatched after closeAll returns`() {
        val owner = Executors.newSingleThreadExecutor()
        val afterCloseAll = AtomicBoolean(false)
        val errorAfterCloseAll = AtomicBoolean(false)
        val closeAfterCloseAll = AtomicBoolean(false)

        try {
            // Hammer the race window between peer RST (triggering IOException -> onError) and closeAll().
            repeat(20) {
                ServerSocket(0).use { srv ->
                    val serverThread = Thread {
                        runCatching {
                            srv.accept().use { peer ->
                                peer.setSoLinger(true, 0) // RST on close
                                Thread.sleep(5)
                            }
                        }
                    }.apply { start() }

                    afterCloseAll.set(false)
                    val session = SocketSession()
                    val client = VeloSocket.create(session)
                    val errCb = object : VeloFunction {
                        override fun post(vararg args: Any?) {
                            if (afterCloseAll.get()) errorAfterCloseAll.set(true)
                        }
                        override fun call(vararg args: Any?): CompletableFuture<Any?> {
                            if (afterCloseAll.get()) errorAfterCloseAll.set(true)
                            return CompletableFuture.completedFuture(null)
                        }
                        override fun retain() {}
                        override fun release() {}
                    }
                    val closeCb = object : VeloFunction {
                        override fun post(vararg args: Any?) {
                            if (afterCloseAll.get()) closeAfterCloseAll.set(true)
                        }
                        override fun call(vararg args: Any?): CompletableFuture<Any?> {
                            if (afterCloseAll.get()) closeAfterCloseAll.set(true)
                            return CompletableFuture.completedFuture(null)
                        }
                        override fun retain() {}
                        override fun release() {}
                    }
                    client.onData(StubCallback(owner))
                    client.onError(errCb)
                    client.onClose(closeCb)
                    client.connect("127.0.0.1", srv.localPort)
                    Thread.sleep(5)
                    session.closeAll()
                    afterCloseAll.set(true)
                    serverThread.join(2000)
                    Thread.sleep(15)
                }
            }
            assertFalse(errorAfterCloseAll.get(), "onError must never be dispatched after closeAll() returns")
            assertFalse(closeAfterCloseAll.get(), "onClose must never be dispatched after closeAll() returns")
        } finally {
            owner.shutdownNow()
        }
    }

    @Test
    fun `onError fires on callback exception followed by onClose and balanced release`() {
        val owner = Executors.newSingleThreadExecutor()
        val errors = CopyOnWriteArrayList<String>()
        val closedLatch = CountDownLatch(1)

        ServerSocket(0).use { srv ->
            val serverThread = Thread {
                srv.accept().use { peer ->
                    peer.outputStream.write("boom".toByteArray(Charsets.UTF_8))
                    peer.outputStream.flush()
                    Thread.sleep(200)
                }
            }.apply { start() }

            val client = VeloSocket()
            val dataCb = StubCallback(owner) { throw RuntimeException("guest exploded") }
            val errCb = StubCallback(owner) { args -> errors.add(args[0] as String) }
            val closeCb = StubCallback(owner) { closedLatch.countDown() }

            try {
                client.onData(dataCb)
                client.onError(errCb)
                client.onClose(closeCb)
                client.connect("127.0.0.1", srv.localPort)

                assertTrue(closedLatch.await(5, TimeUnit.SECONDS))
                assertEquals(1, errors.size)
                assertTrue(errors[0].contains("guest exploded"))
            } finally {
                client.close()
                serverThread.join(5000)
                owner.shutdownNow()
            }

            waitUntil { dataCb.balance == 0 && errCb.balance == 0 && closeCb.balance == 0 }
            assertEquals(0, dataCb.balance)
            assertEquals(0, errCb.balance)
            assertEquals(0, closeCb.balance)
        }
    }

    @Test
    fun `failed startTls closes socket cleanly and leaves connected false`() {
        ServerSocket(0).use { srv ->
            val serverThread = Thread {
                runCatching {
                    srv.accept().use { raw ->
                        val ssl = wrongHostTls.wrapServerSocket(raw)
                        ssl.startHandshake()
                    }
                }
            }.apply { start() }

            val session = SocketSession(wrongHostTls.clientFactory())
            val client = VeloSocket.create(session)
            try {
                client.connect("127.0.0.1", srv.localPort)
                assertFailsWith<SSLHandshakeException> {
                    client.startTls("localhost")
                }
                assertFalse(client.connected())
                assertFailsWith<IllegalStateException> {
                    client.write("after-failed-tls")
                }
            } finally {
                session.closeAll()
                serverThread.join(5000)
            }
        }
    }

    @Test
    fun `close and closeAll unblock hung startTls handshake without deadlocking on writeLock`() {
        ServerSocket(0).use { srv ->
            val accepted = AtomicReference<JSocket?>()
            val serverThread = Thread {
                runCatching {
                    // Accept TCP and stay completely silent so TLS ClientHello hangs forever.
                    val peer = srv.accept()
                    accepted.set(peer)
                    Thread.sleep(5000)
                }
            }.apply { start() }

            val session = SocketSession(localhostTls.clientFactory())
            val client = VeloSocket.create(session)
            client.connect("127.0.0.1", srv.localPort)

            val handshakeStarted = CountDownLatch(1)
            val handshakeFinished = CountDownLatch(1)
            val handshakeErr = AtomicReference<Throwable?>()
            val tlsThread = Thread {
                handshakeStarted.countDown()
                try {
                    client.startTls("localhost")
                } catch (t: Throwable) {
                    handshakeErr.set(t)
                } finally {
                    handshakeFinished.countDown()
                }
            }.apply { start() }

            try {
                assertTrue(handshakeStarted.await(2, TimeUnit.SECONDS))
                Thread.sleep(100) // Let startTls enter startHandshake() holding writeLock.
                val startNs = System.nanoTime()
                session.closeAll()
                assertTrue(handshakeFinished.await(2, TimeUnit.SECONDS), "closeAll() must unblock startTls() immediately")
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                assertTrue(elapsedMs < 1500, "closeAll() took too long (${elapsedMs}ms)")
                assertTrue(handshakeErr.get() is java.io.IOException, "expected IOException, got ${handshakeErr.get()}")
            } finally {
                accepted.get()?.close()
                tlsThread.join(2000)
                serverThread.join(2000)
            }
        }
    }

    @Test
    fun `terminal onClose uses post so reader releases callbacks immediately without waiting`() {
        val posted = CountDownLatch(1)
        val postOnly = object : VeloFunction {
            val retainCount = AtomicInteger(0)
            val releaseCount = AtomicInteger(0)
            val balance: Int get() = retainCount.get() - releaseCount.get()
            override fun post(vararg args: Any?) { posted.countDown() }
            override fun call(vararg args: Any?): CompletableFuture<Any?> = CompletableFuture()
            override fun retain() { retainCount.incrementAndGet() }
            override fun release() { releaseCount.incrementAndGet() }
        }
        val owner = Executors.newSingleThreadExecutor()
        val dataCb = StubCallback(owner)

        ServerSocket(0).use { srv ->
            val serverThread = Thread {
                srv.accept().use { /* immediately EOF so reader posts onClose */ }
            }.apply { start() }

            val session = SocketSession()
            val client = VeloSocket.create(session)
            try {
                client.onData(dataCb)
                client.onClose(postOnly)
                client.connect("127.0.0.1", srv.localPort)

                assertTrue(posted.await(2, TimeUnit.SECONDS), "reader should post onClose")
                waitUntil(timeoutMs = 1500) { postOnly.balance == 0 && dataCb.balance == 0 }
                assertEquals(0, postOnly.balance)
                assertEquals(0, dataCb.balance)
            } finally {
                session.closeAll()
                serverThread.join(2000)
                owner.shutdownNow()
            }
        }
    }

    @Test
    fun `writeLine uses LF and write propagates real IOException on reset peer`() {
        ServerSocket(0).use { srv ->
            val rawLine = AtomicReference<ByteArray>()
            val serverThread = Thread {
                srv.accept().use { peer ->
                    val buf = ByteArray(6)
                    var off = 0
                    while (off < buf.size) {
                        val n = peer.inputStream.read(buf, off, buf.size - off)
                        if (n == -1) break
                        off += n
                    }
                    rawLine.set(buf.copyOf(off))
                    // Trigger TCP RST so subsequent writes fail with a real SocketException.
                    peer.setSoLinger(true, 0)
                }
            }.apply { start() }

            val client = VeloSocket()
            try {
                client.connect("127.0.0.1", srv.localPort)
                client.writeLine("hello")
                serverThread.join(2000)
                assertContentEquals("hello\n".toByteArray(Charsets.UTF_8), rawLine.get())

                // Write repeatedly until kernel delivers RST as IOException.
                var caught: java.io.IOException? = null
                val chunk = ByteArray(4096) { 0x41 }
                for (i in 0 until 64) {
                    try {
                        client.writeBytes(chunk)
                        Thread.sleep(5)
                    } catch (e: java.io.IOException) {
                        caught = e
                        break
                    }
                }
                assertTrue(caught != null, "expected IOException after peer RST")
                assertFalse(caught.message == "Socket write failed", "should surface real IOException, not generic PrintWriter error")
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `synchronous throw from onClose still releases all retained callbacks`() {
        val owner = Executors.newSingleThreadExecutor()
        val dataCb = StubCallback(owner)
        val brokenCloseCb = object : VeloFunction {
            val retainCount = AtomicInteger(0)
            val releaseCount = AtomicInteger(0)
            val balance: Int get() = retainCount.get() - releaseCount.get()
            override fun post(vararg args: Any?) {
                throw IllegalArgumentException("Callback expects 1 argument(s), got 0")
            }
            override fun call(vararg args: Any?): CompletableFuture<Any?> {
                throw IllegalArgumentException("Callback expects 1 argument(s), got 0")
            }
            override fun retain() { retainCount.incrementAndGet() }
            override fun release() { releaseCount.incrementAndGet() }
        }

        ServerSocket(0).use { srv ->
            val serverThread = Thread {
                srv.accept().use { /* immediate EOF */ }
            }.apply { start() }

            val client = VeloSocket()
            try {
                client.onData(dataCb)
                client.onClose(brokenCloseCb)
                client.connect("127.0.0.1", srv.localPort)

                waitUntil { dataCb.balance == 0 && brokenCloseCb.balance == 0 }
                assertEquals(1, dataCb.retainCount.get())
                assertEquals(0, dataCb.balance)
                assertEquals(1, brokenCloseCb.retainCount.get())
                assertEquals(0, brokenCloseCb.balance)
            } finally {
                client.close()
                serverThread.join(2000)
                owner.shutdownNow()
            }
        }
    }

    @Test
    fun `stale startTls failure does not clobber a reconnected socket or untrack it from session`() {
        ServerSocket(0).use { silentSrv ->
            ServerSocket(0).use { goodSrv ->
                val silentPeer = AtomicReference<JSocket?>()
                val silentThread = Thread {
                    runCatching {
                        val p = silentSrv.accept()
                        silentPeer.set(p)
                        Thread.sleep(5000)
                    }
                }.apply { start() }

                val goodPeer = AtomicReference<JSocket?>()
                val goodReady = CountDownLatch(1)
                val goodThread = Thread {
                    runCatching {
                        val p = goodSrv.accept()
                        goodPeer.set(p)
                        goodReady.countDown()
                        val line = p.inputStream.bufferedReader(Charsets.UTF_8).readLine()
                        if (line != null) {
                            p.outputStream.write("ok:$line\n".toByteArray(Charsets.UTF_8))
                            p.outputStream.flush()
                        }
                        Thread.sleep(5000)
                    }
                }.apply { start() }

                val session = SocketSession(localhostTls.clientFactory())
                val client = VeloSocket.create(session)
                client.connect("127.0.0.1", silentSrv.localPort)

                val tlsStarted = CountDownLatch(1)
                val tlsFailed = CountDownLatch(1)
                val tlsThread = Thread {
                    tlsStarted.countDown()
                    runCatching { client.startTls("localhost") }
                    tlsFailed.countDown()
                }.apply { start() }

                try {
                    assertTrue(tlsStarted.await(2, TimeUnit.SECONDS))
                    Thread.sleep(100) // Let startTls block inside startHandshake()

                    // Close the hung socket and immediately reconnect to goodSrv while old startTls unwinds.
                    client.close()
                    client.connect("127.0.0.1", goodSrv.localPort)
                    assertTrue(tlsFailed.await(2, TimeUnit.SECONDS))
                    assertTrue(goodReady.await(2, TimeUnit.SECONDS))

                    // New connection must remain healthy and unaffected by the stale startTls failure.
                    assertTrue(client.connected())
                    client.writeLine("still-alive")
                    assertEquals("ok:still-alive", client.readLine())

                    // And session.closeAll() must still track and close the new connection.
                    session.closeAll()
                    assertFalse(client.connected())
                } finally {
                    silentPeer.get()?.close()
                    goodPeer.get()?.close()
                    tlsThread.join(2000)
                    silentThread.join(2000)
                    goodThread.join(2000)
                }
            }
        }
    }

    @Test
    fun `available does not block in callback mode after readLine handoff`() {
        val owner = Executors.newSingleThreadExecutor()
        ServerSocket(0).use { srv ->
            val serverPeer = AtomicReference<JSocket?>()
            val serverThread = Thread {
                runCatching {
                    val peer = srv.accept()
                    serverPeer.set(peer)
                    peer.outputStream.write("HDR\n".toByteArray(Charsets.UTF_8))
                    peer.outputStream.flush()
                    // Stay open and silent so background reader is blocked in read().
                    Thread.sleep(5000)
                }
            }.apply { start() }

            val client = VeloSocket()
            try {
                client.connect("127.0.0.1", srv.localPort)
                assertEquals("HDR", client.readLine())
                client.onBytes(StubCallback(owner))
                Thread.sleep(100) // Ensure reader thread is blocked waiting on socket read().

                val startNs = System.nanoTime()
                val avail = client.available()
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                assertEquals(0, avail)
                assertTrue(elapsedMs < 500, "available() must return immediately, took ${elapsedMs}ms")
            } finally {
                client.close()
                serverPeer.get()?.close()
                serverThread.join(2000)
                owner.shutdownNow()
            }
        }
    }

    @Test
    fun `readLine returns immediately on bare CR without waiting for another byte`() {
        ServerSocket(0).use { srv ->
            val serverPeer = AtomicReference<JSocket?>()
            val serverThread = Thread {
                runCatching {
                    val peer = srv.accept()
                    serverPeer.set(peer)
                    peer.outputStream.write("READY\r".toByteArray(Charsets.UTF_8))
                    peer.outputStream.flush()
                    val reply = peer.inputStream.bufferedReader(Charsets.UTF_8).readLine()
                    if (reply == "GO") {
                        peer.outputStream.write("NEXT\r\n".toByteArray(Charsets.UTF_8))
                        peer.outputStream.flush()
                    }
                }
            }.apply { start() }

            val client = VeloSocket()
            try {
                client.setTimeout(300)
                client.connect("127.0.0.1", srv.localPort)
                assertEquals("READY", client.readLine())
                client.writeLine("GO")
                assertEquals("NEXT", client.readLine())
            } finally {
                client.close()
                serverPeer.get()?.close()
                serverThread.join(2000)
            }
        }
    }

    @Test
    fun `read preserves partial utf8 bytes across SocketTimeoutException`() {
        ServerSocket(0).use { srv ->
            val secondHalfReady = CountDownLatch(1)
            val serverThread = Thread {
                srv.accept().use { peer ->
                    val eAcute = "é".toByteArray(Charsets.UTF_8) // 0xC3 0xA9
                    val euro = "€".toByteArray(Charsets.UTF_8)   // 0xE2 0x82 0xAC
                    // Send first byte of 'é', wait for client timeout, then send remaining byte + first 2 bytes of '€'.
                    peer.outputStream.write(eAcute, 0, 1)
                    peer.outputStream.flush()
                    assertTrue(secondHalfReady.await(5, TimeUnit.SECONDS))
                    peer.outputStream.write(eAcute, 1, 1)
                    peer.outputStream.write(euro, 0, 2)
                    peer.outputStream.flush()
                    Thread.sleep(200)
                    peer.outputStream.write(euro, 2, 1)
                    peer.outputStream.flush()
                }
            }.apply { start() }

            val client = VeloSocket()
            try {
                client.setTimeout(100)
                client.connect("127.0.0.1", srv.localPort)

                // First read sees 0xC3 and times out waiting for 0xA9.
                assertFailsWith<SocketTimeoutException> {
                    client.read(4)
                }
                secondHalfReady.countDown()

                // Next read completes 'é' (must NOT become '\uFFFD'), and leaves partial '€' intact.
                assertEquals("é", client.read(4))

                // Next read sees 0xE2 0x82 and times out waiting for 0xAC.
                assertFailsWith<SocketTimeoutException> {
                    client.read(4)
                }
                // Next read completes '€'.
                assertEquals("€", client.read(4))
            } finally {
                client.close()
                serverThread.join(5000)
            }
        }
    }

    @Test
    fun `available returns 0 when split CRLF delivers only trailing LF and exact count once body arrives`() {
        ServerSocket(0).use { srv ->
            val lfSent = CountDownLatch(1)
            val sendBody = CountDownLatch(1)
            val bodySent = CountDownLatch(1)
            val serverThread = Thread {
                srv.accept().use { peer ->
                    // Packet 1: header ending with CR only.
                    peer.outputStream.write("HDR\r".toByteArray(Charsets.UTF_8))
                    peer.outputStream.flush()
                    Thread.sleep(50)
                    // Packet 2: trailing LF of CRLF (no body yet).
                    peer.outputStream.write("\n".toByteArray(Charsets.UTF_8))
                    peer.outputStream.flush()
                    lfSent.countDown()
                    assertTrue(sendBody.await(5, TimeUnit.SECONDS))
                    // Packet 3: actual binary body.
                    peer.outputStream.write(byteArrayOf(0x11, 0x22, 0x33))
                    peer.outputStream.flush()
                    bodySent.countDown()
                    Thread.sleep(200)
                }
            }.apply { start() }

            val client = VeloSocket()
            try {
                client.setTimeout(300)
                client.connect("127.0.0.1", srv.localPort)
                assertEquals("HDR", client.readLine())
                assertTrue(lfSent.await(5, TimeUnit.SECONDS))
                Thread.sleep(30) // Let trailing LF arrive in kernel receive buffer.

                // Trailing LF belongs to the previous CRLF and must NOT be reported as available body.
                assertEquals(0, client.available())

                sendBody.countDown()
                assertTrue(bodySent.await(5, TimeUnit.SECONDS))
                waitUntil { client.available() == 3 }
                assertEquals(3, client.available())
                assertContentEquals(byteArrayOf(0x11, 0x22, 0x33), client.readBytes(3))
            } finally {
                client.close()
                serverThread.join(5000)
            }
        }
    }

    private fun readExact(sock: VeloSocket, count: Int): ByteArray {
        val out = ByteArrayOutputStream(count)
        while (out.size() < count) {
            val chunk = sock.readBytes(count - out.size())
            if (chunk.isEmpty()) break
            out.write(chunk)
        }
        return out.toByteArray()
    }

    private fun waitUntil(timeoutMs: Long = 3000, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
    }
}
