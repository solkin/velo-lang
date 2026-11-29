package vm3

/**
 * Unboxed tagged operand stack shared by every call frame on one [Fiber].
 *
 * Three parallel arrays store `(tag, prim, ref)` for each slot. Calls run in
 * a window `[opBase, sp)` without allocating an operand buffer or copying
 * arguments; returning rewinds [sp] to `retBase`.
 *
 * Reference-array invariant: `refs[i]` is always `null` for `i >= sp` and for
 * every active slot with `tags[i] != TAG_REF`. Primitive pushes/pops therefore
 * never touch `refs` (avoiding GC write barriers on JVM/ART).
 */
internal class ValueStack(initialCapacity: Int = 64) {
    @JvmField var tags: ByteArray = ByteArray(initialCapacity)
    @JvmField var prims: LongArray = LongArray(initialCapacity)
    @JvmField var refs: Array<Any?> = arrayOfNulls(initialCapacity)
    @JvmField var sp: Int = 0

    fun ensure(needed: Int = 1) {
        if (sp + needed > tags.size) grow(sp + needed)
    }

    fun grow(minCapacity: Int) {
        var cap = tags.size shl 1
        while (cap < minCapacity) cap = cap shl 1
        tags = tags.copyOf(cap)
        prims = prims.copyOf(cap)
        refs = refs.copyOf(cap)
    }

    fun pushInt(v: Int) {
        if (sp == tags.size) grow(sp + 1)
        val i = sp++
        tags[i] = TAG_INT
        prims[i] = v.toLong()
    }

    fun pushLong(v: Long) {
        if (sp == tags.size) grow(sp + 1)
        val i = sp++
        tags[i] = TAG_LONG
        prims[i] = v
    }

    fun pushFloat(v: Float) {
        if (sp == tags.size) grow(sp + 1)
        val i = sp++
        tags[i] = TAG_FLOAT
        prims[i] = v.toRawBits().toLong()
    }

    fun pushBool(v: Boolean) {
        if (sp == tags.size) grow(sp + 1)
        val i = sp++
        tags[i] = TAG_BOOL
        prims[i] = if (v) 1L else 0L
    }

    fun pushByte(v: Byte) {
        if (sp == tags.size) grow(sp + 1)
        val i = sp++
        tags[i] = TAG_BYTE
        prims[i] = v.toLong()
    }

    fun pushRef(v: Any?) {
        if (sp == tags.size) grow(sp + 1)
        val i = sp++
        tags[i] = TAG_REF
        refs[i] = v
    }

    fun pushSlot(tag: Byte, prim: Long, ref: Any?) {
        if (sp == tags.size) grow(sp + 1)
        val i = sp++
        tags[i] = tag
        prims[i] = prim
        if (tag == TAG_REF) refs[i] = ref
    }

    /** Push a boxed host/boundary value onto the tagged stack. */
    fun pushBoxed(value: Any?) {
        if (sp == tags.size) grow(sp + 1)
        val i = sp++
        val t = tagOf(value)
        tags[i] = t
        prims[i] = primBitsOf(value)
        if (t == TAG_REF) refs[i] = value
    }

    fun down(): Int {
        if (sp == 0) throw VeloError("Operand stack underflow")
        return --sp
    }

    fun popBoxed(): Any? {
        val i = down()
        val t = tags[i]
        val v = boxSlot(t, prims[i], if (t == TAG_REF) refs[i] else null)
        if (t == TAG_REF) refs[i] = null
        return v
    }

    fun popRef(): Any? {
        val i = down()
        val v = refs[i]
        if (tags[i] == TAG_REF) refs[i] = null
        return v
    }

    fun popInt(): Int {
        val i = down()
        val t = tags[i]
        if (t == TAG_INT) return prims[i].toInt()
        if (t == TAG_REF) refs[i] = null
        return slotInt(i)
    }

    fun popLong(): Long {
        val i = down()
        val t = tags[i]
        if (t == TAG_LONG) return prims[i]
        if (t == TAG_REF) refs[i] = null
        return slotLong(i)
    }

    fun popFloat(): Float {
        val i = down()
        val t = tags[i]
        if (t == TAG_FLOAT) return Float.fromBits(prims[i].toInt())
        if (t == TAG_REF) refs[i] = null
        return slotFloat(i)
    }

    fun popBool(): Boolean {
        val i = down()
        if (tags[i] == TAG_REF) refs[i] = null
        return prims[i] != 0L
    }

    fun popString(): String = popRef() as? String ?: throw VeloError("Expected a string operand")

    fun popArray(): VArray = popRef() as? VArray ?: throw VeloError("Expected an array operand")

    fun drop() {
        val i = down()
        if (tags[i] == TAG_REF) refs[i] = null
    }

    fun dup() {
        val i = sp - 1
        if (i < 0) throw VeloError("Operand stack underflow")
        val t = tags[i]
        pushSlot(t, prims[i], if (t == TAG_REF) refs[i] else null)
    }

    fun swap() {
        val a = sp - 1
        val b = sp - 2
        if (b < 0) throw VeloError("Operand stack underflow")
        val ta = tags[a]; val tb = tags[b]
        tags[a] = tb; tags[b] = ta
        val pp = prims[a]; prims[a] = prims[b]; prims[b] = pp
        if (ta == TAG_REF || tb == TAG_REF) {
            val rr = refs[a]; refs[a] = refs[b]; refs[b] = rr
        }
    }

    fun reverse(from: Int, until: Int) {
        var l = from
        var r = until - 1
        while (l < r) {
            val tl = tags[l]; val tr = tags[r]
            tags[l] = tr; tags[r] = tl
            val pp = prims[l]; prims[l] = prims[r]; prims[r] = pp
            if (tl == TAG_REF || tr == TAG_REF) {
                val rr = refs[l]; refs[l] = refs[r]; refs[r] = rr
            }
            l++
            r--
        }
    }

    /** Rewind [sp] to [newSp], clearing only reference slots in the dropped range. */
    fun rewind(newSp: Int) {
        if (newSp < sp) {
            val t = tags
            val r = refs
            for (k in newSp until sp) {
                if (t[k] == TAG_REF) r[k] = null
            }
            sp = newSp
        }
    }

    fun slotInt(i: Int): Int = when (tags[i]) {
        TAG_INT, TAG_BYTE, TAG_LONG, TAG_BOOL -> prims[i].toInt()
        TAG_FLOAT -> Float.fromBits(prims[i].toInt()).toInt()
        else -> throw VeloError("Numeric operand required")
    }

    fun slotLong(i: Int): Long = when (tags[i]) {
        TAG_INT, TAG_BYTE, TAG_LONG, TAG_BOOL -> prims[i]
        TAG_FLOAT -> Float.fromBits(prims[i].toInt()).toLong()
        else -> throw VeloError("Numeric operand required")
    }

    fun slotFloat(i: Int): Float = when (tags[i]) {
        TAG_FLOAT -> Float.fromBits(prims[i].toInt())
        TAG_INT, TAG_BYTE, TAG_LONG -> prims[i].toFloat()
        else -> throw VeloError("Numeric operand required")
    }

    fun setInt(i: Int, v: Int) {
        if (tags[i] == TAG_REF) refs[i] = null
        tags[i] = TAG_INT
        prims[i] = v.toLong()
    }

    fun setLong(i: Int, v: Long) {
        if (tags[i] == TAG_REF) refs[i] = null
        tags[i] = TAG_LONG
        prims[i] = v
    }

    fun setFloat(i: Int, v: Float) {
        if (tags[i] == TAG_REF) refs[i] = null
        tags[i] = TAG_FLOAT
        prims[i] = v.toRawBits().toLong()
    }

    fun setBool(i: Int, v: Boolean) {
        if (tags[i] == TAG_REF) refs[i] = null
        tags[i] = TAG_BOOL
        prims[i] = if (v) 1L else 0L
    }
}
