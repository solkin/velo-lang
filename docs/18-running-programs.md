# Running Programs

## Running from File

Pass the path to a `.vel` file (paths resolve from the repository root):

```bash
./gradlew :velo-cli:run --args="velo-cli/src/main/resources/hello.vel"
./gradlew :velo-cli:run --args="velo-cli/src/main/resources/primes-range.vel"
```

`import` paths are resolved relative to the importing file; standard-library
modules (`import "std/map"`) are bundled with the compiler, so they need no
files next to your program.

If a sibling `assets/` directory sits next to the `.vel` (or `.vbc`) file, the
CLI exposes it read-only through the [`Assets`](17-standard-library.md#assets)
native — the same code runs unchanged once packed into a `.bag` bundle.

## Compiling to Bytecode (`.vbc`)

A second argument ending in `.vbc` compiles the program to standalone bytecode
instead of running it; a `.vbc` file as the first argument runs pre-compiled
bytecode:

```bash
./gradlew :velo-cli:run --args="velo-cli/src/main/resources/hello.vel hello.vbc"
./gradlew :velo-cli:run --args="hello.vbc"
```

## Packing and Running Bundles (`.bag`)

A `.bag` file packages a compiled program (`main.vbc`), optional metadata
(`meta.json`), and a read-only `assets/` tree into a single portable binary
archive (format specification: `spec/velo-bag.yaml`).

Pass a `.bag` output path to compile and pack alongside any sibling `meta.json`
and `assets/`, pass a `.bag` file alone to run it, or pass two `.bag` paths to
repack an existing bundle preserving its assets and metadata:

```bash
# Compile program.vel and bundle sibling meta.json + assets/
./gradlew :velo-cli:run --args="path/to/program.vel app.bag"

# Run a .bag bundle
./gradlew :velo-cli:run --args="app.bag"

# Repack an existing .bag bundle
./gradlew :velo-cli:run --args="app.bag copy.bag"
```

## Example Programs

The project includes CLI examples in `velo-cli/src/main/resources/`:

- `hello.vel` — Hello, World
- `fibonacci-recursive.vel` — Recursive Fibonacci algorithm
- `primes-range.vel` — Prime number search
- `lzw.vel` — LZW compression algorithm
- `huffman.vel` — Huffman compression algorithm
- `class.vel` — Class usage examples
- `ext.vel` — Extension function examples
- `http-example.vel` — HTTP request examples
- `filesystem-example.vel` — File operations examples

Interactive UI and game `.bag` samples live in `velo-android/samples/` (such as
`flappy-bird`, `tanks`, `bomberman`, `catacomb`, `snake`, `tetris`, `pac-man`).

---

[Previous: Standard Library ←](17-standard-library.md) | [Next: Language Features →](19-language-features.md)
