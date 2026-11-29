package vm3

import core.Op
import core.codePointToString

/**
 * Portable stack-machine interpreter loop.
 *
 * Drives a [Fiber] until it finishes ([STEP_COMPLETED]), halts ([STEP_HALTED]),
 * or parks cooperatively on an unfinished future ([STEP_SUSPENDED]). Never
 * throws exceptions for suspension and contains zero JVM reflection or thread
 * code — all host calls go through [HostBridge].
 */
internal object Interpreter {

    private const val STOP_MASK = 2047

    private const val COLD_CONTINUE = 0
    private const val COLD_SWITCH_FRAME = 1
    private const val COLD_SUSPENDED = 2
    private const val COLD_RELOAD_SCOPE = 3

    @Suppress("UNCHECKED_CAST")
    fun run(fiber: Fiber): Int {
        val engine = fiber.engine
        val frames = engine.program.frames
        val dataClasses = engine.program.dataClasses
        val s = fiber.stack

        var ins = 0L
        var checks = 0
        var status = STEP_COMPLETED
        try {
            outer@ while (fiber.callDepth > 0) {
                val depth = fiber.callDepth - 1
                val spec = fiber.callSpec[depth]!!
                val code = spec.code
                val opA = spec.opA
                val opB = spec.opB
                val codeSize = code.size
                var scope = fiber.callScope[depth]
                var pc = fiber.callPc[depth]

                // Inner hot loop for the current frame — `try/catch` sits outside
                // so the JIT can keep loop invariants in registers on the normal path.
                try {
                    frameLoop@ while (true) {
                        if (pc >= codeSize) {
                            fiber.popCall()
                            break@frameLoop
                        }
                        val opPc = pc
                        pc++
                        ins++
                        when (val opCode = code[opPc]) {
                            // ---- Hottest: specialized locals, constants, fused loops ----

                            OP_LOAD_LOCAL -> {
                                val slot = opA[opPc]
                                val sc = scope!!
                                val t = sc.tags[slot]
                                if (t == TAG_UNINIT) throw VeloError("Variable ${sc.base + slot} is not initialized")
                                s.pushSlot(t, sc.prims[slot], if (t == TAG_REF) sc.refs!![slot] else null)
                            }

                            OP_STORE_LOCAL -> {
                                val slot = opA[opPc]
                                val i = s.down()
                                val t = s.tags[i]
                                val p = s.prims[i]
                                val r = if (t == TAG_REF) s.refs[i].also { s.refs[i] = null } else null
                                scope!!.setLocal(slot, t, p, r)
                            }

                            OP_PUSH_CONST -> {
                                s.pushSlot(spec.constTag[opPc], spec.constPrim[opPc], spec.constRef[opPc])
                            }

                            OP_INC_LOCAL -> {
                                val slot = opA[opPc]
                                val delta = opB[opPc]
                                val sc = scope!!
                                if (sc.tags[slot] == TAG_INT) {
                                    sc.prims[slot] = (sc.prims[slot].toInt() + delta).toLong()
                                } else {
                                    incLocalSlow(sc, slot, delta, s)
                                }
                                pc = opPc + 4
                                ins += 3L
                            }

                            // ---- Fused compare-and-branch ----

                            OP_LT_IF -> {
                                val bi = s.sp - 1
                                val ai = s.sp - 2
                                if (ai < 0) throw VeloError("Operand stack underflow")
                                val taken = if (s.tags[ai] == TAG_INT && s.tags[bi] == TAG_INT) {
                                    s.prims[ai].toInt() < s.prims[bi].toInt()
                                } else {
                                    NumericOps.greaterSlow(s, bi, ai)
                                }
                                s.sp = ai
                                pc = opPc + 3
                                ins += 2L
                                if (!taken) {
                                    val skip = opA[opPc]
                                    pc += skip
                                    if (skip < 0 && (++checks and STOP_MASK) == 0 && engine.stopped.get()) {
                                        fiber.callPc[depth] = pc
                                        status = STEP_HALTED
                                        break@outer
                                    }
                                }
                            }

                            OP_LE_IF -> {
                                val bi = s.sp - 1
                                val ai = s.sp - 2
                                if (ai < 0) throw VeloError("Operand stack underflow")
                                val taken = if (s.tags[ai] == TAG_INT && s.tags[bi] == TAG_INT) {
                                    s.prims[ai].toInt() <= s.prims[bi].toInt()
                                } else {
                                    !NumericOps.greaterSlow(s, ai, bi)
                                }
                                s.sp = ai
                                pc = opPc + 6
                                ins += if (taken) 3L else 4L
                                if (!taken) {
                                    val skip = opA[opPc]
                                    pc += skip
                                    if (skip < 0 && (++checks and STOP_MASK) == 0 && engine.stopped.get()) {
                                        fiber.callPc[depth] = pc
                                        status = STEP_HALTED
                                        break@outer
                                    }
                                }
                            }

                            OP_GT_IF -> {
                                val bi = s.sp - 1
                                val ai = s.sp - 2
                                if (ai < 0) throw VeloError("Operand stack underflow")
                                val taken = if (s.tags[ai] == TAG_INT && s.tags[bi] == TAG_INT) {
                                    s.prims[ai].toInt() > s.prims[bi].toInt()
                                } else {
                                    NumericOps.greaterSlow(s, ai, bi)
                                }
                                s.sp = ai
                                pc = opPc + 2
                                ins++
                                if (!taken) {
                                    val skip = opA[opPc]
                                    pc += skip
                                    if (skip < 0 && (++checks and STOP_MASK) == 0 && engine.stopped.get()) {
                                        fiber.callPc[depth] = pc
                                        status = STEP_HALTED
                                        break@outer
                                    }
                                }
                            }

                            OP_GE_IF -> {
                                val bi = s.sp - 1
                                val ai = s.sp - 2
                                if (ai < 0) throw VeloError("Operand stack underflow")
                                val taken = if (s.tags[ai] == TAG_INT && s.tags[bi] == TAG_INT) {
                                    s.prims[ai].toInt() >= s.prims[bi].toInt()
                                } else {
                                    !NumericOps.greaterSlow(s, bi, ai)
                                }
                                s.sp = ai
                                pc = opPc + 7
                                ins += if (taken) 4L else 5L
                                if (!taken) {
                                    val skip = opA[opPc]
                                    pc += skip
                                    if (skip < 0 && (++checks and STOP_MASK) == 0 && engine.stopped.get()) {
                                        fiber.callPc[depth] = pc
                                        status = STEP_HALTED
                                        break@outer
                                    }
                                }
                            }

                            OP_EQ_IF -> {
                                val bi = s.sp - 1
                                val ai = s.sp - 2
                                if (ai < 0) throw VeloError("Operand stack underflow")
                                val taken = if (s.tags[ai] == TAG_INT && s.tags[bi] == TAG_INT) {
                                    s.sp = ai
                                    s.prims[ai].toInt() == s.prims[bi].toInt()
                                } else {
                                    NumericOps.equalsSlots(s, dataClasses)
                                }
                                pc = opPc + 2
                                ins++
                                if (!taken) {
                                    val skip = opA[opPc]
                                    pc += skip
                                    if (skip < 0 && (++checks and STOP_MASK) == 0 && engine.stopped.get()) {
                                        fiber.callPc[depth] = pc
                                        status = STEP_HALTED
                                        break@outer
                                    }
                                }
                            }

                            OP_NE_IF -> {
                                val bi = s.sp - 1
                                val ai = s.sp - 2
                                if (ai < 0) throw VeloError("Operand stack underflow")
                                val taken = if (s.tags[ai] == TAG_INT && s.tags[bi] == TAG_INT) {
                                    s.sp = ai
                                    s.prims[ai].toInt() != s.prims[bi].toInt()
                                } else {
                                    !NumericOps.equalsSlots(s, dataClasses)
                                }
                                pc = opPc + 6
                                ins += if (taken) 3L else 4L
                                if (!taken) {
                                    val skip = opA[opPc]
                                    pc += skip
                                    if (skip < 0 && (++checks and STOP_MASK) == 0 && engine.stopped.get()) {
                                        fiber.callPc[depth] = pc
                                        status = STEP_HALTED
                                        break@outer
                                    }
                                }
                            }

                            // ---- Arithmetic (fast Int path inline; Float/Long fast paths in NumericOps) ----

                            OP_ADD -> {
                                val bi = s.sp - 1; val ai = s.sp - 2
                                if (ai < 0) throw VeloError("Operand stack underflow")
                                if (s.tags[ai] == TAG_INT && s.tags[bi] == TAG_INT) {
                                    s.prims[ai] = (s.prims[ai].toInt() + s.prims[bi].toInt()).toLong()
                                } else {
                                    NumericOps.addSlow(s, ai, bi)
                                }
                                s.sp = ai + 1
                            }

                            OP_SUB -> {
                                val bi = s.sp - 1; val ai = s.sp - 2
                                if (ai < 0) throw VeloError("Operand stack underflow")
                                if (s.tags[ai] == TAG_INT && s.tags[bi] == TAG_INT) {
                                    s.prims[ai] = (s.prims[ai].toInt() - s.prims[bi].toInt()).toLong()
                                } else {
                                    NumericOps.subSlow(s, ai, bi)
                                }
                                s.sp = ai + 1
                            }

                            OP_MUL -> {
                                val bi = s.sp - 1; val ai = s.sp - 2
                                if (ai < 0) throw VeloError("Operand stack underflow")
                                if (s.tags[ai] == TAG_INT && s.tags[bi] == TAG_INT) {
                                    s.prims[ai] = (s.prims[ai].toInt() * s.prims[bi].toInt()).toLong()
                                } else {
                                    NumericOps.mulSlow(s, ai, bi)
                                }
                                s.sp = ai + 1
                            }

                            OP_DIV -> {
                                val bi = s.sp - 1; val ai = s.sp - 2
                                if (ai < 0) throw VeloError("Operand stack underflow")
                                if (s.tags[ai] == TAG_INT && s.tags[bi] == TAG_INT) {
                                    s.prims[ai] = (s.prims[ai].toInt() / s.prims[bi].toInt()).toLong()
                                } else {
                                    NumericOps.divSlow(s, ai, bi)
                                }
                                s.sp = ai + 1
                            }

                            OP_REM -> {
                                val bi = s.sp - 1; val ai = s.sp - 2
                                if (ai < 0) throw VeloError("Operand stack underflow")
                                if (s.tags[ai] == TAG_INT && s.tags[bi] == TAG_INT) {
                                    s.prims[ai] = (s.prims[ai].toInt() % s.prims[bi].toInt()).toLong()
                                } else {
                                    NumericOps.remSlow(s, ai, bi)
                                }
                                s.sp = ai + 1
                            }

                            OP_MORE -> {
                                val bi = s.sp - 1; val ai = s.sp - 2
                                if (ai < 0) throw VeloError("Operand stack underflow")
                                val res = if (s.tags[ai] == TAG_INT && s.tags[bi] == TAG_INT) {
                                    s.prims[ai].toInt() > s.prims[bi].toInt()
                                } else {
                                    NumericOps.greaterSlow(s, ai, bi)
                                }
                                s.tags[ai] = TAG_BOOL
                                s.prims[ai] = if (res) 1L else 0L
                                s.sp = ai + 1
                            }

                            OP_EQUALS -> {
                                val bi = s.sp - 1; val ai = s.sp - 2
                                if (ai < 0) throw VeloError("Operand stack underflow")
                                if (s.tags[ai] == TAG_INT && s.tags[bi] == TAG_INT) {
                                    s.tags[ai] = TAG_BOOL
                                    s.prims[ai] = if (s.prims[ai].toInt() == s.prims[bi].toInt()) 1L else 0L
                                    s.sp = ai + 1
                                } else {
                                    s.pushBool(NumericOps.equalsSlots(s, dataClasses))
                                }
                            }

                            // ---- Branches & generic lexical variables ----

                            OP_IF -> {
                                if (!s.popBool()) {
                                    val skip = opA[opPc]
                                    pc += skip
                                    if (skip < 0 && (++checks and STOP_MASK) == 0 && engine.stopped.get()) {
                                        fiber.callPc[depth] = pc
                                        status = STEP_HALTED
                                        break@outer
                                    }
                                }
                            }

                            OP_MOVE -> {
                                val off = opA[opPc]
                                pc += off
                                if (off < 0 && (++checks and STOP_MASK) == 0 && engine.stopped.get()) {
                                    fiber.callPc[depth] = pc
                                    status = STEP_HALTED
                                    break@outer
                                }
                            }

                            OP_LOAD -> loadLexical(scope, opA[opPc], s)
                            OP_STORE -> storeLexical(scope, opA[opPc], s)

                            // ---- Fused arrays (hot IntArray fast path) ----

                            OP_ARR_GET1 -> {
                                val index = s.popInt()
                                val a = s.popArray()
                                if (a.kind == TAG_INT) {
                                    s.pushInt((a.backing as IntArray)[index])
                                } else {
                                    pushArrayElement(a, index, s)
                                }
                                pc = opPc + 2
                                ins++
                            }

                            OP_ARR_SET1_POP -> {
                                val index = s.popInt()
                                val a = s.popArray()
                                val vi = s.down()
                                val t = s.tags[vi]
                                if (a.kind == TAG_INT && t == TAG_INT) {
                                    (a.backing as IntArray)[index] = s.prims[vi].toInt()
                                } else {
                                    val r = if (t == TAG_REF) s.refs[vi].also { s.refs[vi] = null } else null
                                    a.setSlot(index, t, s.prims[vi], r)
                                }
                                pc = opPc + 3
                                ins += 2L
                            }

                            OP_ARRLOAD -> {
                                val count = s.popInt()
                                val index = s.popInt()
                                val a = s.popArray()
                                if (count == 1 && a.kind == TAG_INT) {
                                    s.pushInt((a.backing as IntArray)[index])
                                } else {
                                    for (k in 0 until count) pushArrayElement(a, index + k, s)
                                }
                            }

                            OP_ARRSTORE -> {
                                val count = s.popInt()
                                val index = s.popInt()
                                val a = s.popArray()
                                if (count == 1) {
                                    val vi = s.down()
                                    val t = s.tags[vi]
                                    if (a.kind == TAG_INT && t == TAG_INT) {
                                        (a.backing as IntArray)[index] = s.prims[vi].toInt()
                                    } else {
                                        val r = if (t == TAG_REF) s.refs[vi].also { s.refs[vi] = null } else null
                                        a.setSlot(index, t, s.prims[vi], r)
                                    }
                                } else {
                                    for (k in count - 1 downTo 0) {
                                        val vi = s.down()
                                        val t = s.tags[vi]
                                        val r = if (t == TAG_REF) s.refs[vi].also { s.refs[vi] = null } else null
                                        a.setSlot(index + k, t, s.prims[vi], r)
                                    }
                                }
                                s.pushRef(a)
                            }

                            OP_ARRNEW -> s.pushRef(VArray(s.popInt()))

                            OP_ARRFILL -> {
                                val vi = s.down()
                                val t = s.tags[vi]
                                val p = s.prims[vi]
                                val r = if (t == TAG_REF) s.refs[vi].also { s.refs[vi] = null } else null
                                val a = s.popArray()
                                a.fillSlot(t, p, r)
                                s.pushRef(a)
                            }

                            OP_ARRLEN -> s.pushInt(s.popArray().size)

                            // ---- Fused calls, field access, returns ----

                            OP_GET_FIELD -> {
                                val receiver = s.popRef() as? Scope
                                    ?: throw VeloError("Field receiver is not an instance")
                                loadLexical(receiver, opA[opPc], s)
                                pc = opPc + 2
                                ins += 3L
                            }

                            OP_CALL_DIRECT -> {
                                if ((++checks and STOP_MASK) == 0 && engine.stopped.get()) {
                                    fiber.callPc[depth] = opPc
                                    status = STEP_HALTED
                                    break@outer
                                }
                                val target = frames.getValue(opA[opPc])
                                val flags = opB[opPc]
                                val argc = flags and CALL_ARGC_MASK
                                val classParent = (flags and CALL_FLAG_CLASS_PARENT) != 0
                                val reverseArgs = (flags and CALL_FLAG_REVERSE_ARGS) != 0
                                val opBase = s.sp - argc
                                if (reverseArgs && argc > 1) s.reverse(opBase, s.sp)
                                val retBase = if (classParent) opBase - 1 else opBase
                                val parent = if (classParent) {
                                    s.refs[retBase] as? Scope
                                        ?: throw VeloError("Method receiver is not an instance")
                                } else if (target.usesParent) {
                                    scope
                                } else {
                                    null
                                }
                                fiber.callPc[depth] = opPc + 2
                                ins++
                                fiber.pushCall(target, parent, opBase = opBase, retBase = retBase)
                                break@frameLoop
                            }

                            OP_CALL_MEMBER -> {
                                if ((++checks and STOP_MASK) == 0 && engine.stopped.get()) {
                                    fiber.callPc[depth] = opPc
                                    status = STEP_HALTED
                                    break@outer
                                }
                                val flags = opB[opPc]
                                val argc = flags and CALL_ARGC_MASK
                                val cbRes = (flags and CALL_FLAG_CALLBACK_RESULT) != 0
                                val opBase = s.sp - argc
                                val retBase = opBase - 1
                                val receiver = s.refs[retBase] as? Scope
                                    ?: throw VeloError("Method receiver is not an instance")
                                val callable = receiver.getBoxed(opA[opPc])
                                if (argc > 1) s.reverse(opBase, s.sp)
                                fiber.callPc[depth] = opPc + 2
                                ins += 4L
                                if (dispatchCallable(fiber, callable, argc, opBase, retBase, classParent = false, cbRes = cbRes)) {
                                    status = STEP_SUSPENDED
                                    break@outer
                                }
                                break@frameLoop
                            }

                            OP_RET -> {
                                fiber.popCall()
                                break@frameLoop
                            }

                            OP_CALL -> {
                                if ((++checks and STOP_MASK) == 0 && engine.stopped.get()) {
                                    fiber.callPc[depth] = opPc
                                    status = STEP_HALTED
                                    break@outer
                                }
                                val callable = s.popRef()
                                val flags = opB[opPc]
                                val argc = flags and CALL_ARGC_MASK
                                val classParent = (flags and CALL_FLAG_CLASS_PARENT) != 0
                                val cbRes = (flags and CALL_FLAG_CALLBACK_RESULT) != 0
                                val reverseArgs = (flags and CALL_FLAG_REVERSE_ARGS) != 0
                                val opBase = s.sp - argc
                                if (reverseArgs && argc > 1) s.reverse(opBase, s.sp)
                                val retBase = if (classParent) opBase - 1 else opBase
                                fiber.callPc[depth] = pc
                                if (dispatchCallable(fiber, callable, argc, opBase, retBase, classParent, cbRes)) {
                                    status = STEP_SUSPENDED
                                    break@outer
                                }
                                break@frameLoop
                            }

                            OP_FRAME -> {
                                val target = frames.getValue(opA[opPc])
                                val captured = if (target.usesParent) scope else null
                                s.pushRef(FuncValue(target, captured, fiber.owner))
                            }

                            OP_INSTANCE -> {
                                val sc = scope!!
                                sc.classFrame = spec.num
                                s.pushRef(sc)
                            }

                            // ---- Stack & Bitwise ----

                            OP_POP -> s.drop()
                            OP_DUP -> s.dup()
                            OP_SWAP -> s.swap()
                            OP_AND -> NumericOps.bitwise(s, OP_AND)
                            OP_OR -> NumericOps.bitwise(s, OP_OR)
                            OP_XOR -> NumericOps.bitwise(s, OP_XOR)
                            OP_SHL -> NumericOps.shift(s, OP_SHL)
                            OP_SHR -> NumericOps.shift(s, OP_SHR)
                            OP_USHR -> NumericOps.shift(s, OP_USHR)

                            OP_HALT -> {
                                engine.stop()
                                status = STEP_HALTED
                                break@outer
                            }

                            // ---- Cold instructions outlined to keep the hot loop compact ----

                            else -> when (execCold(opCode, opPc, pc, spec, scope, depth, fiber)) {
                                COLD_CONTINUE -> Unit
                                COLD_SWITCH_FRAME -> break@frameLoop
                                COLD_SUSPENDED -> {
                                    status = STEP_SUSPENDED
                                    break@outer
                                }
                                COLD_RELOAD_SCOPE -> scope = fiber.callScope[depth]
                            }
                        }
                    }
                } catch (t: Throwable) {
                    fiber.callPc[depth] = pc
                    if (!fiber.unwindToHandler(t)) throw t
                }
            }
            return status
        } finally {
            engine.recordInstructions(ins)
        }
    }

    /** Outlined cold instructions (strings, conversions, interfaces, scopes, try/catch, pointers, native, actors). */
    private fun execCold(
        opCode: Int,
        opPc: Int,
        pc: Int,
        spec: FrameSpec,
        scope: Scope?,
        depth: Int,
        fiber: Fiber,
    ): Int {
        val engine = fiber.engine
        val s = fiber.stack
        when (opCode) {
            OP_ARRCOPY -> {
                val srcPos = s.popInt()
                val dstPos = s.popInt()
                val length = s.popInt()
                val src = s.popArray()
                val dst = s.popArray()
                src.copyInto(dst, srcPos, dstPos, length)
            }

            // ---- Strings & Conversions ----

            OP_STRCON -> { val b = s.popString(); val a = s.popString(); s.pushRef(a + b) }
            OP_STRLEN -> s.pushInt(s.popString().length)
            OP_STRINDEX -> { val idx = s.popInt(); val str = s.popString(); s.pushInt(str[idx].code) }
            OP_STRSUB -> {
                val start = s.popInt()
                val end = s.popInt()
                val str = s.popString()
                s.pushRef(str.substring(start, end))
            }
            OP_INTCHAR -> s.pushRef(codePointToString(s.popInt()))
            OP_NUMCONV -> NumericOps.numConv(s, (spec.rawOps[opPc] as Op.NumConv).to)
            OP_NUMSTR -> s.pushRef(NumericOps.numStr(s))
            OP_STRNUM -> NumericOps.strNum(s, (spec.rawOps[opPc] as Op.StrNum).to)
            OP_HASH -> s.pushInt(NumericOps.hashSlot(s, engine.program.dataClasses))

            // ---- Interfaces & Enums ----

            OP_CLASSID -> {
                val inst = s.popRef() as? Scope
                if (inst == null || inst.classFrame < 0) {
                    throw VeloError("Op.ClassId on a non-instance value")
                }
                s.pushInt(inst.classFrame)
            }

            OP_METHODLOAD -> {
                val op = spec.rawOps[opPc] as Op.MethodLoad
                val receiver = scope ?: throw VeloError("Method receiver is missing")
                val classFrame = receiver.findClassFrame()
                val slot = engine.program.methodTables[classFrame]?.get(op.name)
                    ?: throw VeloError("Class frame $classFrame has no method '${op.name}'")
                s.pushBoxed(receiver.getBoxed(slot))
            }

            OP_INTERFACECALL -> {
                val op = spec.rawOps[opPc] as Op.InterfaceCall
                val wrapper = s.popRef() as? FuncValue
                    ?: throw VeloError("Interface wrapper is not callable")
                val argc = op.args
                val opBase = s.sp - argc
                val retBase = opBase - 1
                when (val receiver = s.refs[retBase]) {
                    is Scope -> {
                        if (receiver.classFrame < 0) {
                            throw VeloError("Interface receiver has unsupported runtime type")
                        }
                        fiber.callPc[depth] = pc
                        fiber.pushCall(wrapper.spec, receiver, opBase = opBase, retBase = retBase)
                        return COLD_SWITCH_FRAME
                    }
                    is NativeHandle -> engine.host.callNativeByName(receiver, op, fiber)
                    else -> throw VeloError("Interface receiver has unsupported runtime type")
                }
            }

            // ---- Scopes & Try/Catch ----

            OP_SCOPE_ENTER -> {
                fiber.callScope[depth] = fiber.acquireScope(spec.opA[opPc], spec.opB[opPc], scope, spec.escapes)
                return COLD_RELOAD_SCOPE
            }

            OP_SCOPE_LEAVE -> {
                val leaving = scope ?: throw VeloError("No scope to leave")
                val parent = leaving.parent ?: throw VeloError("No scope to leave")
                if (!spec.escapes) fiber.recycleScope(leaving)
                fiber.callScope[depth] = parent
                return COLD_RELOAD_SCOPE
            }

            OP_TRY_ENTER -> {
                val handlers = fiber.callHandlers[depth]
                    ?: ArrayDeque<Handler>().also { fiber.callHandlers[depth] = it }
                handlers.addLast(Handler(pc + spec.opA[opPc], scope, s.sp))
            }

            OP_TRY_LEAVE -> fiber.callHandlers[depth]?.removeLast()

            OP_THROW -> {
                val err = s.popBoxed()
                throw VeloThrow(err, fiber.errorText(err))
            }

            // ---- Pointers ----

            OP_PTRNEW -> s.pushRef(BoxPointer(s.popBoxed()))
            OP_PTRLOAD -> {
                val ptr = s.popRef() as? VPointer ?: throw VeloError("Expected a pointer operand")
                s.pushBoxed(ptr.get())
            }
            OP_PTRSTORE -> {
                val ptr = s.popRef() as? VPointer ?: throw VeloError("Expected a pointer operand")
                ptr.set(s.popBoxed())
            }
            OP_PTRREF -> s.pushRef(ScopePointer(scope!!, spec.opA[opPc]))
            OP_PTRREFINDEX -> {
                val idx = s.popInt()
                val arr = s.popArray()
                s.pushRef(ArrayPointer(arr, idx))
            }

            // ---- Host Native Interop & Actors ----

            OP_NATIVECALL -> engine.host.callNative(spec.rawOps[opPc] as Op.NativeCall, fiber)

            OP_ACTORSPAWN -> {
                val op = spec.rawOps[opPc] as Op.ActorSpawn
                val args = ArrayList<Any?>(op.args)
                repeat(op.args) { args.add(fiber.transfer(s.popBoxed())) }
                args.reverse()
                val classSpec = engine.program.frames.getValue(op.classFrameNum)
                val parent = if (classSpec.usesParent) scope else null
                val actor = engine.spawnActor(op.className, classSpec, parent, args)
                s.pushRef(actor)
            }

            OP_ACTORCALL -> {
                val op = spec.rawOps[opPc] as Op.ActorCall
                val args = ArrayList<Any?>(op.args)
                repeat(op.args) { args.add(fiber.transfer(s.popBoxed())) }
                args.reverse()
                val actor = s.popRef() as? ActorRef ?: throw VeloError("Actor receiver is missing")
                s.pushRef(actor.call(op.methodVarIndex, args))
            }

            OP_FUTUREAWAIT -> {
                val future = s.popRef() as? VFuture ?: throw VeloError("Value is not a future")
                fiber.callPc[depth] = pc
                if (awaitFuture(fiber, future)) return COLD_SUSPENDED
            }

            else -> throw VeloError("Unknown opcode 0x${opCode.toString(16)}")
        }
        return COLD_CONTINUE
    }

    private fun incLocalSlow(sc: Scope, slot: Int, delta: Int, s: ValueStack) {
        val t = sc.tags[slot]
        if (t == TAG_UNINIT) throw VeloError("Variable ${sc.base + slot} is not initialized")
        s.pushSlot(t, sc.prims[slot], if (t == TAG_REF) sc.refs!![slot] else null)
        s.pushInt(delta)
        val bi = s.sp - 1
        val ai = s.sp - 2
        NumericOps.addSlow(s, ai, bi)
        s.sp = ai + 1
        val i = s.down()
        val rt = s.tags[i]
        val rp = s.prims[i]
        val rr = if (rt == TAG_REF) s.refs[i].also { s.refs[i] = null } else null
        sc.setLocal(slot, rt, rp, rr)
    }

    private fun loadLexical(scope0: Scope?, index: Int, s: ValueStack) {
        var sc = scope0
        while (sc != null) {
            val k = index - sc.base
            if (k >= 0 && k < sc.slotCount) {
                val t = sc.tags[k]
                if (t != TAG_UNINIT) {
                    s.pushSlot(t, sc.prims[k], if (t == TAG_REF) sc.refs!![k] else null)
                    return
                }
            }
            sc = sc.parent
        }
        throw VeloError("Variable $index is not initialized")
    }

    private fun storeLexical(scope0: Scope?, index: Int, s: ValueStack) {
        val i = s.down()
        val t = s.tags[i]
        val p = s.prims[i]
        val r = if (t == TAG_REF) s.refs[i].also { s.refs[i] = null } else null
        var sc = scope0
        while (sc != null) {
            val k = index - sc.base
            if (k >= 0 && k < sc.slotCount) {
                sc.setLocal(k, t, p, r)
                return
            }
            sc = sc.parent
        }
        throw VeloError("Variable $index is not in scope")
    }

    @Suppress("UNCHECKED_CAST")
    private fun pushArrayElement(a: VArray, index: Int, s: ValueStack) {
        a.checkBounds(index)
        when (a.kind) {
            TAG_UNINIT -> throw unassignedElement(index)
            TAG_INT -> s.pushInt((a.backing as IntArray)[index])
            TAG_LONG -> s.pushLong((a.backing as LongArray)[index])
            TAG_FLOAT -> s.pushFloat((a.backing as FloatArray)[index])
            TAG_BYTE -> s.pushByte((a.backing as ByteArray)[index])
            TAG_BOOL -> s.pushBool((a.backing as BooleanArray)[index])
            else -> s.pushBoxed((a.backing as Array<Any?>)[index] ?: throw unassignedElement(index))
        }
    }

    /**
     * Dispatch a local [FuncValue] or a cross-actor [CallbackValue].
     * Returns `true` if [fiber] parked on a future ([STEP_SUSPENDED]).
     */
    private fun dispatchCallable(
        fiber: Fiber,
        callable: Any?,
        argc: Int,
        opBase: Int,
        retBase: Int,
        classParent: Boolean,
        cbRes: Boolean,
    ): Boolean {
        val s = fiber.stack
        if (callable is CallbackValue && callable.func.owner !== fiber.owner) {
            val args = ArrayList<Any?>(argc)
            for (k in 0 until argc) {
                val idx = opBase + k
                val t = s.tags[idx]
                args.add(fiber.transfer(boxSlot(t, s.prims[idx], if (t == TAG_REF) s.refs[idx] else null)))
            }
            s.rewind(retBase)
            val future = fiber.engine.invokeCallback(callable.func, args, fatalOnError = !cbRes)
            return if (cbRes) awaitFuture(fiber, future) else false
        }
        val fn = when (callable) {
            is FuncValue -> callable
            is CallbackValue -> callable.func
            else -> throw VeloError("Value is not callable")
        }
        val parent = if (classParent) {
            s.refs[retBase] as? Scope ?: throw VeloError("Method receiver is not an instance")
        } else {
            fn.captured
        }
        fiber.pushCall(fn.spec, parent, opBase = opBase, retBase = retBase)
        return false
    }

    /**
     * Unwrap [future] onto [fiber]'s stack if ready; otherwise park [fiber]
     * cooperatively (returns `true`) or wait synchronously when nested.
     */
    private fun awaitFuture(fiber: Fiber, future: VFuture): Boolean {
        if (future.isDone()) {
            // Drain any callbacks already queued onto main before resuming past await.
            if (fiber.owner.isMain && !fiber.canSuspend) {
                while (fiber.engine.drainMainOne()) Unit
            }
            fiber.stack.pushBoxed(future.result())
            return false
        }
        if (fiber.canSuspend) {
            fiber.parkedFuture = future
            return true
        }
        val value = if (fiber.owner.isMain) {
            future.awaitPumping(fiber.engine::drainMainOne)
        } else {
            future.awaitBlocking()
        }
        fiber.stack.pushBoxed(value)
        return false
    }
}
