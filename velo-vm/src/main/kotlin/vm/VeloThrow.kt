package vm

/**
 * The carrier for a Velo `throw`: it ferries the raised [Error] record up
 * through the interpreter loop to the nearest active `try` handler, where
 * [VMExecutor] unwinds it back into a Velo value. Distinct from the JVM
 * exceptions a failing op raises (arithmetic, null, native, …): those are
 * turned into an `Error` at the catch site, whereas a `VeloThrow` already
 * carries the user's own `Error` record. Unlike [HaltException], it is
 * catchable.
 */
class VeloThrow(
    val error: Record,
    override val message: String?,
    /** The raised error's `kind`, so a dump can name it without re-reading the record. */
    val kind: String? = null,
) : RuntimeException(message)

/**
 * Classify a JVM failure into the `ERR_*` kind it surfaces as (see std/error.vel),
 * or null when nothing recognises it — a genuine host fault, which callers report
 * as `generic` (to `catch`) or by its JVM class name (to a crash dump), rather
 * than dressing up as a Velo error kind.
 *
 * Shared so the kind a program catches and the kind a dump prints can never
 * disagree about the same failure.
 */
internal fun errorKindOrNull(ex: Throwable): String? = when {
    ex is VeloThrow -> ex.kind
    ex is ArithmeticException -> "arithmetic"
    ex is IndexOutOfBoundsException -> "bounds"
    ex is NullPointerException -> "null"
    ex.message?.startsWith("Native call ") == true -> "native"
    ex.message?.startsWith("[actor ") == true -> "actor"
    else -> null
}
