package vm3

import core.NativeRegistry
import core.Op
import core.SerializedFrame
import core.SerializedProgram
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Vm3CoreTest {

    @Test
    fun `verifier rejects malformed bytecode`() {
        val noEntry = SerializedProgram(natives = emptyList(), frames = listOf(SerializedFrame(1, emptyList(), emptyList())))
        assertFailsWith<IllegalArgumentException> { ProgramLoader.load(noEntry, IntArray(0)) }

        val badJump = SerializedProgram(
            natives = emptyList(),
            frames = listOf(SerializedFrame(0, listOf(Op.Move(10)), emptyList())),
        )
        assertFailsWith<IllegalArgumentException> { ProgramLoader.load(badJump, IntArray(0)) }

        val missingFrame = SerializedProgram(
            natives = emptyList(),
            frames = listOf(SerializedFrame(0, listOf(Op.Frame(99)), emptyList())),
        )
        assertFailsWith<IllegalArgumentException> { ProgramLoader.load(missingFrame, IntArray(0)) }

        val dupVars = SerializedProgram(
            natives = emptyList(),
            frames = listOf(SerializedFrame(0, emptyList(), listOf(1, 1))),
        )
        assertFailsWith<IllegalArgumentException> { ProgramLoader.load(dupVars, IntArray(0)) }
    }

    @Test
    fun `loader fuses hot patterns and respects jump targets`() {
        // Basic block: Load(0); Push(1); Add; Store(0); More; If(0)
        val fused = SerializedProgram(
            natives = emptyList(),
            frames = listOf(
                SerializedFrame(
                    num = 0,
                    vars = listOf(0),
                    ops = listOf(
                        Op.Push(0),
                        Op.Store(0),
                        Op.Load(0),
                        Op.Push(1),
                        Op.Add,
                        Op.Store(0),
                        Op.Load(0),
                        Op.Push(5),
                        Op.More,
                        Op.If(0),
                    ),
                ),
            ),
        )
        val compiled = ProgramLoader.load(fused, IntArray(0))
        val spec = compiled.entryFrame
        assertEquals(OP_PUSH_CONST, spec.code[0])
        assertEquals(OP_STORE_LOCAL, spec.code[1])
        assertEquals(OP_INC_LOCAL, spec.code[2])
        assertEquals(1, spec.opB[2])
        assertEquals(OP_GT_IF, spec.code[8])
        assertFalse(spec.escapes)

        // Jump landing on the If instruction must prevent More+If fusion.
        val blocked = SerializedProgram(
            natives = emptyList(),
            frames = listOf(
                SerializedFrame(
                    num = 0,
                    vars = emptyList(),
                    ops = listOf(
                        Op.Move(1), // jumps to index 2 (Op.If)
                        Op.More,
                        Op.If(0),
                    ),
                ),
            ),
        )
        val blockedSpec = ProgramLoader.load(blocked, IntArray(0)).entryFrame
        assertEquals(OP_MORE, blockedSpec.code[1])
        assertEquals(OP_IF, blockedSpec.code[2])
    }

    @Test
    fun `VArray specializes tightly, promotes on mixed store, and copies overlapping slices`() {
        val arr = VArray(4)
        assertEquals(TAG_UNINIT, arr.kind)
        assertNull(arr.backing)
        assertFailsWith<IndexOutOfBoundsException> { arr.getChecked(0) }

        arr.fillSlot(TAG_INT, 0L, null)
        assertEquals(TAG_INT, arr.kind)
        assertTrue(arr.backing is IntArray)
        arr.setSlot(0, TAG_INT, 10L, null)
        arr.setSlot(1, TAG_INT, 20L, null)
        arr.setSlot(2, TAG_INT, 30L, null)
        arr.copyInto(arr, srcPos = 0, dstPos = 1, length = 3)
        assertEquals(10, arr.getChecked(0))
        assertEquals(10, arr.getChecked(1))
        assertEquals(20, arr.getChecked(2))
        assertEquals(30, arr.getChecked(3))

        // Mixed-type store promotes cleanly to Array<Any?> preserving prior values.
        arr.setBoxed(2, "mixed")
        assertEquals(TAG_REF, arr.kind)
        assertTrue(arr.backing is Array<*>)
        assertEquals(10, arr.getChecked(0))
        assertEquals("mixed", arr.getChecked(2))
        assertEquals(30, arr.getChecked(3))
    }

    @Test
    fun `Scope keeps refs null for pure primitives and rebinds cleanly`() {
        val scope = Scope(base = 10, slotCount = 2, parent = null)
        scope.setLocal(0, TAG_INT, 42L, null)
        scope.setLocal(1, TAG_FLOAT, 3.5f.toRawBits().toLong(), null)
        assertNull(scope.refs)
        assertEquals(42, scope.getBoxed(10))
        assertEquals(3.5f, scope.getBoxed(11))

        scope.setLocal(0, TAG_REF, 0L, "hello")
        assertEquals("hello", scope.getBoxed(10))

        scope.rebind(base = 5, slotCount = 2, parent = null)
        assertFailsWith<VeloError> { scope.getBoxed(5) }
    }

    @Test
    fun `runtime executes hand-assembled fused loop accurately`() {
        // sum = 0; i = 0; while (10 > i) { sum = sum + i; i = i + 1 }
        val program = SerializedProgram(
            natives = emptyList(),
            frames = listOf(
                SerializedFrame(
                    num = 0,
                    vars = listOf(0, 1),
                    ops = listOf(
                        Op.Push(0), Op.Store(0),         // 0,1: sum = 0
                        Op.Push(0), Op.Store(1),         // 2,3: i = 0
                        Op.Push(10), Op.Load(1),         // 4,5: 10, i
                        Op.More, Op.If(10),              // 6,7: 10 > i else jump to 18
                        Op.Load(0), Op.Load(1), Op.Add, Op.Store(0), // 8..11: sum += i
                        Op.Load(1), Op.Push(1), Op.Add, Op.Store(1), // 12..15: i += 1 (fused OP_INC_LOCAL)
                        Op.Move(-13),                    // 16: back to 4
                        Op.Load(0),                      // 17 (unreachable padding)
                        Op.Load(0),                      // 18: result
                    ),
                ),
            ),
        )
        val stats = VeloRuntime(NativeRegistry()).run(program)
        assertTrue(stats.instructions > 100)
    }

    @Test
    fun `loader fuses lt, le, ge, ne, and single-element array ops and guards interior jump targets`() {
        val ops = listOf(
            // 0..2: OP_LT_IF (Swap; More; If)
            Op.Swap, Op.More, Op.If(0),
            // 3..8: OP_LE_IF (More; If(2); Push(false); Move(1); Push(true); If)
            Op.More, Op.If(2), Op.Push(false), Op.Move(1), Op.Push(true), Op.If(0),
            // 9..15: OP_GE_IF (Swap; More; If(2); Push(false); Move(1); Push(true); If)
            Op.Swap, Op.More, Op.If(2), Op.Push(false), Op.Move(1), Op.Push(true), Op.If(0),
            // 16..21: OP_NE_IF (Equals; If(2); Push(false); Move(1); Push(true); If)
            Op.Equals, Op.If(2), Op.Push(false), Op.Move(1), Op.Push(true), Op.If(0),
            // 22..23: OP_ARR_GET1 (Push(1); ArrLoad)
            Op.Push(1), Op.ArrLoad,
            // 24..26: OP_ARR_SET1_POP (Push(1); ArrStore; Pop)
            Op.Push(1), Op.ArrStore, Op.Pop,
        )
        val spec = ProgramLoader.load(
            SerializedProgram(emptyList(), listOf(SerializedFrame(num = 0, ops = ops, vars = emptyList()))),
            IntArray(0),
        ).entryFrame
        assertEquals(OP_LT_IF, spec.code[0])
        assertEquals(OP_LE_IF, spec.code[3])
        assertEquals(OP_GE_IF, spec.code[9])
        assertEquals(OP_NE_IF, spec.code[16])
        assertEquals(OP_ARR_GET1, spec.code[22])
        assertEquals(OP_ARR_SET1_POP, spec.code[24])

        // External jump landing on Push(true) or final If inside negated pattern must prevent fusion.
        for (targetOffset in 1..5) {
            val guarded = listOf(
                Op.Move(targetOffset), // jumps to index 1 + targetOffset inside the 6-op pattern at 1..6
                Op.More, Op.If(2), Op.Push(false), Op.Move(1), Op.Push(true), Op.If(0),
            )
            val guardedSpec = ProgramLoader.load(
                SerializedProgram(emptyList(), listOf(SerializedFrame(num = 0, ops = guarded, vars = emptyList()))),
                IntArray(0),
            ).entryFrame
            assertTrue(guardedSpec.code[1] != OP_LE_IF, "external jump at offset $targetOffset must block OP_LE_IF")
        }

        // External jump landing on Pop must block OP_ARR_SET1_POP; landing on ArrLoad must block OP_ARR_GET1.
        val arrGuarded = listOf(
            Op.Move(2), // jumps to index 3 (Op.Pop)
            Op.Push(1), Op.ArrStore, Op.Pop,
            Op.Move(1), // jumps to index 6 (Op.ArrLoad)
            Op.Push(1), Op.ArrLoad,
        )
        val arrSpec = ProgramLoader.load(
            SerializedProgram(emptyList(), listOf(SerializedFrame(num = 0, ops = arrGuarded, vars = emptyList()))),
            IntArray(0),
        ).entryFrame
        assertEquals(OP_PUSH_CONST, arrSpec.code[1])
        assertEquals(OP_ARRSTORE, arrSpec.code[2])
        assertEquals(OP_POP, arrSpec.code[3])
        assertEquals(OP_PUSH_CONST, arrSpec.code[5])
        assertEquals(OP_ARRLOAD, arrSpec.code[6])
    }

    @Test
    fun `fused comparisons preserve IEEE NaN, signed zero, Long, Byte, and ref semantics`() {
        fun evalBranch(a: Any, b: Any, cmpOps: List<Op>): Int {
            // Returns 1 if branch condition is true (falls through), 0 if false (skips).
            val ops = buildList {
                add(Op.Push(a))
                add(Op.Push(b))
                addAll(cmpOps)
                add(Op.Push(1))
                add(Op.Ret)
                add(Op.Push(0))
                add(Op.Ret)
            }
            val prog = SerializedProgram(emptyList(), listOf(SerializedFrame(num = 0, ops = ops, vars = emptyList())))
            val compiled = ProgramLoader.load(prog, IntArray(0))
            val engine = VmEngine(compiled, JvmHostBridge(prog, NativeRegistry()), null, null)
            return engine.invokeSync(compiled.entryFrame, null, emptyList(), ActorOwner(engine, null, true)) as Int
        }

        val ltOps = listOf(Op.Swap, Op.More, Op.If(2))
        val leOps = listOf(Op.More, Op.If(2), Op.Push(false), Op.Move(1), Op.Push(true), Op.If(2))
        val gtOps = listOf(Op.More, Op.If(2))
        val geOps = listOf(Op.Swap, Op.More, Op.If(2), Op.Push(false), Op.Move(1), Op.Push(true), Op.If(2))
        val eqOps = listOf(Op.Equals, Op.If(2))
        val neOps = listOf(Op.Equals, Op.If(2), Op.Push(false), Op.Move(1), Op.Push(true), Op.If(2))

        // NaN: More is always false, so `!(More)` (<= and >=) is true matching Velo's lowered bytecode.
        val nan = Float.NaN
        assertEquals(0, evalBranch(nan, 1.0f, ltOps))
        assertEquals(0, evalBranch(1.0f, nan, ltOps))
        assertEquals(0, evalBranch(nan, 1.0f, gtOps))
        assertEquals(1, evalBranch(nan, 1.0f, leOps))
        assertEquals(1, evalBranch(1.0f, nan, leOps))
        assertEquals(1, evalBranch(nan, 1.0f, geOps))
        assertEquals(0, evalBranch(nan, nan, eqOps))
        assertEquals(1, evalBranch(nan, nan, neOps))

        // Signed zero: -0.0f == 0.0f is true, neither is greater.
        assertEquals(1, evalBranch(-0.0f, 0.0f, eqOps))
        assertEquals(0, evalBranch(-0.0f, 0.0f, neOps))
        assertEquals(0, evalBranch(-0.0f, 0.0f, ltOps))
        assertEquals(1, evalBranch(-0.0f, 0.0f, leOps))
        assertEquals(1, evalBranch(-0.0f, 0.0f, geOps))

        // 64-bit Long values that would collide if truncated to Int.
        val hi1 = 1L shl 40
        val hi2 = 2L shl 40
        assertEquals(1, evalBranch(hi1, hi2, ltOps))
        assertEquals(0, evalBranch(hi2, hi1, ltOps))
        assertEquals(1, evalBranch(hi1, hi1, eqOps))
        assertEquals(0, evalBranch(hi1, hi2, eqOps))
        assertEquals(1, evalBranch(hi1, hi2, neOps))
        assertEquals(1, evalBranch(Long.MIN_VALUE, Long.MAX_VALUE, ltOps))
        assertEquals(1, evalBranch(Long.MAX_VALUE, Long.MIN_VALUE, geOps))

        // Mixed numeric + Byte + String refs.
        assertEquals(1, evalBranch(5L, 5, eqOps))
        assertEquals(0, evalBranch(5L, 5, neOps))
        assertEquals(1, evalBranch(3.5f, 3, gtOps))
        assertEquals(1, evalBranch(1.toByte(), 2.toByte(), ltOps))
        assertEquals(1, evalBranch("abc", "abc", eqOps))
        assertEquals(1, evalBranch("abc", "xyz", neOps))
        assertEquals(0, evalBranch("abc", "abc", neOps))
    }

    @Test
    fun `Float, Long, and Byte fast-path arithmetic matches promotion semantics`() {
        fun evalOp(a: Any, b: Any, op: Op): Any? {
            val ops = listOf(Op.Push(a), Op.Push(b), op, Op.Ret)
            val prog = SerializedProgram(emptyList(), listOf(SerializedFrame(num = 0, ops = ops, vars = emptyList())))
            val compiled = ProgramLoader.load(prog, IntArray(0))
            val engine = VmEngine(compiled, JvmHostBridge(prog, NativeRegistry()), null, null)
            return engine.invokeSync(compiled.entryFrame, null, emptyList(), ActorOwner(engine, null, true))
        }

        // Float + Float, Sub, Mul, Div, Rem
        assertEquals(4.5f, evalOp(1.5f, 3.0f, Op.Add))
        assertEquals(-1.5f, evalOp(1.5f, 3.0f, Op.Sub))
        assertEquals(4.5f, evalOp(1.5f, 3.0f, Op.Mul))
        assertEquals(2.5f, evalOp(5.0f, 2.0f, Op.Div))
        assertEquals(1.5f, evalOp(5.5f, 2.0f, Op.Rem))

        // Long + Long (64-bit range)
        val big = 1_000_000_000_000L
        assertEquals(3_000_000_000_000L, evalOp(big, 2 * big, Op.Add))
        assertEquals(-big, evalOp(big, 2 * big, Op.Sub))
        assertEquals(6_000_000_000_000L, evalOp(big, 6L, Op.Mul))
        assertEquals(500_000_000_000L, evalOp(big, 2L, Op.Div))
        assertEquals(1L, evalOp(big + 1L, big, Op.Rem))

        // Byte + Byte promotes to Int (not wrapping in 8 bits).
        val byteSum = evalOp(100.toByte(), 100.toByte(), Op.Add)
        assertTrue(byteSum is Int)
        assertEquals(200, byteSum)

        // Mixed promotion: Int + Float -> Float, Int + Long -> Long.
        assertEquals(3.5f, evalOp(2, 1.5f, Op.Add))
        assertEquals(big + 5L, evalOp(5, big, Op.Add))
    }

    @Test
    fun `ValueStack maintains null refs invariant across mixed primitive and ref operations`() {
        val s = ValueStack(4)
        fun assertCleanRefs() {
            for (i in 0 until s.refs.size) {
                if (i >= s.sp || s.tags[i] != TAG_REF) {
                    assertNull(s.refs[i], "stale ref at slot $i (sp=${s.sp}, tag=${s.tags[i]})")
                }
            }
        }

        s.pushRef("a")
        s.pushInt(10)
        s.swap()
        assertCleanRefs()
        assertEquals(10, s.slotInt(0))
        assertEquals("a", s.refs[1])

        s.pushRef("b")
        s.pushLong(99L)
        s.pushFloat(2.5f) // triggers grow()
        s.reverse(0, s.sp) // [2.5f, 99L, "b", "a", 10]
        assertCleanRefs()

        assertEquals(10, s.popInt())
        assertCleanRefs()

        // Failing popInt() on a ref slot must still clear refs[i] above sp.
        assertFailsWith<VeloError> { s.popInt() }
        assertCleanRefs()

        s.drop() // drops "b"
        assertCleanRefs()

        s.rewind(1)
        assertCleanRefs()
        s.rewind(0)
        assertCleanRefs()
    }

    @Test
    fun `fused array get and set handle promotion, bounds errors, and unassigned reads`() {
        // Build: a = new array[int](3) filled 0; a[1] = 42; a[2] = "str" (promotes); return a[1]
        val ops = listOf(
            Op.Push(3), Op.ArrNew, Op.Push(0), Op.ArrFill, Op.Store(0),
            Op.Push(42), Op.Load(0), Op.Push(1), Op.Push(1), Op.ArrStore, Op.Pop,
            Op.Push("str"), Op.Load(0), Op.Push(2), Op.Push(1), Op.ArrStore, Op.Pop,
            Op.Load(0), Op.Push(1), Op.Push(1), Op.ArrLoad,
            Op.Ret,
        )
        val prog = SerializedProgram(emptyList(), listOf(SerializedFrame(num = 0, ops = ops, vars = listOf(0))))
        val compiled = ProgramLoader.load(prog, IntArray(0))
        assertEquals(OP_ARR_SET1_POP, compiled.entryFrame.code[8])
        assertEquals(OP_ARR_GET1, compiled.entryFrame.code[19])
        val engine = VmEngine(compiled, JvmHostBridge(prog, NativeRegistry()), null, null)
        assertEquals(42, engine.invokeSync(compiled.entryFrame, null, emptyList(), ActorOwner(engine, null, true)))

        // Out-of-bounds read on specialized IntArray via OP_ARR_GET1 throws IndexOutOfBoundsException.
        val oobRead = SerializedProgram(
            emptyList(),
            listOf(
                SerializedFrame(
                    num = 0,
                    ops = listOf(Op.Push(2), Op.ArrNew, Op.Push(0), Op.ArrFill, Op.Push(5), Op.Push(1), Op.ArrLoad),
                    vars = emptyList(),
                ),
            ),
        )
        assertFailsWith<IndexOutOfBoundsException> { VeloRuntime(NativeRegistry()).run(oobRead) }

        // Out-of-bounds write on specialized IntArray via OP_ARR_SET1_POP throws IndexOutOfBoundsException.
        val oobWrite = SerializedProgram(
            emptyList(),
            listOf(
                SerializedFrame(
                    num = 0,
                    ops = listOf(
                        Op.Push(7),
                        Op.Push(2), Op.ArrNew, Op.Push(0), Op.ArrFill,
                        Op.Push(-1), Op.Push(1), Op.ArrStore, Op.Pop,
                    ),
                    vars = emptyList(),
                ),
            ),
        )
        assertFailsWith<IndexOutOfBoundsException> { VeloRuntime(NativeRegistry()).run(oobWrite) }
    }

    @Test
    fun `cooperative stop halts tight back-edge loops and infinite recursion`() {
        fun singleThreadDispatcher(): core.Dispatcher {
            val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
            return object : core.Dispatcher {
                override fun execute(task: Runnable) { if (!exec.isShutdown) exec.execute(task) }
                override fun close() { exec.shutdown() }
                override fun joinFor(timeoutMs: Long) { exec.awaitTermination(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
                override fun isAlive(): Boolean = !exec.isTerminated
            }
        }

        val rt = VeloRuntime(NativeRegistry())

        // 1. Infinite loop via backward Move: [Move(-1)]
        val tightLoop = SerializedProgram(
            emptyList(),
            listOf(SerializedFrame(num = 0, ops = listOf(Op.Move(-1)), vars = emptyList())),
        )
        val d1 = singleThreadDispatcher()
        val h1 = rt.start(tightLoop, d1)
        Thread.sleep(20)
        h1.stop()
        h1.awaitTermination(2_000)
        d1.joinFor(2_000)
        assertFalse(h1.isAlive())

        // 2. Infinite loop via backward fused OP_LT_IF: [Push(1), Push(0), Swap, More, If(-5)]
        val backIfLoop = SerializedProgram(
            emptyList(),
            listOf(SerializedFrame(num = 0, ops = listOf(Op.Push(1), Op.Push(0), Op.Swap, Op.More, Op.If(-5)), vars = emptyList())),
        )
        val d2 = singleThreadDispatcher()
        val h2 = rt.start(backIfLoop, d2)
        Thread.sleep(20)
        h2.stop()
        h2.awaitTermination(2_000)
        d2.joinFor(2_000)
        assertFalse(h2.isAlive())

        // 3. Mutual/infinite recursion (via call safepoint)
        val recLoop = SerializedProgram(
            emptyList(),
            listOf(SerializedFrame(num = 0, ops = listOf(Op.Frame(0), Op.Call(0)), vars = emptyList())),
        )
        val d3 = singleThreadDispatcher()
        val h3 = rt.start(recLoop, d3)
        Thread.sleep(20)
        h3.stop()
        h3.awaitTermination(2_000)
        d3.joinFor(2_000)
        assertFalse(h3.isAlive())
    }
}
