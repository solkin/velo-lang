package vm3

import core.ClassMethodsInfo
import core.DataClassInfo
import core.NullPtr
import core.Op
import core.SerializedFrame
import core.SerializedProgram

/**
 * Decoded, verified, and load-time optimized bytecode frame.
 *
 * All hot operands live in flat primitive arrays (`code`, `opA`, `opB`,
 * `constTag`, `constPrim`, `constRef`) so the interpreter loop never chases
 * [Op] objects or runs runtime type checks on constants. Cold structured ops
 * (`NativeCall`, `InterfaceCall`, `ActorSpawn`, `MethodLoad`, `NumConv`,
 * `StrNum`) remain accessible via [rawOps].
 */
internal class FrameSpec(
    @JvmField val num: Int,
    @JvmField val base: Int,
    @JvmField val slotCount: Int,
    @JvmField val rawOps: Array<Op>,
    @JvmField val code: IntArray,
    @JvmField val opA: IntArray,
    @JvmField val opB: IntArray,
    @JvmField val constTag: ByteArray,
    @JvmField val constPrim: LongArray,
    @JvmField val constRef: Array<Any?>,
    @JvmField val hasScopeEnter: Boolean,
    @JvmField val hasInstance: Boolean,
    @JvmField val usesParent: Boolean,
    @JvmField val escapes: Boolean,
) {
    /**
     * A frame with zero locals and no `Op.Instance` (e.g. a small method or
     * dispatch wrapper) needs no [Scope] allocation at all — it simply runs
     * directly in its lexical parent scope.
     */
    @JvmField val needsScope: Boolean = slotCount > 0 || hasInstance || hasScopeEnter
}

/**
 * Verified and load-time compiled representation of a [SerializedProgram].
 * Portable across every host target (JVM, Android, Web/WASM, iOS/Swift).
 */
internal class CompiledProgram(
    val frames: Map<Int, FrameSpec>,
    val dataClasses: Map<Int, DataClassInfo>,
    val dataClassesByName: Map<String, DataClassInfo>,
    val methodTables: Map<Int, Map<String, Int>>,
    val errorClassFrameNum: Int?,
) {
    val entryFrame: FrameSpec = frames.getValue(ENTRY_FRAME)

    companion object {
        const val ENTRY_FRAME = 0
    }
}

/**
 * Validates a [SerializedProgram] against the `.vbc` contract, computes
 * inter-procedural free-variable / escape sets, and lowers every frame into
 * a flat optimized [FrameSpec].
 */
internal object ProgramLoader {

    fun load(program: SerializedProgram, nativeParamCounts: IntArray): CompiledProgram {
        verifyMetadata(program)
        val rawByNum = program.frames.associateBy { it.num }
        require(rawByNum.containsKey(CompiledProgram.ENTRY_FRAME)) { "Program has no entry frame 0" }
        verifyFrames(program.frames, rawByNum, nativeParamCounts)

        // Compute per-frame dense local ranges [base, base + slotCount).
        val bases = HashMap<Int, Int>(program.frames.size * 2)
        val counts = HashMap<Int, Int>(program.frames.size * 2)
        for (f in program.frames) {
            if (f.vars.isEmpty()) {
                bases[f.num] = 0
                counts[f.num] = 0
            } else {
                val lo = f.vars.min()
                val hi = f.vars.max()
                bases[f.num] = lo
                counts[f.num] = hi - lo + 1
            }
        }

        // Fixed-point free-variable analysis: determines which frames actually
        // read/write outside their own local range (or run MethodLoad).
        val freeVars = HashMap<Int, MutableSet<Int>>(program.frames.size * 2)
        val dynamicParent = HashMap<Int, Boolean>(program.frames.size * 2)
        for (f in program.frames) {
            val lo = bases.getValue(f.num)
            val hi = lo + counts.getValue(f.num)
            val free = HashSet<Int>()
            var dyn = false
            for (op in f.ops) {
                when (op) {
                    is Op.Load -> if (op.index < lo || op.index >= hi) free += op.index
                    is Op.Store -> if (op.index < lo || op.index >= hi) free += op.index
                    is Op.PtrRef -> if (op.varIndex < lo || op.varIndex >= hi) free += op.varIndex
                    is Op.MethodLoad -> dyn = true
                    else -> Unit
                }
            }
            freeVars[f.num] = free
            dynamicParent[f.num] = dyn
        }

        var changed = true
        while (changed) {
            changed = false
            for (f in program.frames) {
                val lo = bases.getValue(f.num)
                val hi = lo + counts.getValue(f.num)
                val free = freeVars.getValue(f.num)
                val ops = f.ops
                for (i in ops.indices) {
                    val targetNum = when (val op = ops[i]) {
                        is Op.Frame -> {
                            // A frame immediately consumed by a classParent Call or InterfaceCall
                            // receives the receiver's scope as parent, never the caller's scope.
                            val next = ops.getOrNull(i + 1)
                            val receiverScoped = (next is Op.Call && next.classParent) || next is Op.InterfaceCall
                            if (receiverScoped) -1 else op.num
                        }
                        is Op.ActorSpawn -> op.classFrameNum
                        else -> -1
                    }
                    if (targetNum < 0) continue
                    for (v in freeVars.getValue(targetNum)) {
                        if ((v < lo || v >= hi) && free.add(v)) changed = true
                    }
                    if (dynamicParent.getValue(targetNum) && !dynamicParent.getValue(f.num)) {
                        dynamicParent[f.num] = true
                        changed = true
                    }
                }
            }
        }

        val usesParent = program.frames.associate { f ->
            f.num to (freeVars.getValue(f.num).isNotEmpty() || dynamicParent.getValue(f.num))
        }

        // Fixed-point escape analysis: a frame's scope escapes if the frame
        // materialises an instance, takes a variable pointer, creates a real
        // (unfused) closure or actor that reads its parent, or directly calls
        // a frame that both uses and escapes its parent chain.
        val escapesMap = HashMap<Int, Boolean>(program.frames.size * 2)
        val jumpTargetsByFrame = HashMap<Int, IntArray>(program.frames.size * 2)
        for (f in program.frames) {
            val n = f.ops.size
            val targets = IntArray(n)
            for (i in 0 until n) {
                val t = when (val op = f.ops[i]) {
                    is Op.If -> i + 1 + op.elseSkip
                    is Op.Move -> i + 1 + op.count
                    is Op.TryEnter -> i + 1 + op.catchOffset
                    else -> -1
                }
                if (t in 0 until n) targets[t]++
            }
            jumpTargetsByFrame[f.num] = targets

            var esc = false
            for (i in 0 until n) {
                when (val op = f.ops[i]) {
                    is Op.Instance, is Op.PtrRef -> esc = true
                    is Op.ActorSpawn -> if (usesParent.getValue(op.classFrameNum)) esc = true
                    is Op.Frame -> {
                        val next = f.ops.getOrNull(i + 1)
                        val isFusedCall = i + 1 < n && targets[i + 1] == 0 && next is Op.Call
                        val isInterfaceWrapper = i + 1 < n && targets[i + 1] == 0 && next is Op.InterfaceCall
                        if (!isFusedCall && !isInterfaceWrapper && usesParent.getValue(op.num)) {
                            esc = true
                        }
                    }
                    else -> Unit
                }
            }
            escapesMap[f.num] = esc
        }

        var escChanged = true
        while (escChanged) {
            escChanged = false
            for (f in program.frames) {
                if (escapesMap.getValue(f.num)) continue
                val ops = f.ops
                val targets = jumpTargetsByFrame.getValue(f.num)
                for (i in ops.indices) {
                    val op = ops[i]
                    if (op is Op.Frame && i + 1 < ops.size && targets[i + 1] == 0) {
                        val next = ops[i + 1]
                        if (next is Op.Call && !next.classParent &&
                            usesParent.getValue(op.num) && escapesMap.getValue(op.num)
                        ) {
                            escapesMap[f.num] = true
                            escChanged = true
                            break
                        }
                    }
                }
            }
        }

        // Compile each frame into flat arrays with basic-block-safe fusion.
        val specs = HashMap<Int, FrameSpec>(program.frames.size * 2)
        for (f in program.frames) {
            specs[f.num] = compileFrame(
                frame = f,
                base = bases.getValue(f.num),
                slotCount = counts.getValue(f.num),
                usesParent = usesParent.getValue(f.num),
                escapes = escapesMap.getValue(f.num),
                targets = jumpTargetsByFrame.getValue(f.num),
                rawByNum = rawByNum,
            )
        }

        val dataClasses = program.dataClasses.associateBy { it.frameNum }
        val dataClassesByName = program.dataClasses.associateBy { it.name }
        val methodTables = program.classMethods.associate { info: ClassMethodsInfo ->
            info.frameNum to info.methods.associate { it.name to it.index }
        }
        return CompiledProgram(
            frames = specs,
            dataClasses = dataClasses,
            dataClassesByName = dataClassesByName,
            methodTables = methodTables,
            errorClassFrameNum = dataClassesByName["Error"]?.frameNum,
        )
    }

    private fun verifyMetadata(program: SerializedProgram) {
        require(program.frames.map { it.num }.toSet().size == program.frames.size) { "Duplicate frame number" }
        require(program.dataClasses.map { it.frameNum }.toSet().size == program.dataClasses.size) {
            "Duplicate data-class frame"
        }
        require(program.dataClasses.map { it.name }.toSet().size == program.dataClasses.size) {
            "Duplicate data-class name"
        }
        require(program.classMethods.map { it.frameNum }.toSet().size == program.classMethods.size) {
            "Duplicate class method table"
        }
        for (table in program.classMethods) {
            require(table.methods.map { it.name }.toSet().size == table.methods.size) {
                "Duplicate method in class frame ${table.frameNum}"
            }
        }
    }

    private fun verifyFrames(
        frames: List<SerializedFrame>,
        byNum: Map<Int, SerializedFrame>,
        nativeParamCounts: IntArray,
    ) {
        for (frame in frames) {
            require(frame.vars.toSet().size == frame.vars.size) { "Frame ${frame.num} has duplicate variables" }
            val size = frame.ops.size.toLong()
            for ((index, op) in frame.ops.withIndex()) when (op) {
                is Op.Frame -> require(byNum.containsKey(op.num)) {
                    "Frame ${frame.num} references missing frame ${op.num}"
                }
                is Op.NativeCall -> {
                    require(op.poolIndex in nativeParamCounts.indices) {
                        "Frame ${frame.num} references missing native ${op.poolIndex}"
                    }
                    require(op.args.size == nativeParamCounts[op.poolIndex]) {
                        "Frame ${frame.num} passes ${op.args.size} arguments to native ${op.poolIndex}, " +
                            "expected ${nativeParamCounts[op.poolIndex]}"
                    }
                }
                is Op.ActorSpawn -> {
                    require(byNum.containsKey(op.classFrameNum)) {
                        "Frame ${frame.num} references missing actor frame ${op.classFrameNum}"
                    }
                    require(op.args >= 0) { "Frame ${frame.num} has negative actor constructor arity" }
                }
                is Op.If -> requireJump(frame.num, size, index, op.elseSkip)
                is Op.Move -> requireJump(frame.num, size, index, op.count)
                is Op.TryEnter -> requireJump(frame.num, size, index, op.catchOffset)
                is Op.Call -> require(op.args >= 0) { "Frame ${frame.num} has negative call arity" }
                is Op.InterfaceCall -> require(op.args >= 0) { "Frame ${frame.num} has negative interface arity" }
                is Op.ActorCall -> require(op.args >= 0) { "Frame ${frame.num} has negative actor arity" }
                is Op.ScopeEnter -> require(op.count >= 0) { "Frame ${frame.num} has negative scope size" }
                else -> Unit
            }
        }
    }

    private fun requireJump(frameNum: Int, size: Long, index: Int, offset: Int) {
        val target = index.toLong() + 1L + offset.toLong()
        require(target in 0L..size) { "Frame $frameNum jumps outside its code: $index -> $target" }
    }

    private fun compileFrame(
        frame: SerializedFrame,
        base: Int,
        slotCount: Int,
        usesParent: Boolean,
        escapes: Boolean,
        targets: IntArray,
        rawByNum: Map<Int, SerializedFrame>,
    ): FrameSpec {
        val rawOps = frame.ops.toTypedArray()
        val n = rawOps.size
        val code = IntArray(n) { rawOps[it].opcode }
        val opA = IntArray(n)
        val opB = IntArray(n)
        val constTag = ByteArray(n)
        val constPrim = LongArray(n)
        val constRef = arrayOfNulls<Any?>(n)

        var hasScopeEnter = false
        var hasInstance = false

        // Pass 1: decode single-op operands and pre-decode Push constants.
        for (i in 0 until n) {
            when (val op = rawOps[i]) {
                is Op.Load -> opA[i] = op.index
                is Op.Store -> opA[i] = op.index
                is Op.If -> opA[i] = op.elseSkip
                is Op.Move -> opA[i] = op.count
                is Op.TryEnter -> opA[i] = op.catchOffset
                is Op.ScopeEnter -> {
                    hasScopeEnter = true
                    opA[i] = op.base
                    opB[i] = op.count
                }
                is Op.Instance -> hasInstance = true
                is Op.PtrRef -> opA[i] = op.varIndex
                is Op.Frame -> opA[i] = op.num
                is Op.Call -> opB[i] = packCallFlags(op.args, op.classParent, op.callbackResult, op.reverseArgs)
                is Op.Push -> {
                    code[i] = OP_PUSH_CONST
                    val v = if (op.value === NullPtr) NullPointer else op.value
                    val t = tagOf(v)
                    constTag[i] = t
                    constPrim[i] = primBitsOf(v)
                    constRef[i] = if (t == TAG_REF) v else null
                }
                else -> Unit
            }
        }

        // Pass 2: specialize own-frame Load/Store to O(1) OP_LOAD_LOCAL/OP_STORE_LOCAL
        // whenever no ScopeEnter can dynamically shadow the current scope.
        if (!hasScopeEnter && slotCount > 0) {
            val hi = base + slotCount
            for (i in 0 until n) {
                val c = code[i]
                if (c == OP_LOAD) {
                    val idx = opA[i]
                    if (idx in base until hi) {
                        code[i] = OP_LOAD_LOCAL
                        opA[i] = idx - base
                    }
                } else if (c == OP_STORE) {
                    val idx = opA[i]
                    if (idx in base until hi) {
                        code[i] = OP_STORE_LOCAL
                        opA[i] = idx - base
                    }
                }
            }
        }

        // Pass 3: basic-block-safe peephole fusion.
        var i = 0
        while (i < n) {
            // 3a. Fuse `LoadLocal(s); Push(int k); Add; StoreLocal(s)` -> OP_INC_LOCAL
            if (i + 3 < n &&
                code[i] == OP_LOAD_LOCAL &&
                targets[i + 1] == 0 && code[i + 1] == OP_PUSH_CONST && constTag[i + 1] == TAG_INT &&
                targets[i + 2] == 0 && code[i + 2] == OP_ADD &&
                targets[i + 3] == 0 && code[i + 3] == OP_STORE_LOCAL && opA[i + 3] == opA[i]
            ) {
                code[i] = OP_INC_LOCAL
                opB[i] = constPrim[i + 1].toInt()
                i += 4
                continue
            }

            // 3b. Fuse negated compare-and-branch before plain 2-op compare-and-branch:
            //   `More; If(2); Push(false); Move(1); Push(true); If(skip)` -> OP_LE_IF
            //   `Equals; If(2); Push(false); Move(1); Push(true); If(skip)` -> OP_NE_IF
            if (code[i] == OP_MORE && isNegatedIfTail(code, opA, constTag, constPrim, targets, i + 1, n)) {
                code[i] = OP_LE_IF
                opA[i] = opA[i + 5]
                i += 6
                continue
            }
            if (code[i] == OP_EQUALS && isNegatedIfTail(code, opA, constTag, constPrim, targets, i + 1, n)) {
                code[i] = OP_NE_IF
                opA[i] = opA[i + 5]
                i += 6
                continue
            }

            // 3c. Fuse `More; If(skip)` -> OP_GT_IF and `Equals; If(skip)` -> OP_EQ_IF
            if (i + 1 < n && targets[i + 1] == 0 && code[i + 1] == OP_IF) {
                if (code[i] == OP_MORE) {
                    code[i] = OP_GT_IF
                    opA[i] = opA[i + 1]
                    i += 2
                    continue
                }
                if (code[i] == OP_EQUALS) {
                    code[i] = OP_EQ_IF
                    opA[i] = opA[i + 1]
                    i += 2
                    continue
                }
            }

            // 3d. Fuse swapped compare-and-branch (`>=` before `<`):
            //   `Swap; More; If(2); Push(false); Move(1); Push(true); If(skip)` -> OP_GE_IF
            //   `Swap; More; If(skip)` -> OP_LT_IF
            if (code[i] == OP_SWAP && i + 1 < n && targets[i + 1] == 0 && code[i + 1] == OP_MORE) {
                if (isNegatedIfTail(code, opA, constTag, constPrim, targets, i + 2, n)) {
                    code[i] = OP_GE_IF
                    opA[i] = opA[i + 6]
                    i += 7
                    continue
                }
                if (i + 2 < n && targets[i + 2] == 0 && code[i + 2] == OP_IF) {
                    code[i] = OP_LT_IF
                    opA[i] = opA[i + 2]
                    i += 3
                    continue
                }
            }

            // 3e. Fuse single-element array ops:
            //   `Push(int 1); ArrStore; Pop` -> OP_ARR_SET1_POP
            //   `Push(int 1); ArrLoad` -> OP_ARR_GET1
            if (code[i] == OP_PUSH_CONST && constTag[i] == TAG_INT && constPrim[i] == 1L &&
                i + 1 < n && targets[i + 1] == 0
            ) {
                if (code[i + 1] == OP_ARRSTORE && i + 2 < n && targets[i + 2] == 0 && code[i + 2] == OP_POP) {
                    code[i] = OP_ARR_SET1_POP
                    i += 3
                    continue
                }
                if (code[i + 1] == OP_ARRLOAD) {
                    code[i] = OP_ARR_GET1
                    i += 2
                    continue
                }
            }

            // 3f. Fuse `Frame(target); Call(...)` -> OP_GET_FIELD / OP_CALL_MEMBER / OP_CALL_DIRECT
            if (code[i] == OP_FRAME && i + 1 < n && targets[i + 1] == 0 && code[i + 1] == OP_CALL) {
                val targetNum = opA[i]
                val callOp = rawOps[i + 1] as Op.Call
                val targetRaw = rawByNum.getValue(targetNum)
                if (callOp.classParent && !callOp.callbackResult && !callOp.reverseArgs && targetRaw.vars.isEmpty()) {
                    val tOps = targetRaw.ops
                    // Field getter wrapper: [Op.Load(varIdx), Op.Ret]
                    if (callOp.args == 0 && tOps.size == 2 && tOps[0] is Op.Load && tOps[1] === Op.Ret) {
                        code[i] = OP_GET_FIELD
                        opA[i] = (tOps[0] as Op.Load).index
                        i += 2
                        continue
                    }
                    // Method call wrapper: [Op.Load(varIdx), Op.Call(argc, reverseArgs=true), Op.Ret]
                    if (tOps.size == 3 &&
                        tOps[0] is Op.Load &&
                        tOps[1] is Op.Call &&
                        tOps[2] === Op.Ret
                    ) {
                        val inner = tOps[1] as Op.Call
                        if (inner.args == callOp.args && !inner.classParent && inner.reverseArgs) {
                            code[i] = OP_CALL_MEMBER
                            opA[i] = (tOps[0] as Op.Load).index
                            opB[i] = packCallFlags(inner.args, callbackResult = inner.callbackResult)
                            i += 2
                            continue
                        }
                    }
                }
                // General direct call (no FuncValue allocation).
                code[i] = OP_CALL_DIRECT
                opB[i] = opB[i + 1]
                i += 2
                continue
            }
            i++
        }

        return FrameSpec(
            num = frame.num,
            base = base,
            slotCount = slotCount,
            rawOps = rawOps,
            code = code,
            opA = opA,
            opB = opB,
            constTag = constTag,
            constPrim = constPrim,
            constRef = constRef,
            hasScopeEnter = hasScopeEnter,
            hasInstance = hasInstance,
            usesParent = usesParent,
            escapes = escapes,
        )
    }

    /**
     * Match the 5-op boolean-negation + branch tail emitted for `<=`, `>=`, `!=`:
     *   `idx+0`: `If(2)`         (0 incoming jumps)
     *   `idx+1`: `Push(false)`   (0 incoming jumps)
     *   `idx+2`: `Move(1)`       (0 incoming jumps)
     *   `idx+3`: `Push(true)`    (exactly 1 incoming jump — from `idx+0`)
     *   `idx+4`: `If(skip)`      (exactly 1 incoming jump — from `idx+2`)
     */
    private fun isNegatedIfTail(
        code: IntArray,
        opA: IntArray,
        constTag: ByteArray,
        constPrim: LongArray,
        targets: IntArray,
        idx: Int,
        n: Int,
    ): Boolean = idx + 4 < n &&
        targets[idx] == 0 && code[idx] == OP_IF && opA[idx] == 2 &&
        targets[idx + 1] == 0 && code[idx + 1] == OP_PUSH_CONST && constTag[idx + 1] == TAG_BOOL && constPrim[idx + 1] == 0L &&
        targets[idx + 2] == 0 && code[idx + 2] == OP_MOVE && opA[idx + 2] == 1 &&
        targets[idx + 3] == 1 && code[idx + 3] == OP_PUSH_CONST && constTag[idx + 3] == TAG_BOOL && constPrim[idx + 3] != 0L &&
        targets[idx + 4] == 1 && code[idx + 4] == OP_IF
}
