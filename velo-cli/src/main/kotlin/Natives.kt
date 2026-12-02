import core.NativeRegistry
import core.VeloAssets
import core.VeloSocket

/**
 * The native classes every CLI-run program gets out of the box. An
 * embedding application picks its own set by registering directly on a
 * `VeloCompiler` / `VeloRuntime`.
 */
fun NativeRegistry.registerDefaults(): NativeRegistry = this
    .register(Terminal::class)
    .register(Time::class)
    .register(FileSystem::class)
    .register(Http::class)
    .register("Socket", VeloSocket::class)
    .register("Assets", VeloAssets::class)
    .register(Audio::class)
    .register(Sound::class)
