package core

import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocketFactory

/**
 * Per-run tracker for every open [VeloSocket] (including client sockets returned
 * by [VeloSocket.accept]).
 *
 * Hosts inject a fresh session through `NativeRegistry.register("Socket", VeloSocket::class) { VeloSocket.create(session) }`
 * and call [closeAll] on run stop / teardown so blocked I/O and callback reader
 * threads unwind cleanly instead of leaking across runs.
 */
class SocketSession(
    @JvmSynthetic internal val sslSocketFactory: SSLSocketFactory =
        SSLSocketFactory.getDefault() as SSLSocketFactory,
) {
    private val active = Collections.synchronizedSet(HashSet<VeloSocket>())
    private val shutdownFlag = AtomicBoolean(false)

    @JvmSynthetic
    internal fun track(socket: VeloSocket): Boolean = synchronized(active) {
        if (shutdownFlag.get()) return false
        active.add(socket)
        true
    }

    @JvmSynthetic
    internal fun untrack(socket: VeloSocket) {
        active.remove(socket)
    }

    /** Shut down every tracked socket, interrupting callback readers without firing guest handlers. */
    fun closeAll() {
        shutdownFlag.set(true)
        val snapshot = synchronized(active) { active.toList().also { active.clear() } }
        for (sock in snapshot) {
            sock.shutdownFromSession()
        }
    }
}
