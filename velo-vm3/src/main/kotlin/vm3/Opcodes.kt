package vm3

/**
 * Opcode constants for the Velo `.vbc` instruction set (0x00..0xFF) plus
 * load-time specialized/fused internal instructions (0x100+).
 *
 * Kept as `const val` so the interpreter's `when` compiles to a JVM
 * `tableswitch` (and ports 1:1 to a C/Swift/TypeScript `switch`).
 */
internal const val OP_AND = 0x02
internal const val OP_ARRNEW = 0x03
internal const val OP_ARRLOAD = 0x04
internal const val OP_ARRLEN = 0x05
internal const val OP_ARRSTORE = 0x08
internal const val OP_CALL = 0x09
internal const val OP_DIV = 0x0b
internal const val OP_POP = 0x0c
internal const val OP_DUP = 0x0d
internal const val OP_EQUALS = 0x0e
internal const val OP_LOAD = 0x0f
internal const val OP_HALT = 0x11
internal const val OP_IF = 0x12
internal const val OP_INTCHAR = 0x14
internal const val OP_FRAME = 0x18
internal const val OP_METHODLOAD = 0x19
internal const val OP_SUB = 0x1a
internal const val OP_MORE = 0x1b
internal const val OP_INTERFACECALL = 0x1c
internal const val OP_MOVE = 0x1d
internal const val OP_MUL = 0x1e
internal const val OP_OR = 0x21
internal const val OP_SCOPE_ENTER = 0x22
internal const val OP_SCOPE_LEAVE = 0x23
internal const val OP_TRY_ENTER = 0x24
internal const val OP_TRY_LEAVE = 0x25
internal const val OP_ADD = 0x26
internal const val OP_THROW = 0x27
internal const val OP_PUSH = 0x29
internal const val OP_REM = 0x2a
internal const val OP_RET = 0x2b
internal const val OP_STORE = 0x2d
internal const val OP_STRCON = 0x2e
internal const val OP_STRINDEX = 0x2f
internal const val OP_STRLEN = 0x30
internal const val OP_ARRCOPY = 0x32
internal const val OP_STRSUB = 0x33
internal const val OP_SWAP = 0x34
internal const val OP_XOR = 0x35
internal const val OP_INSTANCE = 0x42
internal const val OP_NATIVECALL = 0x43
internal const val OP_SHL = 0x46
internal const val OP_SHR = 0x47
internal const val OP_HASH = 0x48
internal const val OP_PTRNEW = 0x50
internal const val OP_PTRLOAD = 0x51
internal const val OP_PTRSTORE = 0x52
internal const val OP_PTRREF = 0x53
internal const val OP_PTRREFINDEX = 0x54
internal const val OP_ACTORSPAWN = 0x60
internal const val OP_ACTORCALL = 0x61
internal const val OP_FUTUREAWAIT = 0x62
internal const val OP_NUMCONV = 0x63
internal const val OP_NUMSTR = 0x64
internal const val OP_STRNUM = 0x65
internal const val OP_USHR = 0x66
internal const val OP_CLASSID = 0x67
internal const val OP_ARRFILL = 0x68

// ---- Load-time specialized & fused internal opcodes (never serialized) ----

/** Direct O(1) load of slot `opA` from the current frame's own scope. */
internal const val OP_LOAD_LOCAL = 0x100

/** Direct O(1) store of slot `opA` into the current frame's own scope. */
internal const val OP_STORE_LOCAL = 0x101

/** Push pre-decoded constant `(constTag[pc], constPrim[pc], constRef[pc])`. */
internal const val OP_PUSH_CONST = 0x102

/** Fused `More; If(skip)`: compare top two numbers, branch on false by `opA`. */
internal const val OP_GT_IF = 0x103

/** Fused `Equals; If(skip)`: compare top two values, branch on false by `opA`. */
internal const val OP_EQ_IF = 0x104

/** Fused `LoadLocal(slot); Push(int delta); Add; StoreLocal(slot)`: `opA = slot`, `opB = delta`. */
internal const val OP_INC_LOCAL = 0x105

/**
 * Fused `Frame(targetFrame); Call(argc, flags)`: direct call without allocating
 * a transient `FuncValue`. `opA = targetFrame`, `opB = packedCallFlags(argc, ...)`.
 */
internal const val OP_CALL_DIRECT = 0x106

/**
 * Fused `Frame(getter); Call(0, classParent=true)` where `getter` is
 * `[Load(varIndex), Ret]` with no locals: `opA = varIndex`.
 */
internal const val OP_GET_FIELD = 0x107

/**
 * Fused `Frame(wrapper); Call(argc, classParent=true)` where `wrapper` is
 * `[Load(varIndex), Call(argc, reverseArgs=true, callbackResult), Ret]` with
 * no locals: `opA = varIndex`, `opB = packedCallFlags(argc, ...)`.
 */
internal const val OP_CALL_MEMBER = 0x108

/** Fused `Swap; More; If(skip)`: compare `a < b` (i.e. `b > a`), skip `opA` on false. */
internal const val OP_LT_IF = 0x109

/** Fused `More; If(2); Push(false); Move(1); Push(true); If(skip)`: compare `!(a > b)`, skip `opA` on false. */
internal const val OP_LE_IF = 0x10a

/** Fused `Swap; More; If(2); Push(false); Move(1); Push(true); If(skip)`: compare `!(b > a)`, skip `opA` on false. */
internal const val OP_GE_IF = 0x10b

/** Fused `Equals; If(2); Push(false); Move(1); Push(true); If(skip)`: compare `!(a == b)`, skip `opA` on false. */
internal const val OP_NE_IF = 0x10c

/** Fused `Push(int 1); ArrLoad`: load a single element `[array, index] -> [elem]`. */
internal const val OP_ARR_GET1 = 0x10d

/** Fused `Push(int 1); ArrStore; Pop`: store a single element and drop array `[value, array, index] -> []`. */
internal const val OP_ARR_SET1_POP = 0x10e

// Bit packing for `opB` of OP_CALL_DIRECT and OP_CALL_MEMBER.
internal const val CALL_FLAG_CLASS_PARENT = 1 shl 24
internal const val CALL_FLAG_CALLBACK_RESULT = 1 shl 25
internal const val CALL_FLAG_REVERSE_ARGS = 1 shl 26
internal const val CALL_ARGC_MASK = 0x00FF_FFFF

internal fun packCallFlags(
    argc: Int,
    classParent: Boolean = false,
    callbackResult: Boolean = false,
    reverseArgs: Boolean = false,
): Int {
    var bits = argc and CALL_ARGC_MASK
    if (classParent) bits = bits or CALL_FLAG_CLASS_PARENT
    if (callbackResult) bits = bits or CALL_FLAG_CALLBACK_RESULT
    if (reverseArgs) bits = bits or CALL_FLAG_REVERSE_ARGS
    return bits
}
