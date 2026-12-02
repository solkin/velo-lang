package core

import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket as JSocket
import java.net.SocketTimeoutException
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Pure-JVM TCP / TLS socket native shared by CLI and Android hosts (registered
 * under `"Socket"`).
 *
 * Supports two mutually exclusive receive modes per connection:
 *  - **Synchronous** (default): [read], [readLine], [readBytes] (all share one
 *    [SocketInputBuffer] so mixing text headers and binary bodies never loses bytes).
 *  - **Callback push**: [onData] (UTF-8 decoded text chunks) or [onBytes]
 *    (raw byte chunks), paired with optional [onClose] and [onError].
 *
 * TLS is supported both upfront ([connectTls]) and by upgrading an existing
 * plain TCP connection ([startTls]). Hostname verification (`HTTPS`) and SNI
 * (for DNS hostnames) are always enabled.
 */
class VeloSocket {

    private enum class ReadMode { SYNC, TEXT, BYTES }

    private val stateLock = Any()
    private val writeLock = Any()
    private val activeWrites = AtomicInteger(0)

    @Volatile
    private var session: SocketSession? = null

    private var socket: JSocket? = null
    private var rawTransport: JSocket? = null
    private var pendingSocket: JSocket? = null
    private var server: ServerSocket? = null
    private var syncInput: SocketInputBuffer? = null
    private var pushHandoff: HandoffInputStream? = null
    private var connectHost: String = ""
    private var timeoutMs: Int = 0

    private var mode: ReadMode = ReadMode.SYNC
    private var closed: Boolean = false
    private var shutdown: Boolean = false
    private var inCallback: Boolean = false
    private var readerThread: Thread? = null

    private val textSlot = CallbackSlot()
    private val bytesSlot = CallbackSlot()
    private val closeSlot = CallbackSlot()
    private val errorSlot = CallbackSlot()

    fun connect(host: String, port: Int) {
        val (timeout, raw) = prepareConnect()
        try {
            connectTcpSocket(raw, host, port, timeout)
            finishConnect(raw, raw, host)
        } catch (t: Throwable) {
            abortConnect(raw)
            throw t
        }
    }

    fun connectTls(host: String, port: Int) {
        val (timeout, raw) = prepareConnect()
        try {
            connectTcpSocket(raw, host, port, timeout)
            val ssl = upgradeSocketToTls(raw, host, timeout, sslFactory())
            finishConnect(ssl, raw, host)
        } catch (t: Throwable) {
            abortConnect(raw)
            throw t
        }
    }

    fun startTls(serverName: String) {
        val raw: JSocket
        val targetHost: String
        val timeout: Int
        synchronized(stateLock) {
            if (closed || shutdown) throw IllegalStateException("Socket is closed")
            raw = socket ?: throw IllegalStateException("Socket is not connected")
            if (raw is SSLSocket) throw IllegalStateException("Socket is already using TLS")
            if (readerThread != null && !inCallback) {
                throw IllegalStateException("startTls() in callback mode must be called from inside onData/onBytes")
            }
            targetHost = serverName.ifBlank { connectHost }
            if (targetHost.isBlank()) {
                throw IllegalArgumentException("serverName is required for startTls()")
            }
            timeout = timeoutMs
        }

        synchronized(writeLock) {
            val ssl = try {
                upgradeSocketToTls(raw, targetHost, timeout, sslFactory())
            } catch (t: Throwable) {
                val shouldUntrack: Boolean
                synchronized(stateLock) {
                    // Only clear socket state if this socket still owns `raw`; a concurrent
                    // close() + reconnect() may already have installed a brand-new connection.
                    if (socket === raw) {
                        closed = true
                        socket = null
                        rawTransport = null
                        syncInput = null
                        pushHandoff = null
                        shouldUntrack = readerThread == null
                    } else {
                        shouldUntrack = false
                    }
                }
                runCatching { raw.close() }
                if (shouldUntrack) session?.untrack(this)
                throw t
            }
            val aborted = synchronized(stateLock) {
                if (closed || shutdown || socket !== raw) {
                    true
                } else {
                    socket = ssl
                    rawTransport = raw
                    syncInput = null
                    pushHandoff = null
                    false
                }
            }
            if (aborted) {
                runCatching { raw.close() }
                throw IOException("Socket closed during TLS handshake")
            }
        }
    }

    fun bind(port: Int) {
        val timeout: Int
        synchronized(stateLock) {
            if (shutdown) throw IllegalStateException("Socket is closed")
            if (socket != null || pendingSocket != null || server != null) {
                throw IllegalStateException("Socket is already open")
            }
            if (readerThread != null) {
                throw IllegalStateException("Socket callback reader is still shutting down")
            }
            if (mode != ReadMode.SYNC) {
                throw IllegalStateException("Cannot bind a socket that has onData/onBytes callbacks registered")
            }
            closed = false
            timeout = timeoutMs
        }
        val srv = ServerSocket(port)
        if (timeout > 0) srv.soTimeout = timeout
        val tracked = session?.track(this) ?: true
        val aborted = synchronized(stateLock) {
            if (!tracked || closed || shutdown || socket != null || pendingSocket != null || server != null) {
                true
            } else {
                server = srv
                false
            }
        }
        if (aborted) {
            runCatching { srv.close() }
            if (tracked && synchronized(stateLock) { socket == null && pendingSocket == null && server == null && readerThread == null }) {
                session?.untrack(this)
            }
            throw IOException("Socket closed")
        }
    }

    fun accept(): VeloSocket {
        val srv = synchronized(stateLock) {
            server ?: throw IllegalStateException("Socket is not bound")
        }
        val accepted = srv.accept()
        val child = session?.let { create(it) } ?: VeloSocket()
        child.attachAccepted(accepted)
        return child
    }

    fun onData(cb: VeloFunction) {
        synchronized(stateLock) {
            requirePushEligible("onData")
            if (mode == ReadMode.BYTES) {
                throw IllegalStateException("Socket is already in binary callback mode (onBytes)")
            }
            mode = ReadMode.TEXT
            val running = readerThread != null
            textSlot.set(cb, retainNow = running)
            if (socket != null && !running) {
                startReaderLocked()
            }
        }
    }

    fun onBytes(cb: VeloFunction) {
        synchronized(stateLock) {
            requirePushEligible("onBytes")
            if (mode == ReadMode.TEXT) {
                throw IllegalStateException("Socket is already in text callback mode (onData)")
            }
            mode = ReadMode.BYTES
            val running = readerThread != null
            bytesSlot.set(cb, retainNow = running)
            if (socket != null && !running) {
                startReaderLocked()
            }
        }
    }

    fun onClose(cb: VeloFunction) {
        synchronized(stateLock) {
            requirePushEligible("onClose")
            closeSlot.set(cb, retainNow = readerThread != null)
        }
    }

    fun onError(cb: VeloFunction) {
        synchronized(stateLock) {
            requirePushEligible("onError")
            errorSlot.set(cb, retainNow = readerThread != null)
        }
    }

    fun write(data: String) {
        writeBytes(data.toByteArray(Charsets.UTF_8))
    }

    fun writeLine(data: String) {
        writeBytes((data + "\n").toByteArray(Charsets.UTF_8))
    }

    fun writeBytes(data: ByteArray) {
        activeWrites.incrementAndGet()
        try {
            synchronized(writeLock) {
                val s = synchronized(stateLock) { socket }
                    ?: throw IllegalStateException("Socket is not connected")
                if (data.isNotEmpty()) {
                    s.outputStream.write(data)
                }
                s.outputStream.flush()
            }
        } finally {
            activeWrites.decrementAndGet()
        }
    }

    fun readLine(): String = requireSyncInput().readLine()

    fun read(size: Int): String = requireSyncInput().readChars(size)

    fun readBytes(size: Int): ByteArray = requireSyncInput().readBytes(size)

    fun available(): Int {
        val (sync, handoff, s) = synchronized(stateLock) {
            Triple(syncInput, pushHandoff, socket)
        }
        if (sync != null) return sync.available()
        if (handoff != null) return handoff.available()
        return s?.let { runCatching { it.inputStream.available() }.getOrDefault(0) } ?: 0
    }

    fun connected(): Boolean = synchronized(stateLock) {
        val s = socket ?: return false
        !closed && s.isConnected && !s.isClosed
    }

    fun close() {
        closeInternal(fromSession = false)
    }

    fun remoteAddress(): String {
        val s = synchronized(stateLock) { socket } ?: return ""
        return s.inetAddress?.hostAddress ?: ""
    }

    fun remotePort(): Int {
        val s = synchronized(stateLock) { socket } ?: return 0
        return s.port
    }

    fun localPort(): Int = synchronized(stateLock) {
        server?.localPort ?: socket?.localPort ?: 0
    }

    fun setTimeout(millis: Int) {
        val clamped = millis.coerceAtLeast(0)
        synchronized(stateLock) {
            timeoutMs = clamped
            socket?.soTimeout = clamped
            server?.soTimeout = clamped
        }
    }

    // ---- Internal lifecycle & helpers ----

    @JvmSynthetic
    internal fun shutdownFromSession() {
        closeInternal(fromSession = true)
    }

    private fun sslFactory(): SSLSocketFactory =
        session?.sslSocketFactory ?: (SSLSocketFactory.getDefault() as SSLSocketFactory)

    private fun requirePushEligible(method: String) {
        if (shutdown) throw IllegalStateException("Socket is closed")
        if (closed && readerThread != null) throw IllegalStateException("Socket is closed")
        if (server != null) {
            throw IllegalStateException("Cannot register $method on a listening server socket")
        }
    }

    /**
     * On OpenJDK, `SSLSocketImpl.close()` waits on its internal `recordLock` when another
     * thread is blocked inside `ssl.outputStream.write()`. When [forceAbort] is set or a
     * write is in flight, close the underlying plain TCP socket directly so the OS fd closes
     * immediately; otherwise close [active] for a graceful TLS `close_notify`.
     */
    private fun closeTransport(active: JSocket?, underlying: JSocket?, forceAbort: Boolean) {
        if ((forceAbort || activeWrites.get() > 0) && underlying != null) {
            runCatching { underlying.close() }
        } else {
            runCatching { active?.close() }
            if (underlying !== active) runCatching { underlying?.close() }
        }
    }

    private fun closeInternal(fromSession: Boolean) {
        val activeSocket: JSocket?
        val underlying: JSocket?
        val rawPending: JSocket?
        val rawServer: ServerSocket?
        val threadToInterrupt: Thread?
        val hadReader: Boolean
        synchronized(stateLock) {
            if (fromSession) shutdown = true
            closed = true
            hadReader = readerThread != null
            activeSocket = socket
            underlying = rawTransport
            rawPending = pendingSocket
            rawServer = server
            socket = null
            rawTransport = null
            pendingSocket = null
            server = null
            syncInput = null
            pushHandoff = null
            // On session shutdown always interrupt (unblocks read(), callback .get(), and terminal callbacks).
            // On user close() inside a callback, let the callback finish cleanly so the loop
            // sees `closed == true` and runs onClose() without spurious InterruptedException.
            threadToInterrupt = if (fromSession || !inCallback) readerThread else null
            if (!hadReader) {
                releaseAllCallbacksLocked()
            }
        }
        closeTransport(activeSocket, underlying, forceAbort = fromSession)
        runCatching { rawPending?.close() }
        runCatching { rawServer?.close() }
        threadToInterrupt?.interrupt()
        if (!hadReader) {
            session?.untrack(this)
        }
    }

    private fun prepareConnect(): Pair<Int, JSocket> {
        val raw = JSocket()
        val timeout = try {
            synchronized(stateLock) {
                if (shutdown) throw IllegalStateException("Socket is closed")
                if (socket != null || pendingSocket != null || server != null) {
                    throw IllegalStateException("Socket is already open")
                }
                if (readerThread != null) {
                    throw IllegalStateException("Socket callback reader is still shutting down")
                }
                closed = false
                syncInput = null
                pushHandoff = null
                connectHost = ""
                pendingSocket = raw
                timeoutMs
            }
        } catch (t: Throwable) {
            runCatching { raw.close() }
            throw t
        }
        val tracked = session?.track(this) ?: true
        if (!tracked) {
            abortConnect(raw)
            throw IllegalStateException("Socket is closed")
        }
        return timeout to raw
    }

    private fun abortConnect(raw: JSocket) {
        val owned = synchronized(stateLock) {
            if (pendingSocket === raw) {
                pendingSocket = null
                true
            } else {
                false
            }
        }
        runCatching { raw.close() }
        if (owned) session?.untrack(this)
    }

    private fun finishConnect(active: JSocket, underlying: JSocket, host: String) {
        val aborted = synchronized(stateLock) {
            if (closed || shutdown || pendingSocket !== underlying) {
                true
            } else {
                pendingSocket = null
                socket = active
                rawTransport = underlying
                connectHost = host
                syncInput = null
                pushHandoff = null
                if (mode != ReadMode.SYNC && readerThread == null) {
                    startReaderLocked()
                }
                false
            }
        }
        if (aborted) {
            runCatching { underlying.close() }
            throw IOException("Socket closed")
        }
    }

    private fun attachAccepted(s: JSocket) {
        val tracked = session?.track(this) ?: true
        val aborted = synchronized(stateLock) {
            if (!tracked || closed || shutdown) {
                true
            } else {
                socket = s
                rawTransport = s
                syncInput = null
                pushHandoff = null
                false
            }
        }
        if (aborted) {
            runCatching { s.close() }
            throw IOException("Socket closed")
        }
    }

    private fun requireSyncInput(): SocketInputBuffer = synchronized(stateLock) {
        if (mode != ReadMode.SYNC) {
            throw IllegalStateException("Cannot call synchronous read while onData/onBytes callback is active")
        }
        val s = socket ?: throw IllegalStateException("Socket is not connected")
        syncInput ?: SocketInputBuffer(s.inputStream).also { syncInput = it }
    }

    private fun startReaderLocked() {
        textSlot.ensureRetained()
        bytesSlot.ensureRetained()
        closeSlot.ensureRetained()
        errorSlot.ensureRetained()
        val t = Thread(::readerLoop, "velo-socket-${threadSeq.incrementAndGet()}").apply {
            isDaemon = true
        }
        readerThread = t
        try {
            t.start()
        } catch (e: Throwable) {
            readerThread = null
            releaseAllCallbacksLocked()
            throw e
        }
    }

    private fun readerLoop() {
        val activeMode = synchronized(stateLock) { mode }
        val byteBuf = if (activeMode == ReadMode.BYTES) ByteArray(READ_BUFFER_SIZE) else null
        val charBuf = if (activeMode == ReadMode.TEXT) CharArray(READ_BUFFER_SIZE) else null
        var trackedSocket: JSocket? = null
        var byteStream: InputStream? = null
        var textReader: InputStreamReader? = null
        var errorMsg: String? = null
        var callbackFailure: Throwable? = null

        try {
            while (true) {
                val (s, handoff) = synchronized(stateLock) {
                    val cur = if (closed || shutdown) null else socket
                    if (cur == null) {
                        null to null
                    } else if (cur !== trackedSocket) {
                        // Detach any prior sync buffer once into a lock-free HandoffInputStream
                        // so available() never blocks while the reader is waiting on read().
                        val detached = syncInput?.detachForPush()
                        syncInput = null
                        pushHandoff = detached
                        cur to detached
                    } else {
                        cur to null
                    }
                }
                if (s == null) break

                if (s !== trackedSocket) {
                    trackedSocket = s
                    val stream = handoff ?: s.inputStream
                    if (activeMode == ReadMode.TEXT) {
                        textReader = InputStreamReader(stream, Charsets.UTF_8)
                    } else {
                        byteStream = stream
                    }
                }

                try {
                    if (activeMode == ReadMode.TEXT) {
                        val n = textReader!!.read(charBuf!!, 0, charBuf.size)
                        if (n == -1) break
                        if (n == 0) continue
                        deliverData(String(charBuf, 0, n), isBytes = false)
                    } else {
                        val n = byteStream!!.read(byteBuf!!, 0, byteBuf.size)
                        if (n == -1) break
                        if (n == 0) continue
                        deliverData(byteBuf.copyOf(n), isBytes = true)
                    }
                } catch (_: SocketTimeoutException) {
                    // setTimeout() applies to connect() and sync reads; idle timeouts do not drop push listeners.
                    continue
                }
            }
        } catch (_: InterruptedException) {
            // Interrupted by session shutdown.
        } catch (e: IOException) {
            val intentional = synchronized(stateLock) { closed || shutdown }
            if (!intentional) {
                errorMsg = e.message ?: e::class.simpleName ?: "Socket I/O error"
            }
        } catch (e: ExecutionException) {
            val intentional = synchronized(stateLock) { shutdown }
            if (!intentional) {
                val cause = e.cause ?: e
                callbackFailure = cause
                errorMsg = cause.message ?: cause::class.simpleName ?: "Socket callback error"
            }
        } catch (t: Throwable) {
            val intentional = synchronized(stateLock) { closed || shutdown }
            if (!intentional) {
                callbackFailure = t
                errorMsg = t.message ?: t::class.simpleName ?: "Socket error"
            }
        } finally {
            try {
                val activeToClose: JSocket?
                val underlyingToClose: JSocket?
                val errCb: VeloFunction?
                val closeCb: VeloFunction?
                synchronized(stateLock) {
                    closed = true
                    // Keep readerThread set and inCallback=true while terminal callbacks run so
                    // session.closeAll() can interrupt a stalled onClose/onError .get(), while a
                    // redundant user close() inside onClose/onError remains a clean no-op.
                    inCallback = true
                    errCb = if (errorMsg != null) errorSlot.fn else null
                    closeCb = closeSlot.fn
                    activeToClose = socket
                    underlyingToClose = rawTransport
                    socket = null
                    rawTransport = null
                    syncInput = null
                    pushHandoff = null
                }

                closeTransport(activeToClose, underlyingToClose, forceAbort = synchronized(stateLock) { shutdown })

                if (errorMsg != null) {
                    if (errCb != null) {
                        dispatchTerminalCallback(errCb, errorMsg)
                    } else if (callbackFailure != null && !synchronized(stateLock) { shutdown }) {
                        System.err.println("Unhandled socket callback error: ${callbackFailure.message ?: callbackFailure}")
                    }
                }
                if (closeCb != null) {
                    dispatchTerminalCallback(closeCb)
                }
            } finally {
                synchronized(stateLock) {
                    inCallback = false
                    readerThread = null
                    releaseAllCallbacksLocked()
                }
                session?.untrack(this)
            }
        }
    }

    private fun deliverData(payload: Any, isBytes: Boolean) {
        val future = synchronized(stateLock) {
            if (closed || shutdown) return
            val cb = (if (isBytes) bytesSlot.fn else textSlot.fn) ?: return
            inCallback = true
            try {
                cb.call(payload)
            } catch (t: Throwable) {
                inCallback = false
                throw t
            }
        }
        try {
            future.get()
        } finally {
            synchronized(stateLock) { inCallback = false }
        }
    }

    /**
     * Atomically check [shutdown] and enqueue the terminal callback via [VeloFunction.post]
     * under [stateLock] so no `onError`/`onClose` can be dispatched after
     * [SocketSession.closeAll] returns, while unhandled exceptions inside the callback
     * propagate as program-fatal errors (matching standard event-callback semantics).
     */
    private fun dispatchTerminalCallback(cb: VeloFunction, vararg args: Any?) {
        try {
            synchronized(stateLock) {
                if (shutdown) return
                cb.post(*args)
            }
        } catch (t: Throwable) {
            System.err.println("Unhandled socket terminal callback error: ${t.message ?: t}")
        }
    }

    private fun releaseAllCallbacksLocked() {
        textSlot.release()
        bytesSlot.release()
        closeSlot.release()
        errorSlot.release()
    }

    companion object {
        private const val READ_BUFFER_SIZE = 8192
        private val threadSeq = AtomicInteger(0)

        fun create(session: SocketSession): VeloSocket = VeloSocket().apply { this.session = session }
    }
}
