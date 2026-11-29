package vm3

import core.Op

/**
 * Platform-neutral boundary between the portable VM core and the host
 * runtime (JVM/Android, Web/JS, iOS/Swift, C).
 *
 * The interpreter and scheduler never touch JVM reflection, `MethodHandle`,
 * or host classes directly — porting Velo to another platform only requires
 * implementing this small interface and a `Dispatcher` / `EventLoop`.
 */
internal interface HostBridge {
    /** Parameter count per linked native pool slot, used by bytecode verification. */
    val nativeParamCounts: IntArray

    /**
     * Invoke a pre-linked native pool entry (`Op.NativeCall`). Pops arguments
     * (and receiver for methods) from [fiber]'s stack and pushes the converted
     * return value (if non-void).
     */
    fun callNative(op: Op.NativeCall, fiber: Fiber)

    /**
     * Dynamic interface dispatch (`Op.InterfaceCall`) onto a [NativeHandle]:
     * pops arguments from [fiber]'s stack, resolves [op.method] on the host
     * object, invokes it, and pushes any non-void result.
     */
    fun callNativeByName(handle: NativeHandle, op: Op.InterfaceCall, fiber: Fiber)
}
