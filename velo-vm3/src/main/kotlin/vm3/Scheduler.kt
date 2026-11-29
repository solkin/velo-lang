package vm3

import core.Dispatcher
import core.DispatcherFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Cooperative event loop for the main actor (and every actor when no thread
 * pool [DispatcherFactory] is injected — the portable Web/iOS/WASM default).
 *
 * Unlike polling loops, [run] blocks cleanly on [queue.take] when waiting for
 * background actors or retained callbacks, and wakes instantly via [wake] or
 * [stopNow].
 */
internal class EventLoop {
    private val queue = LinkedBlockingQueue<Runnable>()
    @Volatile private var hardStopped = false

    fun post(task: Runnable) {
        queue.put(task)
    }

    fun wake() {
        queue.put(WAKE)
    }

    fun stopNow() {
        hardStopped = true
        queue.put(WAKE)
    }

    fun drainOne(): Boolean {
        val task = queue.poll() ?: return false
        if (task !== WAKE) task.run()
        return true
    }

    /**
     * Pump queued tasks until [hardStopped] is set, or the queue is empty and
     * [canExitWhenIdle] returns `true`.
     */
    fun run(canExitWhenIdle: () -> Boolean) {
        while (!hardStopped) {
            val task = queue.poll()
            if (task != null) {
                if (task !== WAKE) task.run()
                continue
            }
            if (canExitWhenIdle()) return
            val next = queue.take()
            if (hardStopped) return
            if (next !== WAKE) next.run()
        }
    }

    private companion object {
        val WAKE = Runnable {}
    }
}

/**
 * Thread-safe future bridging cross-actor calls and cooperative fibers.
 * Continuations registered after settlement fire immediately.
 */
internal class VFuture {
    private val latch = CountDownLatch(1)
    private val lock = Any()
    private var done = false
    private var value: Any? = null
    private var error: Throwable? = null
    private val waiters = ArrayList<() -> Unit>()

    fun complete(result: Any?) = settle(result, null)
    fun fail(cause: Throwable) = settle(null, cause)

    private fun settle(result: Any?, cause: Throwable?) {
        val callbacks: List<() -> Unit>
        synchronized(lock) {
            if (done) return
            value = result
            error = cause
            done = true
            callbacks = if (waiters.isEmpty()) emptyList() else ArrayList(waiters)
            waiters.clear()
        }
        latch.countDown()
        for (cb in callbacks) cb()
    }

    fun isDone(): Boolean = synchronized(lock) { done }

    fun result(): Any? = synchronized(lock) {
        check(done) { "Future not completed" }
        error?.let { throw it }
        value
    }

    fun onComplete(callback: () -> Unit) {
        val ready = synchronized(lock) {
            if (done) true else { waiters.add(callback); false }
        }
        if (ready) callback()
    }

    /** Nested synchronous await on main thread: pump main queue while waiting. */
    fun awaitPumping(pumpOne: () -> Boolean): Any? {
        while (!isDone()) {
            if (!pumpOne()) Thread.sleep(1)
        }
        while (pumpOne()) Unit
        return result()
    }

    fun awaitBlocking(): Any? {
        latch.await()
        return result()
    }
}

/** Serial execution domain owning an actor's fibers and callbacks. */
internal interface TaskOwner {
    val isMain: Boolean
    val suspends: Boolean
    fun submit(task: Runnable)
    fun bindCurrentThread()
    fun isCurrentThread(): Boolean
}

internal class ActorOwner(
    private val engine: VmEngine,
    private val dispatcher: Dispatcher?,
    override val isMain: Boolean,
) : TaskOwner {
    override val suspends: Boolean = true
    @Volatile private var boundThread: Thread? = null

    override fun bindCurrentThread() {
        boundThread = Thread.currentThread()
    }

    override fun isCurrentThread(): Boolean = Thread.currentThread() === boundThread

    override fun submit(task: Runnable) {
        val wrapped = Runnable {
            bindCurrentThread()
            task.run()
        }
        if (dispatcher != null) {
            dispatcher.execute(wrapped)
        } else {
            engine.loop.post(wrapped)
        }
    }
}

/** A spawned actor: its constructed [instance] scope, serial [owner], and debug [name]. */
internal class ActorRef(
    private val engine: VmEngine,
    val name: String,
    val instance: Scope,
    val owner: TaskOwner,
) {
    fun call(methodIndex: Int, args: List<Any?>): VFuture {
        val future = VFuture()
        owner.submit(Runnable {
            try {
                val fn = instance.getBoxed(methodIndex) as? FuncValue
                    ?: throw VeloError("Actor '$name' method slot $methodIndex is not callable")
                val fiber = Fiber(engine, owner, canSuspend = true) { result, err ->
                    if (err != null) {
                        future.fail(tagActorError(err))
                    } else {
                        future.complete(
                            when (result) {
                                is FuncValue -> CallbackValue(result)
                                else -> engine.transferValue(result, owner)
                            },
                        )
                    }
                }
                fiber.seed(fn.spec, fn.captured, args)
                engine.drive(fiber)
            } catch (t: Throwable) {
                future.fail(tagActorError(t))
            }
        })
        return future
    }

    private fun tagActorError(t: Throwable): Throwable =
        if (t is VeloError && t.message?.startsWith("actor '") == true) t
        else VeloError("actor '$name' failed: ${t.message ?: t}", t)
}

/**
 * Central runtime engine coordinating the [CompiledProgram], [EventLoop],
 * cooperative [Fiber] scheduling, actors, and host lifecycle.
 */
internal class VmEngine(
    val program: CompiledProgram,
    val host: HostBridge,
    private val actorFactory: DispatcherFactory?,
    private val mainDispatcher: Dispatcher?,
) {
    val loop = EventLoop()
    val stopped = AtomicBoolean(false)

    private val cleaned = AtomicBoolean(false)
    private val pins = AtomicInteger(0)
    private val awaiting = AtomicInteger(0)
    private val instructions = AtomicLong(0)
    private val actorDispatchers = ConcurrentLinkedQueue<Dispatcher>()
    private val lifecycleLock = ReentrantLock()
    private val lifecycleChanged = lifecycleLock.newCondition()

    @Volatile private var mainDone = false
    @Volatile var failure: Throwable? = null
        private set

    private val mainOwner = ActorOwner(this, mainDispatcher, isMain = true)

    val loopHandle: LoopHandle = object : LoopHandle {
        override fun retain() = retainPin()
        override fun release() = releasePin()
    }

    fun retainPin() {
        if (!stopped.get()) pins.incrementAndGet()
    }

    fun releasePin() {
        while (true) {
            val cur = pins.get()
            if (cur == 0) break
            if (pins.compareAndSet(cur, cur - 1)) {
                if (cur - 1 == 0) notifyLifecycle()
                break
            }
        }
    }

    fun recordInstructions(count: Long) {
        if (count != 0L) instructions.addAndGet(count)
    }

    fun drainMainOne(): Boolean = loop.drainOne()

    fun runBlocking(): RunStats {
        val t0 = System.nanoTime()
        mainOwner.bindCurrentThread()
        val entry = Fiber(this, mainOwner, canSuspend = true) { _, err ->
            if (err != null) fail(err)
            mainDone = true
            notifyLifecycle()
        }
        entry.seed(program.entryFrame, null)
        loop.post(Runnable {
            mainOwner.bindCurrentThread()
            drive(entry)
        })
        try {
            loop.run { mainDone && pins.get() <= 0 && awaiting.get() <= 0 }
            failure?.let { throw it }
        } catch (ie: InterruptedException) {
            stop()
            throw ie
        } finally {
            shutdown()
        }
        return RunStats(instructions.get(), (System.nanoTime() - t0) / 1_000_000)
    }

    fun start(): ProgramHandle {
        val thread = Thread({
            try {
                val entry = Fiber(this, mainOwner, canSuspend = true) { _, err ->
                    if (err != null) fail(err)
                    mainDone = true
                    notifyLifecycle()
                }
                entry.seed(program.entryFrame, null)
                mainOwner.submit(Runnable { drive(entry) })
                lifecycleLock.withLock {
                    while (!stopped.get() && (!mainDone || pins.get() > 0 || awaiting.get() > 0)) {
                        lifecycleChanged.await()
                    }
                }
            } catch (t: Throwable) {
                fail(t)
            } finally {
                shutdown()
            }
        }, "velo-vm3").apply { isDaemon = true; start() }
        return ProgramHandle(this, thread)
    }

    fun stop() {
        stopped.set(true)
        loop.stopNow()
        lifecycleLock.withLock { lifecycleChanged.signalAll() }
        shutdown()
    }

    fun fail(error: Throwable) {
        synchronized(this) {
            if (failure == null) failure = error
        }
        stop()
    }

    private fun notifyLifecycle() {
        if (mainDone && pins.get() <= 0 && awaiting.get() <= 0) {
            loop.wake()
            lifecycleLock.withLock { lifecycleChanged.signalAll() }
        }
    }

    private fun shutdown() {
        if (!cleaned.compareAndSet(false, true)) return
        for (d in actorDispatchers) d.close()
        mainDispatcher?.close()
        actorFactory?.shutdown()
    }

    /** Drive [fiber] until it completes, halts, or parks on a [VFuture]. */
    fun drive(fiber: Fiber) {
        val status = try {
            Interpreter.run(fiber)
        } catch (t: Throwable) {
            fiber.onSettled?.invoke(null, t)
            return
        }
        when (status) {
            STEP_COMPLETED -> fiber.onSettled?.invoke(fiber.takeResult(), null)
            STEP_HALTED -> fiber.onSettled?.invoke(null, null)
            STEP_SUSPENDED -> {
                val future = fiber.parkedFuture!!
                fiber.parkedFuture = null
                awaiting.incrementAndGet()
                future.onComplete {
                    fiber.owner.submit(Runnable {
                        awaiting.decrementAndGet()
                        if (stopped.get()) {
                            notifyLifecycle()
                            return@Runnable
                        }
                        val settled = runCatching { future.result() }
                        val err = settled.exceptionOrNull()
                        when {
                            err == null -> {
                                fiber.stack.pushBoxed(settled.getOrNull())
                                drive(fiber)
                            }
                            fiber.unwindToHandler(err) -> drive(fiber)
                            else -> fiber.onSettled?.invoke(null, err)
                        }
                        notifyLifecycle()
                    })
                }
            }
        }
    }

    /** Synchronous nested execution (actor constructors, `data class` materialisation, inline callbacks). */
    fun invokeSync(spec: FrameSpec, parent: Scope?, args: List<Any?>, owner: TaskOwner): Any? {
        val fiber = Fiber(this, owner, canSuspend = false)
        fiber.seed(spec, parent, args)
        val status = Interpreter.run(fiber)
        if (status == STEP_SUSPENDED) {
            throw VeloError("Unexpected suspension in synchronous frame ${spec.num}")
        }
        return fiber.takeResult()
    }

    fun spawnActor(name: String, classSpec: FrameSpec, parent: Scope?, args: List<Any?>): ActorRef {
        val dispatcher = actorFactory?.create(name)?.also { actorDispatchers.add(it) }
        val owner = ActorOwner(this, dispatcher, isMain = false)
        // Construction runs synchronously on the spawning thread before publication
        // so spawning inside a 1-thread pool cannot self-deadlock.
        owner.bindCurrentThread()
        val inst = invokeSync(classSpec, parent, args, owner) as? Scope
            ?: throw VeloError("Actor '$name' constructor returned no instance")
        if (inst.classFrame < 0) throw VeloError("Actor '$name' constructor returned no instance")
        return ActorRef(this, name, inst, owner)
    }

    fun invokeCallback(fn: FuncValue, args: List<Any?>, fatalOnError: Boolean): VFuture {
        val result = VFuture()
        fn.owner.submit(Runnable {
            val fiber = Fiber(this, fn.owner, canSuspend = true) { value, err ->
                if (err != null) {
                    result.fail(err)
                    if (fatalOnError) fail(err)
                } else {
                    result.complete(transferValue(value, fn.owner))
                }
            }
            fiber.seed(fn.spec, fn.captured, args)
            drive(fiber)
        })
        return result
    }

    fun transferValue(value: Any?, owner: TaskOwner): Any? {
        val helper = Fiber(this, owner, canSuspend = false)
        return helper.transfer(value)
    }
}
