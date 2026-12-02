package core

import kotlin.reflect.KClass

/**
 * Information about a registered native class
 */
data class NativeClassInfo(
    val veloName: String,
    val jvmClass: Class<*>,
    val factory: (() -> Any)? = null,
)

/**
 * Registry for native classes that can be used from Velo Lang.
 * Allows mapping between Velo class names and JVM classes.
 *
 * Registration itself is just a name↔class mapping. The full binding —
 * introspection, signature mapping, [java.lang.invoke.MethodHandle]
 * resolution — happens lazily in [descriptor] on first compile/link use and
 * is cached. Laziness makes registration order irrelevant for classes that
 * reference each other in their signatures.
 */
class NativeRegistry {
    private val byVeloName = HashMap<String, NativeClassInfo>()
    private val byJvmClass = HashMap<Class<*>, NativeClassInfo>()
    private val descriptors = HashMap<String, NativeClassDescriptor>()

    // Data-class counterparts: marshalled by value, not handed over as handles.
    private val dataByVeloName = HashMap<String, NativeClassInfo>()
    private val dataByJvmClass = HashMap<Class<*>, NativeClassInfo>()
    private val dataBindings = HashMap<String, DataBinding>()

    /**
     * Register a native class with the same name in Velo and JVM
     */
    fun register(jvmClass: Class<*>): NativeRegistry {
        return register(jvmClass.simpleName, jvmClass)
    }

    /**
     * Register a native class with Kotlin KClass
     */
    fun register(jvmClass: KClass<*>): NativeRegistry {
        return register(jvmClass.java)
    }

    /**
     * Register a native class with a custom Velo name
     */
    fun register(veloName: String, jvmClass: Class<*>): NativeRegistry =
        registerInternal(veloName, jvmClass, factory = null)

    /**
     * Register a native class with a custom Velo name using Kotlin KClass
     */
    fun register(veloName: String, jvmClass: KClass<*>): NativeRegistry {
        return register(veloName, jvmClass.java)
    }

    /**
     * Register a zero-arg native class with an explicit host [factory], so runtime
     * dependencies (assets, audio session, …) are injected per-run without ThreadLocals.
     */
    fun <T : Any> register(veloName: String, jvmClass: Class<T>, factory: () -> T): NativeRegistry =
        registerInternal(veloName, jvmClass, factory)

    fun <T : Any> register(veloName: String, jvmClass: KClass<T>, factory: () -> T): NativeRegistry =
        register(veloName, jvmClass.java, factory)

    private fun registerInternal(veloName: String, jvmClass: Class<*>, factory: (() -> Any)?): NativeRegistry {
        val info = NativeClassInfo(veloName, jvmClass, factory)
        byVeloName[veloName] = info
        byJvmClass[jvmClass] = info
        descriptors.remove(veloName)
        return this
    }

    /**
     * Register the host counterpart of a Velo `data class`, marshalled by
     * value across the native boundary. The Velo name defaults to the JVM
     * simple name; pass an explicit name when they differ.
     */
    fun registerData(jvmClass: Class<*>): NativeRegistry = registerData(jvmClass.simpleName, jvmClass)

    fun registerData(jvmClass: KClass<*>): NativeRegistry = registerData(jvmClass.java)

    fun registerData(veloName: String, jvmClass: Class<*>): NativeRegistry {
        val info = NativeClassInfo(veloName, jvmClass)
        dataByVeloName[veloName] = info
        dataByJvmClass[jvmClass] = info
        return this
    }

    fun registerData(veloName: String, jvmClass: KClass<*>): NativeRegistry = registerData(veloName, jvmClass.java)

    /** Velo-name lookup for a registered data-class counterpart (compile time). */
    fun dataInfoByJvmClass(jvmClass: Class<*>): NativeClassInfo? = dataByJvmClass[jvmClass]

    /** Full data binding by Velo name, built (and cached) on first use. */
    fun dataBindingByVeloName(veloName: String): DataBinding? {
        dataBindings[veloName]?.let { return it }
        val info = dataByVeloName[veloName] ?: return null
        val binding = DataBinding.introspect(info.veloName, info.jvmClass)
        dataBindings[veloName] = binding
        return binding
    }

    /** Full data binding by host class, or null when that class isn't a data counterpart. */
    fun dataBindingByJvmClass(jvmClass: Class<*>): DataBinding? =
        dataByJvmClass[jvmClass]?.let { dataBindingByVeloName(it.veloName) }

    /**
     * Get native class info by Velo name
     */
    fun getByVeloName(name: String): NativeClassInfo? = byVeloName[name]

    /**
     * Get native class info by JVM class
     */
    fun getByJvmClass(clazz: Class<*>): NativeClassInfo? = byJvmClass[clazz]

    /**
     * Check if a Velo class name is registered
     */
    fun isRegistered(veloName: String): Boolean = byVeloName.containsKey(veloName)

    /**
     * Check if a JVM class is registered
     */
    fun isRegistered(jvmClass: Class<*>): Boolean = byJvmClass.containsKey(jvmClass)

    /**
     * Get all registered class names
     */
    fun getAllNames(): Set<String> = byVeloName.keys.toSet()

    /**
     * Get (building and caching on first use) the full binding descriptor
     * for a registered class, or `null` when the name is not registered.
     *
     * @throws NativeMappingException when the host class cannot be bound
     *   (overloads, multiple constructors, unmappable signature types) —
     *   the message lists every problem at once.
     */
    fun descriptor(veloName: String): NativeClassDescriptor? {
        descriptors[veloName]?.let { return it }
        val info = byVeloName[veloName] ?: return null
        val descriptor = NativeClassDescriptor.introspect(info.veloName, info.jvmClass, registry = this, factory = info.factory)
        descriptors[info.veloName] = descriptor
        return descriptor
    }
}
