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
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream
import java.net.ServerSocket
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * End-to-end verification of the pure-Velo XMPP engine (`velo-android/samples/xmpp/xmpp_*.vel`)
 * compiled with **only** `Terminal` + `Socket` (zero Android UI natives) and executed across
 * all three VMs (`velo-vm`, `velo-vm2`, `velo-vm3`) against a local RFC 6120 mock TLS server.
 *
 * Proves both protocol correctness (incremental XML parsing across split TCP chunks, STARTTLS,
 * SASL PLAIN with UTF-8 password, resource bind, roster, presence, XEP-0199 ping, XML entity
 * escaping/unescaping, graceful disconnect) and clean UI-free reusability for CLI frontends.
 */
class XmppEngineTest {

    private val tlsContext by lazy { createLocalTlsContext() }

    private fun createLocalTlsContext(): SSLContext {
        val ksFile = File.createTempFile("velo-xmpp-test", ".p12").apply { delete() }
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

    private fun xmppSampleDir(): File {
        for (c in listOf("velo-android/samples/xmpp", "../velo-android/samples/xmpp")) {
            File(c).takeIf { it.isDirectory }?.let { return it.canonicalFile }
        }
        error("velo-android/samples/xmpp directory not found")
    }

    private fun compileRegistry() = NativeRegistry()
        .register(Terminal::class)
        .register("Socket", VeloSocket::class)

    private fun runRegistry(session: SocketSession) = NativeRegistry()
        .register(Terminal::class)
        .register("Socket", VeloSocket::class) { VeloSocket.create(session) }

    private fun compileWithXmppEngine(source: String): SerializedProgram {
        // Place the temp harness next to the engine files so `import "xmpp_store"` resolves identically to CLI/Android.
        val tmp = File.createTempFile("velo-xmpp-harness-", ".vel", xmppSampleDir())
        tmp.writeText(source)
        return try {
            VeloCompiler(compileRegistry()).compile(tmp.absolutePath) ?: fail("compilation failed")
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

    private fun readUntilContains(input: InputStream, marker: String, buf: StringBuilder): String {
        val tmp = ByteArray(4096)
        while (!buf.contains(marker)) {
            val n = input.read(tmp)
            if (n == -1) error("EOF while waiting for '$marker'; received so far:\n$buf")
            buf.append(String(tmp, 0, n, Charsets.UTF_8))
        }
        val snapshot = buf.toString()
        val idx = snapshot.indexOf(marker) + marker.length
        buf.delete(0, idx)
        return snapshot.substring(0, idx)
    }

    private fun sendChunked(out: OutputStream, xml: String, chunkSize: Int = 13) {
        val bytes = xml.toByteArray(Charsets.UTF_8)
        var off = 0
        while (off < bytes.size) {
            val len = minOf(chunkSize, bytes.size - off)
            out.write(bytes, off, len)
            out.flush()
            off += len
            Thread.sleep(2)
        }
    }

    @Test
    fun `full STARTTLS SASL PLAIN bind roster ping and UTF-8 chat flow across all VMs`() {
        val expectedAuthB64 = Base64.getEncoder().encodeToString("\u0000alice\u0000пароль!".toByteArray(Charsets.UTF_8))
        val outputs = mutableListOf<Pair<String, String>>()

        for (backend in backends) {
            val serverErr = AtomicReference<Throwable?>()
            val observedPingReply = AtomicReference<String?>()
            val observedSubReplies = AtomicReference<String?>()
            val observedOutgoingMsg = AtomicReference<String?>()

            ServerSocket(0).use { srv ->
                val serverThread = Thread {
                    try {
                        srv.accept().use { raw ->
                            raw.soTimeout = 5000
                            val plainBuf = StringBuilder()
                            val open1 = readUntilContains(raw.inputStream, ">", plainBuf)
                            // Skip <?xml ...?> if separate tag
                            val streamOpen1 = if (open1.startsWith("<?xml")) {
                                open1 + readUntilContains(raw.inputStream, ">", plainBuf)
                            } else open1
                            assertTrue(streamOpen1.contains("to='localhost'"), "expected to='localhost', got $streamOpen1")

                            // Advertise STARTTLS in awkward small TCP chunks to stress incremental XML parser.
                            sendChunked(
                                raw.outputStream,
                                "<?xml version='1.0'?><stream:stream from='localhost' id='s1' xmlns='jabber:client' xmlns:stream='http://etherx.jabber.org/streams' version='1.0'>" +
                                    "<stream:features><starttls xmlns='urn:ietf:params:xml:ns:xmpp-tls'><required/></starttls></stream:features>",
                            )

                            val starttls = readUntilContains(raw.inputStream, "/>", plainBuf)
                            assertTrue(starttls.contains("starttls"), "expected <starttls/>, got $starttls")

                            raw.outputStream.write("<proceed xmlns='urn:ietf:params:xml:ns:xmpp-tls'/>".toByteArray(Charsets.UTF_8))
                            raw.outputStream.flush()

                            // Upgrade server side to TLS.
                            val ssl = tlsContext.socketFactory.createSocket(raw, null, raw.port, true) as SSLSocket
                            ssl.useClientMode = false
                            ssl.soTimeout = 5000
                            ssl.startHandshake()

                            val tlsBuf = StringBuilder()
                            val tlsIn = ssl.inputStream
                            val tlsOut = ssl.outputStream

                            // Post-TLS stream open
                            val open2 = readUntilContains(tlsIn, ">", tlsBuf)
                            if (open2.startsWith("<?xml")) readUntilContains(tlsIn, ">", tlsBuf)

                            sendChunked(
                                tlsOut,
                                "<stream:stream from='localhost' id='s2' xmlns='jabber:client' xmlns:stream='http://etherx.jabber.org/streams' version='1.0'>" +
                                    "<stream:features><mechanisms xmlns='urn:ietf:params:xml:ns:xmpp-sasl'><mechanism>SCRAM-SHA-256</mechanism><mechanism>PLAIN</mechanism></mechanisms></stream:features>",
                            )

                            val authStanza = readUntilContains(tlsIn, "</auth>", tlsBuf)
                            assertTrue(authStanza.contains("mechanism='PLAIN'"), "expected PLAIN auth: $authStanza")
                            assertTrue(authStanza.contains(expectedAuthB64), "UTF-8 SASL PLAIN mismatch: $authStanza")

                            tlsOut.write("<success xmlns='urn:ietf:params:xml:ns:xmpp-sasl'/>".toByteArray(Charsets.UTF_8))
                            tlsOut.flush()

                            // Post-SASL stream open
                            val open3 = readUntilContains(tlsIn, ">", tlsBuf)
                            if (open3.startsWith("<?xml")) readUntilContains(tlsIn, ">", tlsBuf)

                            sendChunked(
                                tlsOut,
                                "<stream:stream from='localhost' id='s3' xmlns='jabber:client' xmlns:stream='http://etherx.jabber.org/streams' version='1.0'>" +
                                    "<stream:features><bind xmlns='urn:ietf:params:xml:ns:xmpp-bind'/><session xmlns='urn:ietf:params:xml:ns:xmpp-session'/></stream:features>",
                            )

                            val bindIq = readUntilContains(tlsIn, "</iq>", tlsBuf)
                            assertTrue(bindIq.contains("<resource>cli-test</resource>"), "expected resource bind: $bindIq")

                            sendChunked(
                                tlsOut,
                                "<iq type='result' id='bind_1'><bind xmlns='urn:ietf:params:xml:ns:xmpp-bind'><jid>alice@localhost/cli-test</jid></bind></iq>",
                            )

                            // Expect session IQ, roster IQ, and initial presence (in order).
                            val sessIq = readUntilContains(tlsIn, "</iq>", tlsBuf)
                            assertTrue(sessIq.contains("sess_1"), "expected session IQ: $sessIq")
                            val rosterIq = readUntilContains(tlsIn, "</iq>", tlsBuf)
                            assertTrue(rosterIq.contains("roster_1"), "expected roster IQ: $rosterIq")
                            val initPres = readUntilContains(tlsIn, "</presence>", tlsBuf)
                            assertTrue(initPres.contains("Velo XMPP"), "expected initial presence: $initPres")

                            // Send roster + presence + subscription requests + XEP-0199 ping + incoming UTF-8 message.
                            sendChunked(
                                tlsOut,
                                "<iq type='result' id='roster_1'><query xmlns='jabber:iq:roster'><item jid='bob@localhost' name='Bob' subscription='both'/><item jid='gone@localhost' name='Gone' subscription='both'/></query></iq>" +
                                    "<iq type='set' id='push_1'><query xmlns='jabber:iq:roster'><item jid='gone@localhost' subscription='remove'/></query></iq>" +
                                    "<presence from='bob@localhost/phone'><show>chat</show><status>Hi!</status></presence>" +
                                    "<presence from='carol@localhost' type='subscribe'/>" +
                                    "<presence from='spam@localhost' type='subscribe'/>" +
                                    "<iq type='get' id='ping_42' from='localhost'><ping xmlns='urn:xmpp:ping'/></iq>" +
                                    "<message type='chat' from='bob@localhost/phone'><body>Привет &amp; &lt;Velo&gt; &#x1F600;!</body></message>",
                            )

                            // Client must ack roster push, respond to subscription requests, auto-reply to ping, send chat reply, and disconnect.
                            val pushAck = readUntilContains(tlsIn, "/>", tlsBuf)
                            assertTrue(pushAck.contains("id='push_1'") && pushAck.contains("type='result'"), "expected roster push ack: $pushAck")
                            val sub1 = readUntilContains(tlsIn, "/>", tlsBuf)
                            val sub2 = readUntilContains(tlsIn, "/>", tlsBuf)
                            observedSubReplies.set(sub1 + "\n" + sub2)

                            val pingResp = readUntilContains(tlsIn, "/>", tlsBuf)
                            observedPingReply.set(pingResp)

                            val msgOut = readUntilContains(tlsIn, "</message>", tlsBuf)
                            observedOutgoingMsg.set(msgOut)

                            readUntilContains(tlsIn, "</stream:stream>", tlsBuf)
                            ssl.close()
                        }
                    } catch (t: Throwable) {
                        serverErr.set(t)
                    }
                }.apply { start() }

                val harness = """
                    import "xmpp_store"

                    Terminal term = new Terminal()
                    XmppStore store = new XmppStore()
                    ptr[XmppClient] clientRef = new ptr[XmppClient]

                    class TestListener() : XmppListener {
                        func onState(str state, str detail) void {
                            if (state == "Online" || state == "Disconnected") {
                                term.println("STATE:" + state + ":" + detail)
                            }
                        }
                        func onMessage(XmppMessage msg) void {
                            store.addMessage(msg)
                            term.println("MSG:" + msg.outgoing.str() + ":" + msg.peer + ":" + msg.body)
                            if (!msg.outgoing && clientRef != null) {
                                XmppClient c = *clientRef
                                c.sendMessage(msg.peer, "Echo <ok> & " + msg.body)
                                c.disconnect()
                            }
                        }
                        func onRoster(array[XmppContact] contacts) void {
                            store.mergeRoster(contacts)
                            term.println("ROSTER:" + store.contactCount().str() + ":" + store.displayName("bob@localhost"))
                        }
                        func onPresence(str jid, str show, str status) void {
                            store.updatePresence(jid, show, status)
                            term.println("PRES:" + jid + ":" + show + ":" + status)
                        }
                        func onSubscribeRequest(str jid) void {
                            store.addSubscriptionRequest(jid)
                            term.println("SUBREQ:" + jid + ":contacts=" + store.contactCount().str() + ":pending=" + store.pendingRequestCount().str())
                            if (clientRef != null) {
                                XmppClient c = *clientRef
                                if (jid == "carol@localhost") {
                                    c.approveSubscription(jid)
                                    store.removeSubscriptionRequest(jid)
                                } else {
                                    c.declineSubscription(jid)
                                    store.removeSubscriptionRequest(jid)
                                }
                            }
                        }
                        func onLog(str direction, str xml) void {
                            store.appendLog(direction, xml)
                            if (strIndexOf(xml, "<auth ") >= 0) {
                                term.println("AUTHLOG:" + xml)
                            }
                        }
                        func onError(str message) void {
                            term.println("ERR:" + message)
                        }
                    }

                    XmppClient client = new XmppClient(new TestListener())
                    clientRef = new ptr[XmppClient](client)
                    XmppConfig cfg = new XmppConfig("alice@localhost", "пароль!", "127.0.0.1", ${srv.localPort}, false, "cli-test")
                    client.connect(cfg)
                """.trimIndent()

                val program = compileWithXmppEngine(harness)
                val session = SocketSession(tlsContext.socketFactory)
                val out = try {
                    capture { backend.run(program, runRegistry(session)) }
                } finally {
                    session.closeAll()
                }
                serverThread.join(5000)
                serverErr.get()?.let { throw AssertionError("[${backend.name}] mock XMPP server failed", it) }
                assertTrue(
                    observedSubReplies.get()?.contains("type='subscribed' to='carol@localhost'") == true &&
                        observedSubReplies.get()?.contains("type='unsubscribed' to='spam@localhost'") == true,
                    "[${backend.name}] expected subscribed + unsubscribed replies, got ${observedSubReplies.get()}",
                )
                assertTrue(
                    observedPingReply.get()?.contains("id='ping_42'") == true &&
                        observedPingReply.get()?.contains("type='result'") == true,
                    "[${backend.name}] expected XEP-0199 ping result, got ${observedPingReply.get()}",
                )
                assertTrue(
                    observedOutgoingMsg.get()?.contains("Echo &lt;ok&gt; &amp; Привет &amp; &lt;Velo&gt; \uD83D\uDE00!") == true,
                    "[${backend.name}] expected XML-escaped reply, got ${observedOutgoingMsg.get()}",
                )
                outputs += backend.name to out
            }
        }

        val expected = listOf(
            "AUTHLOG:<auth xmlns='urn:ietf:params:xml:ns:xmpp-sasl' mechanism='PLAIN'>[redacted]</auth>",
            "STATE:Online:alice@localhost/cli-test",
            "ROSTER:2:Bob",
            "ROSTER:1:Bob",
            "PRES:bob@localhost:chat:Hi!",
            "SUBREQ:carol@localhost:contacts=1:pending=1",
            "SUBREQ:spam@localhost:contacts=1:pending=1",
            "MSG:false:bob@localhost:Привет & <Velo> \uD83D\uDE00!",
            "MSG:true:bob@localhost:Echo <ok> & Привет & <Velo> \uD83D\uDE00!",
            "STATE:Disconnected:Disconnected",
        ).joinToString("\n")

        for ((name, out) in outputs) {
            assertEquals(expected, out, "mismatch on $name")
        }
    }

    @Test
    fun `unsupported SASL mechanism reports clear error and disconnects cleanly`() {
        ServerSocket(0).use { srv ->
            val serverThread = Thread {
                runCatching {
                    srv.accept().use { raw ->
                        val buf = StringBuilder()
                        val open = readUntilContains(raw.inputStream, ">", buf)
                        if (open.startsWith("<?xml")) readUntilContains(raw.inputStream, ">", buf)
                        raw.outputStream.write(
                            ("<stream:stream from='localhost' id='s1' xmlns='jabber:client' xmlns:stream='http://etherx.jabber.org/streams' version='1.0'>" +
                                "<stream:features><mechanisms xmlns='urn:ietf:params:xml:ns:xmpp-sasl'><mechanism>SCRAM-SHA-256</mechanism></mechanisms></stream:features>")
                                .toByteArray(Charsets.UTF_8),
                        )
                        raw.outputStream.flush()
                        readUntilContains(raw.inputStream, "</stream:stream>", buf)
                    }
                }
            }.apply { start() }

            val harness = """
                import "xmpp_client"

                Terminal term = new Terminal()

                class ErrListener() : XmppListener {
                    func onState(str state, str detail) void {
                        if (state == "Disconnected") { term.println("STATE:" + state) }
                    }
                    func onMessage(XmppMessage msg) void { }
                    func onRoster(array[XmppContact] contacts) void { }
                    func onPresence(str jid, str show, str status) void { }
                    func onSubscribeRequest(str jid) void { }
                    func onLog(str direction, str xml) void { }
                    func onError(str message) void { term.println("ERR:" + message) }
                }

                XmppClient client = new XmppClient(new ErrListener())
                client.connect(new XmppConfig("alice@localhost", "secret", "127.0.0.1", ${srv.localPort}, false, "cli"))
            """.trimIndent()

            val program = compileWithXmppEngine(harness)
            val session = SocketSession()
            val out = try {
                capture { vm3.VeloRuntime(runRegistry(session)).run(program) }
            } finally {
                session.closeAll()
                serverThread.join(5000)
            }
            assertEquals(
                "ERR:Server requires unsupported SASL mechanism (offered: SCRAM-SHA-256)\nSTATE:Disconnected",
                out,
            )
        }
    }
}
