# Velo Lang

**Simple. Embeddable. Yours.**

Velo Lang is a functional, strictly-typed, compilable programming language that runs on a lightweight stack-based virtual machine.

![Velo Lang Logo](/velo-logo.png)

## Features

- ✅ **Strict Typing** — explicit types with immutable type-inferred `let` locals
- ✅ **Functional Style** — higher-order functions, lambdas, and lexical closures
- ✅ **Pattern Matching & Sum Types** — `when` expressions and `enum` sum types
- ✅ **Error Handling** — `try` / `catch` / `throw` with a concrete `Error` value
- ✅ **Generics & Interfaces** — interface-bounded generics `[T: Shape]`, structural interfaces, and `data class` value types
- ✅ **Operator Overloading** — custom operators for user-defined classes
- ✅ **Actors** — `actor class` + `async` / `await` for isolated state without locks
- ✅ **Native Classes** — plain JVM/Android host classes bound by registration, with two-way callbacks
- ✅ **Portable Bytecode & Bundles** — compiles to `.vbc` bytecode or self-contained `.bag` packages (`main.vbc` + `meta.json` + `assets/`)
- ✅ **Embeddable** — one-call integration into JVM and Android applications

## Quick Start

### Hello, World!

```velo
Terminal term = new Terminal()

let hello = "Hello, World!"
term.println(hello)
```

### Run a Program

```bash
./gradlew :velo-cli:run --args="velo-cli/src/main/resources/hello.vel"
```

## Language Overview

### Data Types

```velo
str s = "s"
bool b = true
int i = 1
int hex = 0xCAFE          # Hexadecimal
int binary = 0b101010     # Binary
byte c = 2                # int literal in byte range
float f = 3.0
array[int] arr = new array[int]{1, 2, 3}
dict[int:str] d = new dict[int:str]{1: "a", 2: "b"}
tuple[int, str] p = new tuple(1, "second")
any value = 42            # Universal type
```

### Functions

```velo
func add(int a, int b) int {
    return a + b
}

# Lambda
let multiply = func(int a, int b) int {
    return a * b
}

# Recursive
func fib(int n) int {
    return if n < 2 then n else fib(n - 1) + fib(n - 2)
}
```

### Higher-Order Functions and Closures

Functions are first-class values: pass them around, return them, store them.
Lambdas capture the variables of the scope they were defined in (lexical closures).

```velo
# Higher-order: a function that takes a function
func apply(int x, func[int] f) int {
    return f(x)
}

# Closure: returned lambda remembers `n` after makeAdder returns
func makeAdder(int n) func[int] {
    return func(int x) int { return x + n }
}

func[int] add5 = makeAdder(5)
let r = apply(3, add5)    # 8
```

### Conditionals, `when`, and `enum`

```velo
let a = 5
let result = if a == 2 then "two" else "not two"

# Pattern matching over sum types
enum Expr { Lit(int n), Add(Expr l, Expr r) }

func eval(Expr e) int {
    return when e {
        Lit(n)    -> n
        Add(l, r) -> eval(l) + eval(r)
    }
}
```

### Loops

```velo
for i in 1..6 {
    term.println(i.str())
}

int j = 1
while (j <= 5) {
    term.println(j.str())
    j += 1
}
```

### Arrays

```velo
array[int] numbers = new array[int]{37, 58, 25, 17, 19}
term.println(numbers.len().str())        # 5
term.println(numbers[3].str())           # 17
term.println(numbers.sub(1, 4)[1].str()) # 25

# map callback is value-first, index optional
array[int] doubled = numbers.map(
    func(int v) int {
        return v * 2
    }
)
```

### Dictionaries

```velo
dict[int:str] d = new dict[int:str]{
    1: "a",
    2: "b",
    3: "c"
}
d.put(5, "e")
term.println(d.del(2).str())     # true
term.println(d.len.str())        # 3  (len is a field → bare)
term.println(d[5])               # e
term.println(d.key(5).str())     # true
term.println(d.keys()[0].str())  # first key
```

### Strings

```velo
let s = "Test String"
term.println(s.len().str())      # 11
term.println(s.sub(5, 11))       # String
let greeting = "Hello, $s!"      # String interpolation
```

### Tuples

```velo
tuple[int, str] p = new tuple(1, "second")
term.println(p.1.str())  # 1
term.println(p.2)        # second
p.1 = 42                 # Mutating tuple
```

### Classes & Operator Overloading

```velo
class Vector(int x, int y) {
    operator +(Vector other) Vector {
        return new Vector(x + other.x, y + other.y)
    }

    operator ==(Vector other) bool {
        return x == other.x && y == other.y
    }

    operator [](int index) int {
        return if index == 0 then x else y
    }
}

Vector a = new Vector(1, 2)
Vector b = new Vector(3, 4)
let sum = a + b          # Vector(4, 6)
let eq = a == a          # true
let first = a[0]         # 1
# a.x = 10               # ERROR: fields are read-only from outside
```

### Extension Functions

```velo
ext(int a) max(int b) int {
    return if a > b then a else b
}

ext(str a) insert(int index, str s) str {
    return a.sub(0, index) + s + a.sub(index, a.len())
}

let maxValue = 5.max(10)                     # 10
let text = "Hello".insert(5, " World")       # "Hello World"
```

### Error Handling

```velo
try {
    int x = 1 / 0
} catch (Error e) {
    term.println("${e.kind}: ${e.message}")  # arithmetic: ...
}
```

### Actors

Concurrency without locks: an `actor class` instance has isolated private state, and every interaction crosses the boundary via `async` (start) + `await` (wait). Actors run cooperatively on a single event loop by default; a host can plug in a thread backend for real multicore parallelism.

```velo
actor class Counter(int start) {
    int n = start
    func bump() int {
        n += 1
        return n
    }
}

actor[Counter] c = new Counter(0)
term.println((await c.bump()).str())         # 1
term.println((await c.bump()).str())         # 2

# Overlap calls: start both, await later (parallel with a thread backend).
actor[Counter] d = new Counter(100)
future[int] f1 = async c.bump()
future[int] f2 = async d.bump()
let x = await f1
let y = await f2
```

See [Actors](docs/26-actors.md) for the full model — argument cloning, identity preservation, lifetime management, and parallel work patterns.

### Native Classes

Host (JVM / Android) classes are bound by registration — no declarations in Velo source. Register a plain Kotlin/Java class on the runtime and its Velo type is synthesized from the class itself; signatures are checked at compile time and linked before the program runs:

```kotlin
val runtime = VeloRuntime().register(Terminal::class)
```

```velo
Terminal term = new Terminal()
term.println("Hello, World!")
```

Two-way integration: a `func[(args) void]` argument arrives in native code as a `VeloFunction` (or a plain Kotlin `(Int) -> Unit`), and invoking it from any thread runs the closure back on its owning Velo thread — see [Callbacks](docs/27-callbacks.md).

## Standard Library & Default Natives

Pure-Velo standard library modules live under `std/` (`bool`, `int`, `str`, `array`, `map`, `random`, `error`, `base64`, `crc32`, `deflate`, `zip`).

The CLI registers `Terminal`, `Time`, `Http`, `FileSystem`, `Socket`, `Assets`, `Audio`, and `Sound` out of the box:

```velo
Terminal term = new Terminal()
Time time = new Time()
Http http = new Http()
FileSystem fs = new FileSystem()
Assets assets = new Assets()
Audio audio = new Audio()

let response = http.get("https://api.example.com/data")
let status = http.statusCode()
fs.write("file.txt", response)
```

See [Standard Library](docs/17-standard-library.md) for the full reference.

## Language Notes

- **Go-style newline termination** — no `;` needed at end of line, and never write `};`.
- **Logical operators** `&&`, `||`, `!` short-circuit; `&`, `|`, `^` are bitwise on `int`/`long`.
- **No shift operators** — use `x.shl(n)` / `x.shr(n)` / `x.ushr(n)`.
- **`return` is mandatory** — a non-`void` function must `return` on every path.
- **Method and conversion calls need `()`** — `x.str()`, `arr.len()`; bare access is only for stored fields (`obj.field`, `tuple.1`, `map.len`).
- **`break` / `continue`** work in `while`, `for`-range, and `for`-each loops.
- **No method overloading** — each method name must be unique.
- **Class fields are read-only from outside** — mutate state through class methods.

## Project Structure

The project is split into focused Gradle modules so the compiler and the VM can be used independently:

- `velo-core` — shared contracts: the `Op` instruction set (58 ops), `VmType`, the `.vbc` bytecode format (`Bytecode`), `.bag` bundles (`Bag` / `VeloBundle`), `AssetStore` / `VeloAssets`, `VeloSocket` / `SocketSession`, and the native-interop registry/descriptors. No execution engine.
- `velo-compiler` — parser and compiler: `.vel` sources → `SerializedProgram`. Depends only on `velo-core`; a build tool can compile bytecode without the VM.
- `velo-vm` — the execution engine shipped by the CLI: interpreter, records, memory, actors, and the embedding API (`VeloRuntime`). Depends only on `velo-core`.
- `velo-vm2` — a clean-room reimplementation of the VM written from `spec/velo-bytecode.yaml` and verified against the conformance corpus (parity gate).
- `velo-vm3` — a performance-oriented VM (unboxed stack, fused hot ops), verified against the corpus and shipped in `velo-android`.
- `velo-cli` — the command-line tool plus the default native classes (`Terminal`, `Time`, `FileSystem`, `Http`, `Socket`, `Assets`, `Audio`, `Sound`).
- `velo-android` — Android demo app running Velo programs on `velo-vm3` with Material3 UI, Canvas, Bitmap/Image, Assets, and Audio natives (23 bundled `.bag` samples including Bomberman, Tanks, Flappy Bird, Catacomb, Snake, Tetris, Pac-Man).
- `velo-android-tools` — build-time compiler host that compiles Android samples to `.bag` bundles.

Embedding the VM in an application:

```kotlin
val runtime = VeloRuntime().register(MyApi::class)
runtime.run(Bytecode.read(File("app.vbc")))
```

Compiling without running:

```kotlin
val compiler = VeloCompiler().register(MyApi::class)
val program = compiler.compile("app.vel") ?: return
Bytecode.write(program, File("app.vbc"))
```

## Running & Building

```bash
# Build and test everything
./gradlew build
./gradlew test

# Compile and run a .vel file (paths resolve from the repository root)
./gradlew :velo-cli:run --args="velo-cli/src/main/resources/hello.vel"

# Compile to standalone .vbc bytecode and run it
./gradlew :velo-cli:run --args="velo-cli/src/main/resources/hello.vel hello.vbc"
./gradlew :velo-cli:run --args="hello.vbc"

# Compile and pack a portable .bag bundle (with sibling meta.json & assets/) and run it
./gradlew :velo-cli:run --args="path/to/program.vel app.bag"
./gradlew :velo-cli:run --args="app.bag"

# Build the Android demo APK
./gradlew :velo-android:assembleDebug
```

## Documentation

For complete documentation, see [docs/README.md](docs/README.md) (32 chapters, including an [LLM cheat-sheet](docs/30-llm-guide.md), [Grammar & Precedence](docs/31-grammar.md), and [Error Handling](docs/32-error-handling.md)).

## License

MIT License

Copyright (c) 2025 Igor Solkin

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
