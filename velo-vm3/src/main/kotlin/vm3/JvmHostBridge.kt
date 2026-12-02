package vm3

import core.BoundNative
import core.NativeLinker
import core.NativeRegistry
import core.Op
import core.SerializedProgram
import core.VeloFunction
import core.VmType
import java.lang.reflect.Array as JArray
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JVM / Android implementation of [HostBridge].
 *
 * Links the program's native pool against [NativeRegistry] via `MethodHandle`,
 * marshals primitives, arrays, `data class` values, and wraps Velo functions
 * as [VeloFunction] / Kotlin `Function0..4` callbacks. All JVM-specific
 * reflection and interop is isolated to this single file.
 */
internal class JvmHostBridge(
    program: SerializedProgram,
    private val registry: NativeRegistry,
) : HostBridge {

    private val natives: Array<BoundNative> = NativeLinker.link(program.natives, registry)

    override val nativeParamCounts: IntArray = IntArray(natives.size) { natives[it].jvmParams.size }

    lateinit var engine: VmEngine

    // Reusable per-thread buffers to keep hot native calls low-allocation.
    private val convertedBuf = ThreadLocal.withInitial { ArrayList<Any?>(8) }
    private val invokeBuf = ThreadLocal.withInitial { ArrayList<Any?>(8) }

    override fun callNative(op: Op.NativeCall, fiber: Fiber) {
        val bound = natives[op.poolIndex]
        val s = fiber.stack
        val converted = convertedBuf.get(); converted.clear()
        val invoke = invokeBuf.get(); invoke.clear()
        for (i in op.args.indices) {
            converted.add(toHost(s.popBoxed(), op.args[i], bound.jvmParams[i]))
        }
        if (!bound.isConstructor) {
            val receiver = s.popBoxed() as? NativeHandle ?: throw VeloError("Native receiver is missing")
            invoke.add(receiver.value)
        }
        invoke.addAll(converted)
        val result = try {
            bound.handle.invokeWithArguments(invoke)
        } catch (t: Throwable) {
            throw VeloError("Native call ${bound.ref} failed: ${t.message ?: t}", t)
        }
        if (bound.isConstructor) {
            s.pushRef(NativeHandle(result, bound.ref.className))
        } else if (bound.ref.returns !is VmType.Void) {
            s.pushBoxed(fromHost(result, bound.ref.returns, fiber.owner))
        }
    }

    override fun callNativeByName(handle: NativeHandle, op: Op.InterfaceCall, fiber: Fiber) {
        val descriptor = registry.descriptor(handle.veloName)
            ?: throw VeloError("Native class '${handle.veloName}' is not registered")
        val method = descriptor.methods[op.method]
            ?: throw VeloError("Native class '${handle.veloName}' has no method '${op.method}'")
        val s = fiber.stack
        val args = ArrayList<Any?>(op.args + 1)
        args.add(handle.value)
        for (i in 0 until op.args) {
            args.add(toHost(s.popBoxed(), method.params[i], method.jvmParams[i]))
        }
        // Drop the receiver handle sitting beneath the arguments.
        s.drop()
        val result = try {
            method.handle.invokeWithArguments(args)
        } catch (t: Throwable) {
            throw VeloError("Native call ${handle.veloName}.${op.method} failed: ${t.message ?: t}", t)
        }
        if (method.returns !is VmType.Void) {
            s.pushBoxed(fromHost(result, method.returns, fiber.owner))
        }
    }

    fun decodeCallbackArgs(args: Array<out Any?>, signature: VmType.Func, owner: TaskOwner): List<Any?> {
        val types = signature.args ?: return args.map { wrapHost(it) }
        if (args.size != types.size) {
            throw VeloError("Callback expects ${types.size} arguments, got ${args.size}")
        }
        return List(types.size) { i -> fromHost(args[i], types[i], owner) }
    }

    fun encodeCallbackResult(value: Any?, signature: VmType.Func): Any? {
        val type = signature.ret ?: return unwrapHost(value)
        if (type is VmType.Void) return null
        return toHost(value, type, callbackJvmType(type))
    }

    private fun toHost(value: Any?, type: VmType, jvmType: Class<*>): Any? = when (type) {
        VmType.Void -> Unit
        VmType.Any -> unwrapHost(value)
        VmType.Byte -> (value as Number).toByte()
        VmType.Int -> (value as Number).toInt()
        VmType.Long -> (value as Number).toLong()
        VmType.Float -> (value as Number).toFloat()
        VmType.Str -> value as String
        VmType.Bool -> value as Boolean
        is VmType.Array -> {
            val src = value as VArray
            if (type.elementType == VmType.Byte && jvmType == ByteArray::class.java) {
                if (src.size == 0) ByteArray(0)
                else if (src.kind == TAG_BYTE) (src.backing as ByteArray).copyOf()
                else ByteArray(src.size) { (src.getOrNull(it) as Number).toByte() }
            } else if (jvmType.isArray) {
                JArray.newInstance(jvmType.componentType, src.size).also { dst ->
                    for (i in 0 until src.size) {
                        JArray.set(dst, i, toHost(src.getOrNull(i), type.elementType, jvmType.componentType))
                    }
                }
            } else {
                List(src.size) { i -> toHost(src.getOrNull(i), type.elementType, Any::class.java) }
            }
        }
        is VmType.Tuple -> {
            val arr = value as VArray
            List(arr.size) { i -> toHost(arr.getOrNull(i), type.elementTypes.getOrElse(i) { VmType.Any }, Any::class.java) }
        }
        is VmType.Class -> when (value) {
            is NativeHandle -> value.value
            is Scope -> toHostData(value, type.name)
            else -> value
        }
        is VmType.Func -> {
            val fn = when (value) {
                is FuncValue -> value
                is CallbackValue -> value.func
                else -> throw VeloError("Native callback argument is not callable")
            }
            val host = HostFunction(this, engine, fn, type)
            when (jvmType.name) {
                VeloFunction::class.java.name -> host
                "kotlin.jvm.functions.Function0" -> { host.post() }
                "kotlin.jvm.functions.Function1" -> ({ a: Any? -> host.post(a) })
                "kotlin.jvm.functions.Function2" -> ({ a: Any?, b: Any? -> host.post(a, b) })
                "kotlin.jvm.functions.Function3" -> ({ a: Any?, b: Any?, c: Any? -> host.post(a, b, c) })
                "kotlin.jvm.functions.Function4" -> ({ a: Any?, b: Any?, c: Any?, d: Any? -> host.post(a, b, c, d) })
                else -> host
            }
        }
        is VmType.Ptr -> value
    }

    private fun fromHost(value: Any?, type: VmType, owner: TaskOwner): Any? = when (type) {
        VmType.Void -> null
        VmType.Any -> wrapHost(value)
        VmType.Byte -> (value as Number).toByte()
        VmType.Int -> (value as Number).toInt()
        VmType.Long -> (value as Number).toLong()
        VmType.Float -> (value as Number).toFloat()
        VmType.Str -> value as String
        VmType.Bool -> value as Boolean
        is VmType.Array -> {
            if (type.elementType == VmType.Byte && value is ByteArray) {
                VArray(value.size).also { a ->
                    if (value.isNotEmpty()) {
                        a.kind = TAG_BYTE
                        a.backing = value.copyOf()
                    }
                }
            } else {
                val list: List<Any?> = when {
                    value == null -> emptyList()
                    value.javaClass.isArray -> List(JArray.getLength(value)) { JArray.get(value, it) }
                    value is List<*> -> value
                    else -> throw VeloError("Host value is not an array")
                }
                VArray(list.size).also { a ->
                    for (i in list.indices) a.setBoxed(i, fromHost(list[i], type.elementType, owner))
                }
            }
        }
        is VmType.Tuple -> {
            val list = value as List<*>
            VArray(list.size).also { a ->
                for (i in list.indices) a.setBoxed(i, fromHost(list[i], type.elementTypes[i], owner))
            }
        }
        is VmType.Class -> {
            val native = registry.getByVeloName(type.name)
            if (native != null) NativeHandle(value!!, type.name) else fromHostData(value!!, type.name, owner)
        }
        is VmType.Func -> value
        is VmType.Ptr -> value
    }

    private fun toHostData(scope: Scope, name: String): Any {
        val info = engine.program.dataClasses[scope.classFrame]
            ?: throw VeloError("Class '$name' is not a data class")
        val binding = registry.dataBindingByVeloName(name)
            ?: throw VeloError("Data class '$name' has no host binding")
        val args = List(info.fields.size) { i ->
            val field = info.fields[i]
            toHost(scope.getBoxed(field.index), field.type, binding.ctorJvmParams[i])
        }
        return binding.ctorHandle.invokeWithArguments(args)
    }

    private fun fromHostData(value: Any, name: String, owner: TaskOwner): Any {
        val info = engine.program.dataClassesByName[name]
            ?: throw VeloError("Program has no data class '$name'")
        val binding = registry.dataBindingByVeloName(name)
            ?: throw VeloError("Data class '$name' has no host binding")
        val args = info.fields.map { field -> fromHost(binding.read(value, field.name), field.type, owner) }
        return engine.invokeSync(engine.program.frames.getValue(info.frameNum), null, args, owner)
            ?: throw VeloError("Data class '$name' constructor returned no instance")
    }

    private fun callbackJvmType(type: VmType): Class<*> = when (type) {
        VmType.Void -> Void.TYPE
        VmType.Any -> Any::class.java
        VmType.Byte -> Byte::class.javaPrimitiveType!!
        VmType.Int -> Int::class.javaPrimitiveType!!
        VmType.Long -> Long::class.javaPrimitiveType!!
        VmType.Float -> Float::class.javaPrimitiveType!!
        VmType.Str -> String::class.java
        VmType.Bool -> Boolean::class.javaPrimitiveType!!
        is VmType.Array, is VmType.Tuple -> List::class.java
        is VmType.Class -> registry.dataBindingByVeloName(type.name)?.jvmClass
            ?: registry.getByVeloName(type.name)?.jvmClass
            ?: Any::class.java
        is VmType.Func -> VeloFunction::class.java
        is VmType.Ptr -> Any::class.java
    }

    private fun unwrapHost(value: Any?): Any? = when (value) {
        Uninitialized -> throw VeloError("Uninitialized value cannot cross a native boundary")
        is NativeHandle -> value.value
        is VArray -> List(value.size) { unwrapHost(value.getOrNull(it)) }
        NullPointer -> null
        else -> value
    }

    private fun wrapHost(value: Any?): Any? = when {
        value == null -> null
        value.javaClass.isArray -> VArray(JArray.getLength(value)).also { a ->
            for (i in 0 until a.size) a.setBoxed(i, wrapHost(JArray.get(value, i)))
        }
        value is List<*> -> VArray(value.size).also { a ->
            for (i in value.indices) a.setBoxed(i, wrapHost(value[i]))
        }
        registry.getByJvmClass(value.javaClass) != null -> {
            val info = registry.getByJvmClass(value.javaClass)!!
            NativeHandle(value, info.veloName)
        }
        else -> value
    }

    private class HostFunction(
        private val bridge: JvmHostBridge,
        private val engine: VmEngine,
        private val fn: FuncValue,
        private val signature: VmType.Func,
    ) : VeloFunction {

        private val retained = AtomicBoolean(false)

        override fun post(vararg args: Any?) {
            if (engine.stopped.get()) return
            // Pin the engine until the posted callback finishes executing on fn.owner so
            // dropping the host's own retain() immediately after post() cannot tear down
            // the VM while a pooled actor still has this callback queued.
            engine.retainPin()
            try {
                fn.owner.submit(Runnable {
                    var handedToFiber = false
                    try {
                        if (engine.stopped.get()) return@Runnable
                        val decoded = bridge.decodeCallbackArgs(args, signature, fn.owner)
                        val fiber = Fiber(engine, fn.owner, canSuspend = true) { _, err ->
                            try {
                                if (err != null) engine.fail(err)
                            } finally {
                                engine.releasePin()
                            }
                        }
                        fiber.seed(fn.spec, fn.captured, decoded)
                        handedToFiber = true
                        engine.drive(fiber)
                    } catch (t: Throwable) {
                        engine.fail(t)
                    } finally {
                        if (!handedToFiber) engine.releasePin()
                    }
                })
            } catch (t: Throwable) {
                engine.releasePin()
                throw t
            }
        }

        override fun call(vararg args: Any?): CompletableFuture<Any?> {
            val future = CompletableFuture<Any?>()
            if (engine.stopped.get()) {
                future.completeExceptionally(VeloError("Program is stopped"))
                return future
            }
            if (fn.owner.isCurrentThread()) {
                try {
                    val decoded = bridge.decodeCallbackArgs(args, signature, fn.owner)
                    val raw = engine.invokeSync(fn.spec, fn.captured, decoded, fn.owner)
                    future.complete(bridge.encodeCallbackResult(raw, signature))
                } catch (t: Throwable) {
                    future.completeExceptionally(t)
                }
            } else {
                fn.owner.submit(Runnable {
                    try {
                        val decoded = bridge.decodeCallbackArgs(args, signature, fn.owner)
                        val fiber = Fiber(engine, fn.owner, canSuspend = true) { raw, err ->
                            if (err != null) {
                                future.completeExceptionally(err)
                            } else {
                                try {
                                    future.complete(bridge.encodeCallbackResult(raw, signature))
                                } catch (e: Throwable) {
                                    future.completeExceptionally(e)
                                }
                            }
                        }
                        fiber.seed(fn.spec, fn.captured, decoded)
                        engine.drive(fiber)
                    } catch (t: Throwable) {
                        future.completeExceptionally(t)
                    }
                })
            }
            return future
        }

        override fun retain() {
            if (!engine.stopped.get() && retained.compareAndSet(false, true)) {
                engine.retainPin()
            }
        }

        override fun release() {
            if (retained.compareAndSet(true, false)) {
                engine.releasePin()
            }
        }
    }
}
