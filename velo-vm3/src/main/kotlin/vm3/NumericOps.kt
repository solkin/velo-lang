package vm3

import core.DataClassInfo
import core.Hashing
import core.VmType

/**
 * Numeric promotion, bitwise/shift ops, structural equality and pinned
 * cross-platform hashing.
 *
 * The hot `Int + Int` / `Int > Int` paths live inline in [Interpreter];
 * mixed-width, `Long`, `Float`, `Byte`, array and `data class` paths route
 * through here.
 */
internal object NumericOps {

    private fun kindRank(tag: Byte): Int = when (tag) {
        TAG_INT, TAG_BYTE -> 1
        TAG_LONG -> 2
        TAG_FLOAT -> 3
        else -> throw VeloError("Numeric operand required")
    }

    fun isNumericTag(tag: Byte): Boolean =
        tag == TAG_INT || tag == TAG_LONG || tag == TAG_FLOAT || tag == TAG_BYTE

    fun addSlow(s: ValueStack, ai: Int, bi: Int) {
        val ta = s.tags[ai]
        val tb = s.tags[bi]
        if (ta == tb) {
            when (ta) {
                TAG_FLOAT -> {
                    s.prims[ai] = (Float.fromBits(s.prims[ai].toInt()) + Float.fromBits(s.prims[bi].toInt())).toRawBits().toLong()
                    return
                }
                TAG_LONG -> {
                    s.prims[ai] = s.prims[ai] + s.prims[bi]
                    return
                }
                TAG_BYTE -> {
                    s.tags[ai] = TAG_INT
                    s.prims[ai] = (s.prims[ai].toInt() + s.prims[bi].toInt()).toLong()
                    return
                }
            }
        }
        when (maxOf(kindRank(ta), kindRank(tb))) {
            1 -> s.setInt(ai, s.slotInt(ai) + s.slotInt(bi))
            2 -> s.setLong(ai, s.slotLong(ai) + s.slotLong(bi))
            else -> s.setFloat(ai, s.slotFloat(ai) + s.slotFloat(bi))
        }
    }

    fun subSlow(s: ValueStack, ai: Int, bi: Int) {
        val ta = s.tags[ai]
        val tb = s.tags[bi]
        if (ta == tb) {
            when (ta) {
                TAG_FLOAT -> {
                    s.prims[ai] = (Float.fromBits(s.prims[ai].toInt()) - Float.fromBits(s.prims[bi].toInt())).toRawBits().toLong()
                    return
                }
                TAG_LONG -> {
                    s.prims[ai] = s.prims[ai] - s.prims[bi]
                    return
                }
                TAG_BYTE -> {
                    s.tags[ai] = TAG_INT
                    s.prims[ai] = (s.prims[ai].toInt() - s.prims[bi].toInt()).toLong()
                    return
                }
            }
        }
        when (maxOf(kindRank(ta), kindRank(tb))) {
            1 -> s.setInt(ai, s.slotInt(ai) - s.slotInt(bi))
            2 -> s.setLong(ai, s.slotLong(ai) - s.slotLong(bi))
            else -> s.setFloat(ai, s.slotFloat(ai) - s.slotFloat(bi))
        }
    }

    fun mulSlow(s: ValueStack, ai: Int, bi: Int) {
        val ta = s.tags[ai]
        val tb = s.tags[bi]
        if (ta == tb) {
            when (ta) {
                TAG_FLOAT -> {
                    s.prims[ai] = (Float.fromBits(s.prims[ai].toInt()) * Float.fromBits(s.prims[bi].toInt())).toRawBits().toLong()
                    return
                }
                TAG_LONG -> {
                    s.prims[ai] = s.prims[ai] * s.prims[bi]
                    return
                }
                TAG_BYTE -> {
                    s.tags[ai] = TAG_INT
                    s.prims[ai] = (s.prims[ai].toInt() * s.prims[bi].toInt()).toLong()
                    return
                }
            }
        }
        when (maxOf(kindRank(ta), kindRank(tb))) {
            1 -> s.setInt(ai, s.slotInt(ai) * s.slotInt(bi))
            2 -> s.setLong(ai, s.slotLong(ai) * s.slotLong(bi))
            else -> s.setFloat(ai, s.slotFloat(ai) * s.slotFloat(bi))
        }
    }

    fun divSlow(s: ValueStack, ai: Int, bi: Int) {
        val ta = s.tags[ai]
        val tb = s.tags[bi]
        if (ta == tb) {
            when (ta) {
                TAG_FLOAT -> {
                    s.prims[ai] = (Float.fromBits(s.prims[ai].toInt()) / Float.fromBits(s.prims[bi].toInt())).toRawBits().toLong()
                    return
                }
                TAG_LONG -> {
                    s.prims[ai] = s.prims[ai] / s.prims[bi]
                    return
                }
                TAG_BYTE -> {
                    s.tags[ai] = TAG_INT
                    s.prims[ai] = (s.prims[ai].toInt() / s.prims[bi].toInt()).toLong()
                    return
                }
            }
        }
        when (maxOf(kindRank(ta), kindRank(tb))) {
            1 -> s.setInt(ai, s.slotInt(ai) / s.slotInt(bi))
            2 -> s.setLong(ai, s.slotLong(ai) / s.slotLong(bi))
            else -> s.setFloat(ai, s.slotFloat(ai) / s.slotFloat(bi))
        }
    }

    fun remSlow(s: ValueStack, ai: Int, bi: Int) {
        val ta = s.tags[ai]
        val tb = s.tags[bi]
        if (ta == tb) {
            when (ta) {
                TAG_FLOAT -> {
                    s.prims[ai] = (Float.fromBits(s.prims[ai].toInt()) % Float.fromBits(s.prims[bi].toInt())).toRawBits().toLong()
                    return
                }
                TAG_LONG -> {
                    s.prims[ai] = s.prims[ai] % s.prims[bi]
                    return
                }
                TAG_BYTE -> {
                    s.tags[ai] = TAG_INT
                    s.prims[ai] = (s.prims[ai].toInt() % s.prims[bi].toInt()).toLong()
                    return
                }
            }
        }
        when (maxOf(kindRank(ta), kindRank(tb))) {
            1 -> s.setInt(ai, s.slotInt(ai) % s.slotInt(bi))
            2 -> s.setLong(ai, s.slotLong(ai) % s.slotLong(bi))
            else -> s.setFloat(ai, s.slotFloat(ai) % s.slotFloat(bi))
        }
    }

    /** Direct IEEE comparison so `-0.0 == 0.0` is true and `NaN > x` is false. */
    fun greaterSlow(s: ValueStack, ai: Int, bi: Int): Boolean {
        val ta = s.tags[ai]
        val tb = s.tags[bi]
        if (ta == tb) {
            when (ta) {
                TAG_FLOAT -> return Float.fromBits(s.prims[ai].toInt()) > Float.fromBits(s.prims[bi].toInt())
                TAG_LONG -> return s.prims[ai] > s.prims[bi]
                TAG_BYTE -> return s.prims[ai].toInt() > s.prims[bi].toInt()
            }
        }
        return when (maxOf(kindRank(ta), kindRank(tb))) {
            1 -> s.slotInt(ai) > s.slotInt(bi)
            2 -> s.slotLong(ai) > s.slotLong(bi)
            else -> s.slotFloat(ai) > s.slotFloat(bi)
        }
    }

    fun numericEqualsSlow(s: ValueStack, ai: Int, bi: Int): Boolean =
        when (maxOf(kindRank(s.tags[ai]), kindRank(s.tags[bi]))) {
            1 -> s.slotInt(ai) == s.slotInt(bi)
            2 -> s.slotLong(ai) == s.slotLong(bi)
            else -> s.slotFloat(ai) == s.slotFloat(bi)
        }

    fun bitwise(s: ValueStack, op: Int) {
        val bi = s.sp - 1
        val ai = s.sp - 2
        if (ai < 0) throw VeloError("Operand stack underflow")
        if (s.tags[ai] == TAG_LONG || s.tags[bi] == TAG_LONG) {
            val x = s.slotLong(ai); val y = s.slotLong(bi)
            s.setLong(ai, when (op) { OP_AND -> x and y; OP_OR -> x or y; else -> x xor y })
        } else {
            val x = s.slotInt(ai); val y = s.slotInt(bi)
            s.setInt(ai, when (op) { OP_AND -> x and y; OP_OR -> x or y; else -> x xor y })
        }
        s.sp = ai + 1
    }

    fun shift(s: ValueStack, op: Int) {
        val bits = s.popInt()
        val ai = s.sp - 1
        if (ai < 0) throw VeloError("Operand stack underflow")
        if (s.tags[ai] == TAG_LONG) {
            val v = s.slotLong(ai)
            s.setLong(ai, when (op) { OP_SHL -> v shl bits; OP_SHR -> v shr bits; else -> v ushr bits })
        } else {
            val v = s.slotInt(ai)
            s.setInt(ai, when (op) { OP_SHL -> v shl bits; OP_SHR -> v shr bits; else -> v ushr bits })
        }
    }

    fun numConv(s: ValueStack, to: VmType) {
        when (to) {
            VmType.Int -> s.pushInt(s.popInt())
            VmType.Long -> s.pushLong(s.popLong())
            VmType.Float -> s.pushFloat(s.popFloat())
            VmType.Byte -> s.pushByte(s.popInt().toByte())
            else -> throw VeloError("Op.NumConv: not a numeric target")
        }
    }

    fun numStr(s: ValueStack): String {
        val i = s.down()
        val t = s.tags[i]
        val p = s.prims[i]
        val r = if (t == TAG_REF) s.refs[i].also { s.refs[i] = null } else null
        return when (t) {
            TAG_INT, TAG_BYTE -> p.toInt().toString()
            TAG_LONG -> p.toString()
            TAG_FLOAT -> Float.fromBits(p.toInt()).toString()
            else -> boxSlot(t, p, r).toString()
        }
    }

    fun strNum(s: ValueStack, to: VmType) {
        val text = s.popString().trim()
        when (to) {
            VmType.Int -> s.pushInt(text.toInt())
            VmType.Long -> s.pushLong(text.toLong())
            VmType.Float -> s.pushFloat(text.toFloat())
            else -> throw VeloError("Op.StrNum: not a numeric target")
        }
    }

    fun equalsSlots(s: ValueStack, dataClasses: Map<Int, DataClassInfo>): Boolean {
        val bi = s.sp - 1
        val ai = s.sp - 2
        if (ai < 0) throw VeloError("Operand stack underflow")
        val ta = s.tags[ai]
        val tb = s.tags[bi]
        val eq = if (ta == tb) {
            when (ta) {
                TAG_INT, TAG_BYTE -> s.prims[ai].toInt() == s.prims[bi].toInt()
                TAG_LONG, TAG_BOOL -> s.prims[ai] == s.prims[bi]
                TAG_FLOAT -> Float.fromBits(s.prims[ai].toInt()) == Float.fromBits(s.prims[bi].toInt())
                TAG_REF -> equalsBoxed(s.refs[ai], s.refs[bi], dataClasses)
                else -> throw VeloError("Cannot compare uninitialized values")
            }
        } else if (isNumericTag(ta) && isNumericTag(tb)) {
            numericEqualsSlow(s, ai, bi)
        } else {
            equalsBoxed(
                boxSlot(ta, s.prims[ai], if (ta == TAG_REF) s.refs[ai] else null),
                boxSlot(tb, s.prims[bi], if (tb == TAG_REF) s.refs[bi] else null),
                dataClasses,
            )
        }
        if (ta == TAG_REF) s.refs[ai] = null
        if (tb == TAG_REF) s.refs[bi] = null
        s.sp = ai
        return eq
    }

    fun equalsBoxed(a: Any?, b: Any?, dataClasses: Map<Int, DataClassInfo>): Boolean {
        if (a === Uninitialized || b === Uninitialized) throw VeloError("Cannot compare uninitialized values")
        if (a is Number && b is Number) return numericEqualsBoxed(a, b)
        if (a is VArray && b is VArray) {
            if (a.size != b.size) return false
            for (i in 0 until a.size) {
                if (!equalsBoxed(a.getOrNull(i), b.getOrNull(i), dataClasses)) return false
            }
            return true
        }
        if (a is Scope && b is Scope && a.classFrame >= 0 && b.classFrame >= 0) {
            if (a.classFrame != b.classFrame) return false
            val info = dataClasses[a.classFrame] ?: return a === b
            for (f in info.fields) {
                if (!equalsBoxed(a.getBoxed(f.index), b.getBoxed(f.index), dataClasses)) return false
            }
            return true
        }
        return a == b
    }

    private fun numericEqualsBoxed(a: Number, b: Number): Boolean = when {
        a is Float || b is Float -> a.toFloat() == b.toFloat()
        a is Long || b is Long -> a.toLong() == b.toLong()
        else -> a.toInt() == b.toInt()
    }

    fun hashSlot(s: ValueStack, dataClasses: Map<Int, DataClassInfo>): Int {
        val i = s.down()
        val t = s.tags[i]
        val p = s.prims[i]
        val r = if (t == TAG_REF) s.refs[i].also { s.refs[i] = null } else null
        return when (t) {
            TAG_INT, TAG_BYTE -> p.toInt()
            TAG_LONG -> (p xor (p ushr 32)).toInt()
            TAG_FLOAT -> p.toInt()
            TAG_BOOL -> if (p != 0L) 1231 else 1237
            TAG_REF -> hashBoxed(r, dataClasses)
            else -> throw VeloError("Cannot hash an uninitialized value")
        }
    }

    fun hashBoxed(value: Any?, dataClasses: Map<Int, DataClassInfo>): Int {
        if (value === Uninitialized) throw VeloError("Cannot hash an uninitialized value")
        if (value === NullPointer) return 0
        Hashing.scalar(value)?.let { return it }
        return when (value) {
            is VArray -> {
                var h = Hashing.SEQ_SEED
                for (i in 0 until value.size) h = Hashing.combine(h, hashBoxed(value.getOrNull(i), dataClasses))
                h
            }
            is Scope -> {
                val info = if (value.classFrame >= 0) dataClasses[value.classFrame] else null
                if (info != null) {
                    var h = Hashing.SEQ_SEED
                    for (f in info.fields) h = Hashing.combine(h, hashBoxed(value.getBoxed(f.index), dataClasses))
                    h
                } else {
                    System.identityHashCode(value)
                }
            }
            else -> value.hashCode()
        }
    }
}
