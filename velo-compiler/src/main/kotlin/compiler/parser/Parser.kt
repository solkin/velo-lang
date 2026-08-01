package compiler.parser

import compiler.nodes.Node
import compiler.nodes.ProgramNode
import core.NativeRegistry

class Parser(
    private val stream: TokenStream,
    private val depLoader: DependencyLoader,
    nativeRegistry: NativeRegistry? = null,
    rootDir: java.io.File? = null,
) {
    private val context = ParserContext(nativeRegistry)
    private val pratt = PrattParser(stream, context, depLoader, currentDir = rootDir).also {
        VeloGrammar.configure(it)
    }

    /** Auto-imported stdlib modules, in dependency order, ahead of the user code. */
    private val prelude = mutableListOf<Node>()
    private val emitted = mutableSetOf<String>()

    fun parse(): Node {
        val statements = parseStatements(pratt)
        // Emit every stdlib module requested during parsing (e.g. dict[K:V] lowers
        // onto std/map), each parsed in isolation and compiled ahead of the user
        // code, unless the program imported it explicitly. A module may itself
        // request more, so drain until the set is exhausted.
        while (true) {
            val pending = context.autoImports.filterNot { it in emitted }
            if (pending.isEmpty()) break
            pending.forEach { emitModule(it) }
        }
        return ProgramNode(prog = prelude + statements)
    }

    /**
     * Parse an auto-imported stdlib [module] in isolation and append it to the
     * prelude, once. Whatever *this* module requests while parsing (std/map's
     * `at` throws, which needs std/error) is emitted first: a Velo program runs
     * top to bottom, so a module's dependencies must precede it.
     */
    private fun emitModule(module: String) {
        if (!emitted.add(module)) return
        if (depLoader.isLoaded(module)) return
        val loaded = depLoader.module(module, fromDir = null) ?: return
        val sub = PrattParser(TokenStream(StringInput(loaded.text)), context, depLoader, currentDir = loaded.dir)
            .also { VeloGrammar.configure(it) }
        val from = context.moduleRequests.size
        val statements = parseStatements(sub)
        val deps = context.moduleRequests.subList(from, context.moduleRequests.size).distinct()
        deps.forEach { requireInPrelude(it, neededBy = module) }
        prelude += statements
    }

    /**
     * Emit a module the prelude itself depends on. The whole prelude precedes the
     * user code, so a dependency the program already imported explicitly sits too
     * late to satisfy it — and an explicit import of an auto-imported module is
     * redundant anyway. Say so, rather than leaving an undefined-name error.
     */
    private fun requireInPrelude(module: String, neededBy: String) {
        if (module !in emitted && depLoader.isLoaded(module)) {
            throw IllegalStateException(
                "'$neededBy' needs '$module', which this program imports explicitly — that import comes " +
                    "too late, as auto-imported modules are compiled first. Drop the `import \"$module\"` " +
                    "line; it is imported automatically where it is needed."
            )
        }
        emitModule(module)
    }

    private fun parseStatements(p: PrattParser): List<Node> {
        val statements = mutableListOf<Node>()
        while (!p.eof()) {
            statements.add(p.parseExpression())
            if (!p.eof()) {
                p.consume(TokenType.PUNCTUATION, ';')
            }
        }
        return statements
    }
}
