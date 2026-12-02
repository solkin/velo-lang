# Standard Library

## Boolean Extensions

Extension functions for boolean type:

```velo
import "std/bool"

bool flag = true
str s = flag.str()  # "true" or "false"
int i = flag.int()  # 1 or 0
bool neg = !flag  # logical NOT — use the ! operator
```

`bool.str()` is a compiler built-in, available without any import; `import
"std/bool"` is what adds `.int()`.

## Integer Extensions

Extension functions for integer type:

```velo
import "std/int"

int x = -42
int absVal = x.abs()  # 42
str hex = (255).format(16)  # "ff"  — format(radix), radix 2..36
str bin = (10).format(2)  # "1010"
```

## String Extensions

Extension functions for string type:

```velo
import "std/str"

str text = "Hello"
array[byte] bytes = text.bytes()  # [72, 101, 108, 108, 111]
```

## Array Extensions

Extension functions for array type:

```velo
import "std/array"

array[byte] bytes = new array[byte]{72, 101, 108, 108, 111}
str text = bytes.str()  # "Hello"
```

Both extensions enable roundtrip conversion: `text.bytes().str() == text`.

The classes below — `Terminal`, `Time`, `Http`, `FileSystem`, `Socket`,
`Assets`, `Audio`, and `Sound` — are native classes provided by the runtime, so
using them needs no `import`; the compiler knows their types from the
registration. Just construct one. The examples use `term` as the conventional
name for a `Terminal` instance.

## Terminal

Class for terminal operations:

```velo
Terminal term = new Terminal()
term.print("Hello")  # Output without newline
term.println("World")  # Output with newline
str input = term.input()  # Read string from console
```

## Time

Class for time operations:

```velo
Time time = new Time()
time.sleep(1000)  # Sleep for 1000 milliseconds
int unixTime = time.unix()  # Unix timestamp in seconds
int t = time.millis()  # monotonic milliseconds (for measuring elapsed time)
```

## Http

Class for making HTTP requests:

```velo
Http http = new Http()
str response = http.get("https://example.com")
int status = http.statusCode()

# POST request
str jsonBody = "{\"key\": \"value\"}"
str postResponse = http.post("https://api.example.com/data", jsonBody, "")
```

## FileSystem

Class for file system operations:

```velo
FileSystem fs = new FileSystem()

# Reading and writing strings
fs.write("file.txt", "Content")
str content = fs.read("file.txt")
fs.append("file.txt", "\nMore content")

# Reading and writing byte arrays
import "std/str"
array[byte] data = "binary data".bytes()
fs.writeBytes("file.bin", data)
array[byte] loaded = fs.readBytes("file.bin")
fs.appendBytes("file.bin", data)

# Checks
bool exists = fs.exists("file.txt")
bool isFile = fs.isFile("file.txt")
bool isDir = fs.isDir("directory")

# Directory operations
fs.mkdir("new_dir")
array[str] files = fs.list(".")

# File operations
fs.copy("source.txt", "dest.txt")
fs.move("old.txt", "new.txt")
fs.delete("file.txt")

# Information
int fileSize = fs.size("file.txt")
```

## Socket

Class for TCP and TLS socket communication. Supports client, server, synchronous,
and event-driven (callback) modes for both UTF-8 text and raw binary protocols.

### Client

```velo
Socket sock = new Socket()
sock.connect("127.0.0.1", 9876)

sock.writeLine("Hello!")
str reply = sock.readLine()

sock.close()
```

### TLS and Callback Push Mode

```velo
Terminal term = new Terminal()
Socket sock = new Socket()
sock.onData(func(str chunk) void {
    term.print(chunk)
})
sock.onError(func(str err) void {
    term.println("error: " + err)
})
sock.onClose(func() void {
    term.println("closed")
})
sock.connectTls("example.com", 443)
sock.write("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n")
```

For STARTTLS protocols (such as XMPP or IMAP), connect in plaintext first and call
`sock.startTls("example.com")` once the server signals readiness (either in sync mode
or directly from inside `onData` / `onBytes`). Pass `""` to reuse the host given to
`connect()`.

For binary protocols, use `writeBytes` / `readBytes` (sync) or `onBytes` (push):

```velo
Socket sock = new Socket()
sock.onBytes(func(array[byte] chunk) void {
    # exact raw bytes (0x00..0xFF)
})
sock.connect("127.0.0.1", 9876)
```

`onData` and `onBytes` are mutually exclusive on a single socket and cannot be mixed
with synchronous `read*` calls. `setTimeout()` applies to `connect` / `connectTls` and
blocking sync reads; idle timeouts do not drop active `onData` / `onBytes` listeners.

### Server

```velo
Socket srv = new Socket()
srv.bind(9876)

Socket client = srv.accept()  # blocks until a client connects
str msg = client.readLine()
client.writeLine("Echo: " + msg)

client.close()
srv.close()
```

### Full API Reference

| Method | Signature | Description |
|---|---|---|
| `connect` | `(str host, int port) void` | Connect to a remote host over plain TCP |
| `connectTls` | `(str host, int port) void` | Connect over TLS (SNI + HTTPS hostname verification enabled) |
| `startTls` | `(str serverName) void` | Upgrade a connected plain TCP socket to TLS (`""` reuses `connect` host) |
| `bind` | `(int port) void` | Bind and listen on a port (`0` picks an ephemeral port) |
| `accept` | `() Socket` | Accept an incoming connection (blocking) |
| `onData` | `(func[(str) void] cb) void` | Start UTF-8 text push mode (delivers decoded chunks on owner thread) |
| `onBytes` | `(func[(array[byte]) void] cb) void` | Start raw binary push mode (delivers byte chunks on owner thread) |
| `onClose` | `(func[() void] cb) void` | Called once when a callback-mode connection closes |
| `onError` | `(func[(str) void] cb) void` | Called on a background I/O or callback error |
| `write` | `(str data) void` | Send a UTF-8 string |
| `writeLine` | `(str data) void` | Send a UTF-8 string followed by `\n` |
| `writeBytes` | `(array[byte] data) void` | Send a byte array |
| `readLine` | `() str` | Read a UTF-8 line (blocking, strips newline) |
| `read` | `(int size) str` | Read up to `size` UTF-8 characters |
| `readBytes` | `(int size) array[byte]` | Read up to `size` raw bytes |
| `available` | `() int` | Bytes available without blocking |
| `connected` | `() bool` | Check if socket is connected |
| `close` | `() void` | Close the socket |
| `remoteAddress` | `() str` | Remote peer IP address |
| `remotePort` | `() int` | Remote peer port |
| `localPort` | `() int` | Local bound or connected port |
| `setTimeout` | `(int millis) void` | Set timeout for `connect` and blocking sync reads (`0` disables) |

## Assets

Read-only access to the running program's bundled assets — the `assets/`
subtree inside a `.bag` package, or a sibling `assets/` directory when running
unpacked `.vel`/`.vbc` files in CLI dev mode. Paths are relative POSIX paths
(no leading `/` or `..`).

```velo
Assets assets = new Assets()

if (assets.exists("levels/1.txt")) {
    str level = assets.readText("levels/1.txt")
    array[byte] sprite = assets.readBytes("textures/hero.png")
    array[str] allLevels = assets.list("levels")
}
```

### Full API Reference

| Method | Signature | Description |
|---|---|---|
| `exists` | `(str path) bool` | Check whether an asset file exists |
| `size` | `(str path) int` | Byte length of an asset file |
| `list` | `(str dir) array[str]` | Sorted entry names under `dir` (`""` for root) |
| `readText` | `(str path) str` | Read a UTF-8 text asset |
| `readBytes` | `(str path) array[byte]` | Read raw bytes of an asset |

## Audio & Sound

Sound effects and background music decoded from in-memory bytes (typically read
from `Assets`). Short effects (`audio.sound`) support overlapping polyphonic
playback; longer tracks (`audio.music`) support pause/resume and looping.
Desktop JVM supports WAV/AIFF/AU; Android additionally supports OGG, MP3, and
M4A.

```velo
Assets assets = new Assets()
Audio audio = new Audio()

Sound bgm = audio.music(assets.readBytes("sounds/theme.wav")).volume(60).loop(true)
Sound hit = audio.sound(assets.readBytes("sounds/hit.wav")).volume(90)

bgm.play()
hit.play()
audio.volume(80)
audio.stopAll()
```

### Full API Reference

| Class | Method | Signature | Description |
|---|---|---|---|
| `Audio` | `sound` | `(array[byte] bytes) Sound` | Decode a short sound effect |
| `Audio` | `music` | `(array[byte] bytes) Sound` | Decode a music track with pause/resume/loop |
| `Audio` | `volume` | `(int percent) Audio` | Set master volume (`0..100`), fluent |
| `Audio` | `stopAll` | `() void` | Stop all active sounds on this `Audio` handle |
| `Sound` | `play` | `() Sound` | Play or resume playback, fluent |
| `Sound` | `pause` | `() Sound` | Pause playback, fluent |
| `Sound` | `stop` | `() Sound` | Stop and rewind playback, fluent |
| `Sound` | `loop` | `(bool on) Sound` | Enable or disable looping, fluent |
| `Sound` | `volume` | `(int percent) Sound` | Set per-sound volume (`0..100`), fluent |
| `Sound` | `isPlaying` | `() bool` | Check whether the sound is currently playing |
| `Sound` | `dispose` | `() void` | Stop playback and release underlying resources |

## Map

A generic hash map (`Map[K, V]`) with separate chaining and automatic resizing. Supports operator overloading for bracket-based access.

### Creating and Populating

```velo
import "std/map"

Map[str, int] ages = new Map[str, int]()

# Operator syntax
ages["Alice"] = 30
ages["Bob"] = 25

# Method syntax
ages.put("Charlie", 35)
```

### Lookup

```velo
# operator [] returns V directly — it is at(), and raises on a missing key
int age = ages["Alice"]  # 30
int same = ages.at("Alice")  # 30 — [] is defined as at()

# get() returns ptr[V] — null if key is not found
ptr[int] val = ages.get("Alice")
if (val != null) {
    int a = val.val()
}

# getOrDefault() returns V directly, with a fallback
int eveAge = ages.getOrDefault("Eve", 0)  # 0
```

`ages["Eve"]` and `ages.at("Eve")` raise an `Error` with kind `ERR_BOUNDS` when
the key is absent — a missing key is out of range the same way `a[9]` is on a
two-element array. It is catchable like any other
[error](32-error-handling.md), but the accessors above are the direct way to
handle a key that may not be there:

```velo
Map[str, int] counts = new Map[str, int]()

# not this — it raises ERR_BOUNDS the first time a word is seen
# counts[word] = counts[word] + 1

counts[word] = counts.getOrDefault(word, 0) + 1
```

### Checking and Conditional Insert

```velo
bool has = ages.key("Bob")  # true
bool empty = ages.empty()  # false
int count = ages.len  # number of entries (a field — no parentheses)

# putIfAbsent — inserts only if key is missing, returns true if inserted
bool added = ages.putIfAbsent("Diana", 28)  # true
bool again = ages.putIfAbsent("Diana", 99)  # false, value stays 28
```

### Removing Entries

```velo
bool removed = ages.del("Charlie")  # true
bool noop = ages.del("Charlie")  # false (already gone)
```

### Iterating

```velo
array[str] k = ages.keys()  # array of all keys
array[int] v = ages.vals()  # array of all values

int i = 0
while (i < k.len()) {
    # process k[i] and v[i]
    i = i + 1
}
```

### Clearing

```velo
ages.clear()
# ages.len is 0, ages.empty() is true
```

### Automatic Resizing

The map starts with capacity 16 and doubles when the load factor exceeds 75%. All entries are rehashed into the new table automatically. This is transparent — no API changes are needed:

```velo
Map[int, int] big = new Map[int, int]()
int n = 0
while (n < 100) {
    big[n] = n * n
    n = n + 1
}
# capacity has grown automatically, all 100 entries are accessible
```

### Full API Reference

| Method / Operator | Signature | Description |
|---|---|---|
| `operator []` | `(K key) V` | Lookup by key |
| `operator []=` | `(K key, V value) void` | Insert or update |
| `put` | `(K key, V value) void` | Insert or update |
| `get` | `(K key) ptr[V]` | Lookup (null if missing) |
| `getOrDefault` | `(K key, V defaultValue) V` | Lookup with fallback |
| `at` | `(K key) V` | Get value directly (error if missing) |
| `key` | `(K key) bool` | Check key existence |
| `val` | `(V value) bool` | Check if value exists |
| `putIfAbsent` | `(K key, V value) bool` | Insert if missing, returns true if inserted |
| `del` | `(K key) bool` | Remove entry, returns true if found |
| `keys` | `() array[K]` | All keys as array |
| `vals` | `() array[V]` | All values as array |
| `arr` | `() array[tuple[K, V]]` | All entries as array of tuples |
| `clear` | `() void` | Remove all entries |
| `empty` | `() bool` | Check if map has no entries |
| `len` | `int` (field) | Number of entries |

## Random

`Random` is a pure-Velo reimplementation of `java.util.Random` — the same 48-bit
linear congruential generator (multiplier `0x5DEECE66D`, addend `0xB`, modulus
`2^48`), so a given seed produces **exactly** the same sequence as the JVM.

```velo
import "std/random"

Random r = new Random(42)  # seed it like java.util.Random(long)
r.nextInt()  # -1170105035 (same as the JVM)
r.nextIntBound(100)  # uniform in [0, 100)
r.nextBoolean()  # true / false
r.nextFloat()  # float in [0, 1)
r.setSeed(12345)  # reseed in place
```

Velo has no `double`, so the `nextDouble` and `nextGaussian` parts of
`java.util.Random` are intentionally omitted (as is `nextLong` — the generator
is written with 32-bit `int` arithmetic). Because Velo has no method
overloading, the bounded draw is named `nextIntBound` rather than overloading
`nextInt`.

### Full API Reference

| Method | Signature | Description |
|---|---|---|
| constructor | `(int seed)` | Seed the generator (like `java.util.Random(long)`) |
| `setSeed` | `(int seed) void` | Reseed in place |
| `nextInt` | `() int` | Next pseudorandom 32-bit `int` (full range) |
| `nextIntBound` | `(int bound) int` | Uniform `int` in `[0, bound)` |
| `nextBoolean` | `() bool` | Next pseudorandom `bool` |
| `nextFloat` | `() float` | Uniform `float` in `[0, 1)` |

## Encoding & Compression

Pure-Velo modules for byte-level work. Each exposes a class and a ready-made
global instance you can use directly after importing:

```velo
import "std/base64"
import "std/crc32"
import "std/deflate"
import "std/zip"
import "std/str"  # for .bytes()

# Base64 — text in, text out
str encoded = base64.encode("hello")  # "aGVsbG8="
str decoded = base64.decode(encoded)  # "hello"

# CRC-32 checksum of a byte array
int sum = crc32.checksum("hello".bytes())  # 907060870

# Raw DEFLATE compression (inflate with any standard zlib, wbits = -15)
array[byte] packed = rawDeflate.compress("hello".bytes())

# Build a single-entry ZIP archive
array[byte] archive = zip.create("hello".bytes(), "greeting.txt")
```

| Module | Global | Method |
|---|---|---|
| `std/base64` | `base64` | `encode(str) str`, `decode(str) str` |
| `std/crc32` | `crc32` | `checksum(array[byte]) int` |
| `std/deflate` | `rawDeflate` | `compress(array[byte]) array[byte]` |
| `std/zip` | `zip` | `create(array[byte] data, str entryName) array[byte]` |

---

[Previous: Modules and Imports ←](16-modules-and-imports.md) | [Next: Running Programs →](18-running-programs.md)

