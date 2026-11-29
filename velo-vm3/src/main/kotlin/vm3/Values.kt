package vm3

import java.util.Arrays

/**
 * Portable tagged value model.
 *
 * Primitives remain unboxed on the operand stack, inside lexical scopes /
 * class instances, and inside homogeneous [VArray]s. A slot is `(tag, prim, ref)`:
 * `TAG_UNINIT == 0` so freshly zeroed byte arrays read as uninitialized for free.
 */
internal const val TAG_UNINIT: Byte = 0
internal const val TAG_REF: Byte = 1
internal const val TAG_INT: Byte = 2
internal const val TAG_LONG: Byte = 3
internal const val TAG_FLOAT: Byte = 4
internal const val TAG_BOOL: Byte = 5
internal const val TAG_BYTE: Byte = 6

internal object Uninitialized

internal fun tagOf(value: Any?): Byte = when (value) {
    is Int -> TAG_INT
    is Long -> TAG_LONG
    is Float -> TAG_FLOAT
    is Boolean -> TAG_BOOL
    is Byte -> TAG_BYTE
    else -> TAG_REF
}

internal fun primBitsOf(value: Any?): Long = when (value) {
    is Int -> value.toLong()
    is Long -> value
    is Float -> value.toRawBits().toLong()
    is Boolean -> if (value) 1L else 0L
    is Byte -> value.toLong()
    else -> 0L
}

/** Materialise a tagged slot as a host object (used only on cold boundaries). */
internal fun boxSlot(tag: Byte, prim: Long, ref: Any?): Any? = when (tag) {
    TAG_REF -> ref
    TAG_INT -> prim.toInt()
    TAG_LONG -> prim
    TAG_FLOAT -> Float.fromBits(prim.toInt())
    TAG_BOOL -> prim != 0L
    TAG_BYTE -> prim.toByte()
    else -> throw VeloError("Read of an uninitialized value")
}

/**
 * Unified lexical scope **and** class instance.
 *
 * Locals live in a dense contiguous slice `[base, base + slotCount)`, indexed
 * in O(1) via `index - base`. Primitives stay unboxed in [tags]/[prims], and
 * [refs] is allocated lazily on the first reference store so pure-primitive
 * structs/frames carry zero reference arrays.
 *
 * When `Op.Instance` materialises a class frame, [classFrame] is stamped with
 * the class frame number and the [Scope] itself is pushed as the instance
 * value — eliminating a wrapper object per instance.
 */
internal class Scope(
    @JvmField var base: Int,
    @JvmField var slotCount: Int,
    @JvmField var parent: Scope?,
) {
    @JvmField var classFrame: Int = -1
    @JvmField var tags: ByteArray = if (slotCount > 0) ByteArray(slotCount) else EMPTY_TAGS
    @JvmField var prims: LongArray = if (slotCount > 0) LongArray(slotCount) else EMPTY_PRIMS
    @JvmField var refs: Array<Any?>? = null

    /** Rebind a pooled non-escaping scope for a fresh activation. */
    fun rebind(base: Int, slotCount: Int, parent: Scope?) {
        this.base = base
        this.slotCount = slotCount
        this.parent = parent
        this.classFrame = -1
        if (slotCount > 0) {
            if (tags.size < slotCount) {
                tags = ByteArray(slotCount)
                prims = LongArray(slotCount)
                refs = null
            } else {
                Arrays.fill(tags, 0, slotCount, TAG_UNINIT)
                val r = refs
                if (r != null) Arrays.fill(r, 0, minOf(r.size, slotCount), null)
            }
        }
    }

    /** Ensure the lazy reference array exists and covers [slotCount]. */
    fun ensureRefs(): Array<Any?> {
        val existing = refs
        if (existing != null && existing.size >= slotCount) return existing
        val fresh = arrayOfNulls<Any?>(maxOf(slotCount, tags.size))
        if (existing != null) System.arraycopy(existing, 0, fresh, 0, existing.size)
        refs = fresh
        return fresh
    }

    /** Store a slot directly at local offset `0 <= slot < slotCount`. */
    fun setLocal(slot: Int, tag: Byte, prim: Long, ref: Any?) {
        val prev = tags[slot]
        tags[slot] = tag
        if (tag == TAG_REF) {
            ensureRefs()[slot] = ref
        } else {
            prims[slot] = prim
            if (prev == TAG_REF) refs?.set(slot, null)
        }
    }

    /** Boxed read along the lexical chain (pointers, data-class marshalling, actors). */
    fun getBoxed(index: Int): Any? {
        var s: Scope? = this
        while (s != null) {
            val k = index - s.base
            if (k >= 0 && k < s.slotCount) {
                val t = s.tags[k]
                if (t != TAG_UNINIT) return boxSlot(t, s.prims[k], s.refs?.get(k))
            }
            s = s.parent
        }
        throw VeloError("Variable $index is not initialized")
    }

    /** Boxed write along the lexical chain (pointers). */
    fun setBoxed(index: Int, value: Any?) {
        var s: Scope? = this
        while (s != null) {
            val k = index - s.base
            if (k >= 0 && k < s.slotCount) {
                val t = tagOf(value)
                s.setLocal(k, t, primBitsOf(value), if (t == TAG_REF) value else null)
                return
            }
            s = s.parent
        }
        throw VeloError("Variable $index is not in scope")
    }

    /** Find the nearest enclosing class instance's frame number for `Op.MethodLoad`. */
    fun findClassFrame(): Int {
        var s: Scope? = this
        while (s != null) {
            if (s.classFrame >= 0) return s.classFrame
            s = s.parent
        }
        throw VeloError("Receiver class cannot be identified")
    }

    companion object {
        private val EMPTY_TAGS = ByteArray(0)
        private val EMPTY_PRIMS = LongArray(0)
    }
}

/**
 * Type-specialized adaptive array (also backs tuples).
 *
 * Starts unspecialized (`TAG_UNINIT`, zero backing array allocated). On the
 * first fill or store it specializes [backing] to the tightest primitive array
 * (`IntArray`, `LongArray`, `FloatArray`, `ByteArray`, `BooleanArray`) or
 * `Array<Any?>` for references. A mixed-type store (tuples, `array[any]`)
 * promotes cleanly to `Array<Any?>`. Keeping a single [backing] field keeps
 * the header compact (24 bytes on 64-bit JVM/ART).
 */
internal class VArray(@JvmField val size: Int) {
    @JvmField var kind: Byte = TAG_UNINIT
    @JvmField var backing: Any? = null

    fun checkBounds(index: Int) {
        if (index < 0 || index >= size) {
            throw ArrayIndexOutOfBoundsException("Index $index out of bounds for length $size")
        }
    }

    /** Boxed read; returns `null` for unassigned cells (used by cold/marshal paths). */
    @Suppress("UNCHECKED_CAST")
    fun getOrNull(index: Int): Any? {
        checkBounds(index)
        return when (kind) {
            TAG_UNINIT -> null
            TAG_INT -> (backing as IntArray)[index]
            TAG_LONG -> (backing as LongArray)[index]
            TAG_FLOAT -> (backing as FloatArray)[index]
            TAG_BYTE -> (backing as ByteArray)[index]
            TAG_BOOL -> (backing as BooleanArray)[index]
            else -> (backing as Array<Any?>)[index]
        }
    }

    /** Boxed read for Velo program semantics: unassigned cells raise ERR_BOUNDS. */
    fun getChecked(index: Int): Any = getOrNull(index) ?: throw unassignedElement(index)

    /** Boxed write (cold callers: pointers, host bridge). */
    fun setBoxed(index: Int, value: Any?) {
        checkBounds(index)
        val t = tagOf(value)
        setSlot(index, t, primBitsOf(value), if (t == TAG_REF) value else null)
    }

    /** Unboxed tagged write on the hot path. */
    @Suppress("UNCHECKED_CAST")
    fun setSlot(index: Int, tag: Byte, prim: Long, ref: Any?) {
        checkBounds(index)
        if (kind == TAG_UNINIT) specialize(tag)
        if (kind == tag) {
            when (tag) {
                TAG_INT -> (backing as IntArray)[index] = prim.toInt()
                TAG_LONG -> (backing as LongArray)[index] = prim
                TAG_FLOAT -> (backing as FloatArray)[index] = Float.fromBits(prim.toInt())
                TAG_BYTE -> (backing as ByteArray)[index] = prim.toByte()
                TAG_BOOL -> (backing as BooleanArray)[index] = prim != 0L
                else -> (backing as Array<Any?>)[index] = ref
            }
        } else {
            if (kind != TAG_REF) promoteToObj()
            (backing as Array<Any?>)[index] = if (tag == TAG_REF) ref else boxSlot(tag, prim, ref)
        }
    }

    /** Set every cell to a tagged value (`Op.ArrFill`). */
    @Suppress("UNCHECKED_CAST")
    fun fillSlot(tag: Byte, prim: Long, ref: Any?) {
        val fresh = kind == TAG_UNINIT
        if (fresh) specialize(tag)
        if (kind == tag) {
            // Fresh JVM primitive arrays are already zero-filled; skip redundant memset.
            when (tag) {
                TAG_INT -> { val v = prim.toInt(); if (!fresh || v != 0) Arrays.fill(backing as IntArray, v) }
                TAG_LONG -> if (!fresh || prim != 0L) Arrays.fill(backing as LongArray, prim)
                TAG_FLOAT -> if (!fresh || prim != 0L) Arrays.fill(backing as FloatArray, Float.fromBits(prim.toInt()))
                TAG_BYTE -> { val v = prim.toByte(); if (!fresh || v != 0.toByte()) Arrays.fill(backing as ByteArray, v) }
                TAG_BOOL -> { val v = prim != 0L; if (!fresh || v) Arrays.fill(backing as BooleanArray, v) }
                else -> if (!fresh || ref != null) Arrays.fill(backing as Array<Any?>, ref)
            }
        } else {
            if (kind != TAG_REF) promoteToObj()
            Arrays.fill(backing as Array<Any?>, if (tag == TAG_REF) ref else boxSlot(tag, prim, ref))
        }
    }

    fun copyInto(dst: VArray, srcPos: Int, dstPos: Int, length: Int) {
        if (length == 0) return
        if (kind != TAG_UNINIT && dst.kind == TAG_UNINIT) dst.specialize(kind)
        if (kind == dst.kind && kind != TAG_UNINIT) {
            System.arraycopy(backing!!, srcPos, dst.backing!!, dstPos, length)
            return
        }
        if (this === dst && dstPos > srcPos) {
            for (i in length - 1 downTo 0) dst.setBoxed(dstPos + i, getOrNull(srcPos + i))
        } else {
            for (i in 0 until length) dst.setBoxed(dstPos + i, getOrNull(srcPos + i))
        }
    }

    fun cloneShallowPrimitives(): VArray {
        val copy = VArray(size)
        copy.kind = kind
        copy.backing = when (kind) {
            TAG_INT -> (backing as IntArray).copyOf()
            TAG_LONG -> (backing as LongArray).copyOf()
            TAG_FLOAT -> (backing as FloatArray).copyOf()
            TAG_BYTE -> (backing as ByteArray).copyOf()
            TAG_BOOL -> (backing as BooleanArray).copyOf()
            else -> null
        }
        return copy
    }

    internal fun specialize(t: Byte) {
        kind = t
        backing = when (t) {
            TAG_INT -> IntArray(size)
            TAG_LONG -> LongArray(size)
            TAG_FLOAT -> FloatArray(size)
            TAG_BYTE -> ByteArray(size)
            TAG_BOOL -> BooleanArray(size)
            else -> arrayOfNulls<Any?>(size)
        }
    }

    internal fun promoteToObj() {
        val boxed = arrayOfNulls<Any?>(size)
        when (kind) {
            TAG_INT -> { val a = backing as IntArray; for (i in 0 until size) boxed[i] = a[i] }
            TAG_LONG -> { val a = backing as LongArray; for (i in 0 until size) boxed[i] = a[i] }
            TAG_FLOAT -> { val a = backing as FloatArray; for (i in 0 until size) boxed[i] = a[i] }
            TAG_BYTE -> { val a = backing as ByteArray; for (i in 0 until size) boxed[i] = a[i] }
            TAG_BOOL -> { val a = backing as BooleanArray; for (i in 0 until size) boxed[i] = a[i] }
            else -> {}
        }
        backing = boxed
        kind = TAG_REF
    }
}

/** A Velo function value: bytecode [spec], captured lexical [captured] scope, and owning actor [owner]. */
internal class FuncValue(
    @JvmField val spec: FrameSpec,
    @JvmField val captured: Scope?,
    @JvmField val owner: TaskOwner,
)

/** A function value pinned to its owner actor when crossing an actor boundary. */
internal class CallbackValue(@JvmField val func: FuncValue)

/** An opaque host native object paired with its registered Velo class name. */
internal class NativeHandle(
    @JvmField val value: Any,
    @JvmField val veloName: String,
) {
    override fun equals(other: Any?): Boolean = other is NativeHandle && value == other.value
    override fun hashCode(): Int = value.hashCode()
}

// ---- Pointers ----

internal interface VPointer {
    fun get(): Any?
    fun set(value: Any?)
}

internal object NullPointer : VPointer {
    override fun get(): Any? = throw NullPointerException("Dereferencing null pointer")
    override fun set(value: Any?) = throw NullPointerException("Cannot assign through null pointer")
}

internal class BoxPointer(private var value: Any?) : VPointer {
    override fun get(): Any? = value
    override fun set(value: Any?) { this.value = value }
}

internal class ScopePointer(private val scope: Scope, private val index: Int) : VPointer {
    override fun get(): Any? = scope.getBoxed(index)
    override fun set(value: Any?) = scope.setBoxed(index, value)
}

internal class ArrayPointer(private val array: VArray, private val index: Int) : VPointer {
    override fun get(): Any? = array.getChecked(index)
    override fun set(value: Any?) = array.setBoxed(index, value)
}

// ---- Try / Catch ----

internal class Handler(
    @JvmField val catchPc: Int,
    @JvmField val savedScope: Scope?,
    @JvmField val savedSp: Int,
)

internal class VeloThrow(
    val error: Any?,
    override val message: String?,
) : RuntimeException(message)

internal fun unassignedElement(index: Int): IndexOutOfBoundsException = IndexOutOfBoundsException(
    "array element $index was never assigned — `new array[T](n)` leaves cells of a " +
        "class, enum, array or function element type empty; assign each one before reading it"
)
