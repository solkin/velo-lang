package vm3

import core.DataClassInfo

/**
 * Outcome of one [Interpreter.run] turn on a [Fiber].
 * Avoids throwing exceptions for cooperative `await` suspension.
 */
internal const val STEP_COMPLETED = 0
internal const val STEP_SUSPENDED = 1
internal const val STEP_HALTED = 2

/**
 * One in-flight unit of execution (main program, actor message, or callback).
 *
 * All execution state is reified as flat arrays — zero `Activation` objects
 * are allocated per call, and non-escaping frames recycle their [Scope]s
 * through [scopePool]. Because the entire call stack lives on the heap as
 * plain arrays, a fiber suspends on an `await` in O(1) without unwinding the
 * host stack (portable to Web/JS, iOS/Swift, C/WASM, and JVM/ART).
 */
internal class Fiber(
    @JvmField val engine: VmEngine,
    @JvmField val owner: TaskOwner,
    @JvmField val canSuspend: Boolean = owner.suspends,
    @JvmField val onSettled: ((Any?, Throwable?) -> Unit)? = null,
) {
    @JvmField val stack = ValueStack(64)

    // Flat call stack (parallel arrays indexed 0 until callDepth).
    @JvmField var callSpec: Array<FrameSpec?> = arrayOfNulls(INITIAL_CALLS)
    @JvmField var callScope: Array<Scope?> = arrayOfNulls(INITIAL_CALLS)
    @JvmField var callOpBase: IntArray = IntArray(INITIAL_CALLS)
    @JvmField var callRetBase: IntArray = IntArray(INITIAL_CALLS)
    @JvmField var callPc: IntArray = IntArray(INITIAL_CALLS)
    @JvmField var callHandlers: Array<ArrayDeque<Handler>?> = arrayOfNulls(INITIAL_CALLS)
    @JvmField var callDepth: Int = 0

    /** Future this fiber is parked on when [Interpreter.run] returns [STEP_SUSPENDED]. */
    @JvmField var parkedFuture: VFuture? = null

    /** Per-fiber pool of reusable [Scope]s for non-escaping activations. */
    private val scopePool = ArrayList<Scope>(16)

    /** Seed the fiber's entry frame with optional arguments already boxed. */
    fun seed(spec: FrameSpec, parent: Scope?, args: List<Any?> = emptyList()) {
        val opBase = stack.sp
        for (a in args) stack.pushBoxed(a)
        pushCall(spec, parent, opBase = opBase, retBase = opBase)
    }

    /** Push a new call activation onto the flat call stack. */
    fun pushCall(spec: FrameSpec, parent: Scope?, opBase: Int, retBase: Int) {
        val d = callDepth
        if (d == callSpec.size) growCalls()
        val scope = if (spec.needsScope) {
            acquireScope(spec.base, spec.slotCount, parent, spec.escapes)
        } else {
            parent
        }
        callSpec[d] = spec
        callScope[d] = scope
        callOpBase[d] = opBase
        callRetBase[d] = retBase
        callPc[d] = 0
        callHandlers[d] = null
        callDepth = d + 1
    }

    /**
     * Pop the top activation, forwarding its top operand (if any) to the
     * caller and rewinding the value stack to `retBase`.
     */
    fun popCall() {
        val d = callDepth - 1
        val spec = callSpec[d]!!
        val scope = callScope[d]
        val opBase = callOpBase[d]
        val retBase = callRetBase[d]
        val s = stack

        val hasVal = s.sp > opBase
        var rTag: Byte = TAG_UNINIT
        var rPrim = 0L
        var rRef: Any? = null
        if (hasVal) {
            val top = s.sp - 1
            rTag = s.tags[top]
            rPrim = s.prims[top]
            rRef = if (rTag == TAG_REF) s.refs[top] else null
        }

        s.rewind(retBase)
        if (hasVal) s.pushSlot(rTag, rPrim, rRef)

        if (spec.needsScope && !spec.escapes && scope != null) {
            recycleScope(scope)
        }
        callSpec[d] = null
        callScope[d] = null
        callHandlers[d] = null
        callDepth = d
    }

    fun acquireScope(base: Int, slotCount: Int, parent: Scope?, escapes: Boolean): Scope {
        if (!escapes && scopePool.isNotEmpty()) {
            val s = scopePool.removeAt(scopePool.size - 1)
            s.rebind(base, slotCount, parent)
            return s
        }
        return Scope(base, slotCount, parent)
    }

    fun recycleScope(scope: Scope) {
        scope.parent = null
        scopePool.add(scope)
    }

    /** Extract the final return value once [callDepth] hits 0. */
    fun takeResult(): Any? = if (stack.sp == 0) null else stack.popBoxed()

    /**
     * Route a raised failure to the nearest active `try` handler on this
     * fiber. Leaves the call stack untouched and returns `false` when no
     * handler exists.
     */
    fun unwindToHandler(ex: Throwable): Boolean {
        var hasHandler = false
        for (i in callDepth - 1 downTo 0) {
            if (callHandlers[i]?.isNotEmpty() == true) {
                hasHandler = true
                break
            }
        }
        if (!hasHandler) return false

        val error = buildErrorValue(ex)
        while (callDepth > 0) {
            val d = callDepth - 1
            val handlers = callHandlers[d]
            if (handlers != null && handlers.isNotEmpty()) {
                val h = handlers.removeLast()
                callScope[d] = h.savedScope
                stack.rewind(h.savedSp)
                stack.pushBoxed(error)
                callPc[d] = h.catchPc
                return true
            }
            val spec = callSpec[d]!!
            val scope = callScope[d]
            if (spec.needsScope && !spec.escapes && scope != null) {
                recycleScope(scope)
            }
            callSpec[d] = null
            callScope[d] = null
            callHandlers[d] = null
            callDepth = d
        }
        return false
    }

    private fun buildErrorValue(ex: Throwable): Any? {
        if (ex is VeloThrow) return ex.error
        val frameNum = engine.program.errorClassFrameNum
            ?: throw IllegalStateException("cannot build an Error: std/error is not in the program", ex)
        val fields = listOf<Any?>(errorKind(ex), ex.message ?: ex.toString())
        return engine.invokeSync(engine.program.frames.getValue(frameNum), null, fields, owner)
    }

    private fun errorKind(ex: Throwable): String = when {
        ex is ArithmeticException -> "arithmetic"
        ex is IndexOutOfBoundsException -> "bounds"
        ex is NullPointerException -> "null"
        ex.message?.startsWith("Native call ") == true -> "native"
        ex is VeloError && ex.message?.startsWith("actor '") == true -> "actor"
        else -> "generic"
    }

    fun errorText(err: Any?): String? {
        if (err !is Scope || err.classFrame < 0) return null
        val info: DataClassInfo = engine.program.dataClasses[err.classFrame] ?: return null
        return try {
            "${err.getBoxed(info.fields[0].index)}: ${err.getBoxed(info.fields[1].index)}"
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Structured transfer across an actor boundary: arrays are deep-copied,
     * functions become owner-pinned [CallbackValue]s, `data class` instances
     * are re-materialised by value, and primitives / native handles / regular
     * instances pass through.
     */
    fun transfer(value: Any?): Any? = when (value) {
        Uninitialized -> throw VeloError("Uninitialized value cannot cross an actor boundary")
        is FuncValue -> CallbackValue(value)
        is VArray -> when (value.kind) {
            TAG_UNINIT -> VArray(value.size)
            TAG_REF -> VArray(value.size).also { copy ->
                copy.specialize(TAG_REF)
                @Suppress("UNCHECKED_CAST")
                val src = value.backing as Array<Any?>
                @Suppress("UNCHECKED_CAST")
                val dst = copy.backing as Array<Any?>
                for (i in 0 until value.size) {
                    val elem = src[i]
                    if (elem != null) dst[i] = transfer(elem)
                }
            }
            else -> value.cloneShallowPrimitives()
        }
        is Scope -> {
            val info = if (value.classFrame >= 0) engine.program.dataClasses[value.classFrame] else null
            if (info != null) {
                val args = ArrayList<Any?>(info.fields.size)
                for (f in info.fields) args.add(transfer(value.getBoxed(f.index)))
                engine.invokeSync(engine.program.frames.getValue(info.frameNum), null, args, owner)
            } else {
                value
            }
        }
        else -> value
    }

    private fun growCalls() {
        val n = callSpec.size shl 1
        callSpec = callSpec.copyOf(n)
        callScope = callScope.copyOf(n)
        callOpBase = callOpBase.copyOf(n)
        callRetBase = callRetBase.copyOf(n)
        callPc = callPc.copyOf(n)
        callHandlers = callHandlers.copyOf(n)
    }

    companion object {
        private const val INITIAL_CALLS = 16
    }
}
