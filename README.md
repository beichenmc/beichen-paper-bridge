# BeichenMC Paper Bridge

Optional **GPLv3** JVM bridge for [BeichenMC v1.0.0-alpha.1](https://github.com/beichenmc/beichenmc). It runs **Paper / Spigot / Bukkit `.jar` plugins** alongside native Blood plugins. This alpha is distributed as source; compatibility depends on which API calls a plugin uses.

> **Scope — Paper / Spigot / Bukkit `.jar` plugins ONLY:** Fabric, NeoForge, SpongeMixin, and ASM-based mod loaders are intentionally out of scope. Use native Blood plugins for engine extensions and mods.

The native addon is **Pure Blood (`0.0.23`)** (`--emit cdylib`) plus a minimal C shim (`c_shim/jni_shim.c`, `c_shim/ffm_abi.h`); the Java runtime (`paper-bridge.jar`) and bytecode agent (`paper-bridge-agent.jar`) target **OpenJDK 25** using `java.lang.foreign` (FFM) and `java.lang.classfile` with **zero third-party bytecode dependencies**. There is **zero Rust** in this repository.

## Quick Start

### Requirements
- An **XBeichen MC** binary compiled with native-plugin support (`xb_native_abi` v1).
- **Java 25+** installed on the server host/container (auto-discovered via `JAVA_HOME` or `PATH`).
- `eula=true` in `eula.txt` (checked at runtime before any Paperclip download or patch).
- If running **Paper 26.3 (protocol 777)** plugins on **XBeichen MC 26.4 (protocol 778)**, `vanilla-data/via/mappings.bin.zlib` must be present for automatic cross-protocol translation.

### Directory Layout

```text
server/
├─ xbeichen
├─ server.toml
├─ paper-bridge.toml               ← optional config (heap size, paths, start_when_empty)
├─ plugins/                        ← native plugins
│  └─ native/
│     ├─ libxbeichen_paper_bridge.so
│     ├─ paper-bridge.jar
│     └─ paper-bridge-agent.jar
├─ paper-plugins/                  ← drop Paper / Spigot / Bukkit .jar plugins here
└─ paper-bridge-cache/             ← auto-created on first boot with .jar plugins
```

### Steps

1. Copy `libxbeichen_paper_bridge.so`, `paper-bridge.jar`, and `paper-bridge-agent.jar` into `plugins/native/`.
2. Enable native addons in `server.toml`:
   ```toml
   [native_plugins]
   enabled = true
   ```
3. Drop your Paper / Spigot / Bukkit `.jar` plugins into `paper-plugins/`.
4. Accept the Minecraft EULA (`eula=true` in `eula.txt`).
5. Start or restart XBeichen MC.

- **Zero-JVM idle mode:** When `paper-plugins/` contains no `.jar` files, the bridge skips `beichen-via`, Paperclip, FFM off-heap buffer allocation, and JVM startup completely (`libjvm.so` is never mapped; measured idle RSS delta on XBeichen MC `cf3b5be` is **+3.34 MiB** — `111.58 MiB` without addon vs `114.93 MiB` with idle addon loaded). Add `.jar` files and restart whenever you want to activate Paper plugins, or set `start_when_empty = true` in `paper-bridge.toml`.
- **Optional `paper-bridge.toml`** (in server root or `plugins/native/`):
  ```toml
  plugins_dir = "paper-plugins"
  cache_dir = "paper-bridge-cache"
  start_when_empty = false
  # via_mappings_path = "vanilla-data/via/mappings.bin.zlib"
  jvm_args = [
    "-Xms512M",
    "-Xmx1400M",
    "-XX:+UseG1GC",
    "-XX:MaxGCPauseMillis=50",
    "-XX:+ParallelRefProcEnabled",
    "-Dpaper.disableChannelLimit=true",
  ]
  ```

## Architecture

### Native addon (`pkg/xb_paper_bridge/` + `c_shim/`)
- **100% `xb_native_abi` v1 compatible:** Exports `beichen_native_addon_init`, all `AddonVtable` callbacks, `JNI_OnLoad`, and the 13 `xb_ffm_*` symbols from `libxbeichen_paper_bridge.so` (`1,036,656` bytes, `--release --opt 3 --lto full --emit cdylib`).
- `lib.blood` — `beichen_native_addon_init`, `BridgeAddon`, lifecycle callbacks, idle skip, one-shot JVM guard, protocol negotiation.
- `config.blood` — shared ABI/status constants, `AddonInitConfig` JSON codec, `BridgeConfig` defaults and strict `paper-bridge.toml` parser.
- `paperclip.blood` — EULA gate, SHA-256 verification, local Paperclip `patchonly` run, cache manifest, Java/`libjvm.so` discovery.
- `jvm.blood` — embedded JVM handle, JNI native callbacks, `AddonVtable` filling, host call/log bridge, and `@c_fn` exports for `JNI_OnLoad` and `xb_ffm_*`.
- `via_bridge.blood` — automatic cross-protocol translation via `beichen-via` `BVIA0002` `mappings.bin.zlib` (Paper 26.3 / protocol 777 ↔ XBeichen MC 26.4 / protocol 778 across Play packets, block-state IDs, and wire-encoded `ItemStack` payloads; zero overhead when protocols match).
- `c_shim/ffm_abi.h` + `c_shim/jni_shim.c` — frozen 160-byte `XbFfmBridgeTable` with compile-time `_Static_assert` checks, lazy 64B-aligned scratch/ring allocation (never allocated in idle mode), direct pure-C hot-path dispatch when `via_box == 0`, full `ViaBridge` delegation when `via_box != 0`, two-pass ring validation, and dynamic `libjvm.so` loading (`RTLD_NOW | RTLD_GLOBAL`).

### JDK 25 FFM hot-path transport (`java/bridge-core/`, `paper-bridge.jar`, `165,815` bytes)
- **Frozen 160-byte `XbFfmBridgeTable` (`abi_version = 1`):** Bootstrapped via `NativeHost.getFfmTableAddress()` (with optional `SymbolLookup.libraryLookup` fallback for standalone tests) and bound through `Linker.nativeLinker().downcallHandle(...)`.
- **Off-heap `MemorySegment` buffers (`Arena.global()`):** `256 KiB` request scratch buffer, `256 KiB` response scratch buffer (with overflow spill via `fn_overflow_len` / `fn_copy_overflow`), and `512 KiB` tick-delta ring buffer (`384 KiB` high-water auto-flush).
- **Tick-delta batching & consistency barrier:** Burst `sendRawPacket` / `broadcastRawPacket` calls, fire-and-forget entity ops (`hide`/`show`/`remove`/`mount`/`dismount`), and off-tick `setBlockStateId` writes queue as 4-byte-aligned records in the ring buffer. Any synchronous read/write, overflow, or tick/event/command/shutdown `finally` block flushes the ring first to preserve exact ordering.
- **Zero-copy `PacketPassthrough`:** Tick-thread packet forwarding encodes into a reusable `ThreadLocal<ByteBuf>` (256 KiB retained cap) and copies directly into the off-heap ring/scratch segment.
- **Seamless JNI fallback:** All 6 original `NativeHost` JNI methods remain registered and active if FFM is unavailable.

### JDK 25 `java.lang.classfile` bytecode agent (`java/bridge-agent/`, `paper-bridge-agent.jar`, `35,952` bytes / `35.1 KiB`)
- **Zero third-party bytecode dependencies:** Replaces ByteBuddy completely with the JDK 25 standard `java.lang.classfile` API, shrinking `paper-bridge-agent.jar` from **9,310,090 bytes (8.88 MiB)** to **35,952 bytes (35.1 KiB)** (**259.0× smaller**, **0** `net/bytebuddy` entries).
- **O(1) `ClassFileTransformer`:** Dispatches target classes through a `Map<String, ClassRule>` keyed by internal JVM binary name; non-target classes return `null` immediately with zero parsing.
- **Safe hierarchy resolution:** Uses `ClassHierarchyResolver.ofResourceParsing(...)` exclusively (never `defaultResolver()`, which invokes `loadClass()` and can trigger recursive `LinkageError` inside a `ClassFileTransformer`).
- **Verified coverage:** Matches, transforms, and passes `ClassFile.of(...).verify(...)` across all **31 target Paper/CraftBukkit/NMS classes** and **150 hooked methods** in Paper 26.3 (`0 VerifyErrors`), including accurate category-2 (`long`/`double`) local slot calculation, multi-return exit hooks, `UNLOADED_SENTINEL` + `checkcast` overrides, and reflective helpers in `BridgeHooks`.

## Benchmarks (JNI vs JDK 25 FFM)

Measured by `FfmBenchmarkTest` against `dist/libxbeichen_paper_bridge.so` on OpenJDK 25 (`Warmup=50,000`, `Measure=200,000`, `RingBatch=64`, all host call counts verified `200,000/200,000`):

| Operation | JNI (ns/op) | FFM Direct (ns/op) | Speedup | FFM Ring-64 (ns/op) | Speedup |
|---|---:|---:|---:|---:|---:|
| `getBlockStateId` | 185.9 | 49.3 | **3.77×** | n/a | n/a |
| `setBlockStateId` | 160.9 | 48.7 | **3.30×** | 56.4 | **2.85×** |
| `sendRawPacket (64B)` | 400.9 | 75.7 | **5.30×** | 71.5 | **5.61×** |
| `worldQuery (highestBlockY)` | 5380.0 | 725.1 | **7.42×** | n/a | n/a |
| `entityQuery (hasPermission)` | 3448.4 | 1086.7 | **3.17×** | n/a | n/a |

*Note:* Direct FFM `setBlockStateId` beats ring-64 in loopback because ring flush runs a two-pass validator over 64 records while direct `fn_set_block` already runs in ~49 ns; ring batching pays off most on packet bursts and async/fire-and-forget mutations.

## Building & Verification

Requires **Blood `0.0.23`**, Clang 16+ (`$BLOOD_CC`), **OpenJDK 25** and **Gradle 9.8.0**.

Install the pinned Blood `0.0.23` toolchain on Linux:

```sh
curl -fsSL https://github.com/anomalyco/blood/raw/v0.0.23/tools/install/install.sh -o /tmp/blood-install.sh
sh /tmp/blood-install.sh --version 0.0.23
rm -f /tmp/blood-install.sh
export PATH="$HOME/.blood/bin:$PATH"
blood --version
```

### Native addon (Pure Blood + C shim)

```sh
blood check --all-errors
blood lint pkg/
blood test --all-reaching
mkdir -p dist
blood build xb_paper_bridge.beichen_native_addon_init --release --opt 3 --lto full --emit cdylib -o dist/libxbeichen_paper_bridge.so
```

`package.blood` compiles `c_shim/jni_shim.c` (with `c_shim/` on the include path and `-ldl`) into the same cdylib. When `jvm_args` omits `-Xss...`, the bridge automatically appends `-Xss16m` so HotSpot's primordial-thread stack guard page does not collide with XBeichen's Pure-Blood stack probes during Java → host callbacks.

### Java runtime, agent, tests, and benchmarks

```sh
cd java
gradle --no-daemon :bridge-core:jar :bridge-agent:jar test
```

Outputs are written to `java/bridge-core/build/libs/paper-bridge.jar` and `java/bridge-agent/build/libs/paper-bridge-agent.jar` (copied to `dist/`). `:bridge-core` compiles against your operator-local, EULA-accepted `paper-bridge-cache/` (populated on first run with `eula=true` in `eula.txt`); `:bridge-core:test` enables `--enable-native-access=ALL-UNNAMED` and runs `BridgeLogicTest` (31 Paper 26.3 classes / 150 hooked methods verified via `ClassFile.of().verify(...)`), `FfmTransportTest`, and `FfmBenchmarkTest` whenever `dist/libxbeichen_paper_bridge.so` is present.

GitHub Actions CI (`.github/workflows/ci.yml`) runs `blood check --all-errors`, `blood lint pkg/`, `blood test --all-reaching`, the `cdylib` release build, `:bridge-agent:test :bridge-agent:jar`, and the EULA/license/hygiene audit with zero Mojang or Paper JARs.

## Host Compatibility Note

- **Current hosts (`xbeichen >= cf2e3a0`):** `pkg/xb_server/native_bridge.blood` dispatches trusted native bridge calls through `HotLoader.invoke_unguarded` (`xb_hot_invoke_unguarded` in `pkg/xb_plugins/dl_host.c`), bypassing `xb_hot_call_guarded`'s `SIGSEGV`/`SIGBUS`/`SIGILL`/`SIGTRAP` `siglongjmp` trap handler. Embedded HotSpot runs at **full C2 JIT speed without `-Xint`**, while untrusted Tier-B `.so` plugins remain isolated under `xb_hot_call_guarded` (3-fault quarantine).
- **Older pre-`cf2e3a0` hosts only:** Hosts that still route `xb_nat_dispatch_envelope_c` through `xb_hot_call_guarded` can intercept HotSpot JIT's implicit `SIGSEGV` traps (null checks, safepoints, deopts) and `siglongjmp` out of `try_with_box_mut<NativeDispatchEnvelope>`, causing `std.hot.hot_check` to trap on the next `box_into_inner`. Upgrade the host to `cf2e3a0` or newer; passing `-Xint` in `paper-bridge.toml` `jvm_args` is only a legacy workaround for pre-`cf2e3a0` hosts.

## Configuration

`paper-bridge.toml` is read from `server_root/paper-bridge.toml` first, then `plugins/native/paper-bridge.toml`; a missing file falls back to defaults. All keys are optional:

| Key | Default | Meaning |
|---|---|---|
| `plugins_dir` | `"paper-plugins"` | Directory scanned for user `.jar` plugins |
| `cache_dir` | `"paper-bridge-cache"` | Local Paperclip download and patched server JAR cache |
| `libjvm_path` | auto-discovered | Explicit `libjvm.so` path |
| `java_bin` | auto-discovered | Explicit `java` binary for Paperclip `patchonly` |
| `paper_version` | `"26.3"` | Pinned Paper/Minecraft version |
| `paper_build` | `277` | Pinned Paper build |
| `paper_url` / `paper_sha256` | pinned official release | Paperclip download URL and expected SHA-256 |
| `expected_protocol_version` | `777` | Protocol Paper speaks |
| `via_mappings_path` | `None` | Explicit `beichen-via` `mappings.bin.zlib` |
| `via_translated` | `false` | Active cross-protocol translation flag |
| `allow_protocol_mismatch` | `false` | Escape hatch when via translation is unavailable |
| `start_when_empty` | `false` | Boot Paper even when `plugins_dir` has no `.jar` files |
| `jvm_args` | G1GC defaults | Extra embedded JVM arguments |

## EULA & Licensing

- **GPLv3 isolation:** This optional addon lives in a separate repository licensed under the GNU General Public License v3.0 (`LICENSE`). The core server (`beichenmc/beichenmc`) and companion proxy (`beichenmc/beichenmc-proxy`) remain MIT-licensed and contain zero GPLv3 or Bukkit/Paper code.
- **Zero Mojang/Paper JARs in git:** Paperclip and Mojang server artifacts are never committed or redistributed. On first run (gated on `eula=true` in `eula.txt`), the bridge fetches the official SHA-256-verified Paperclip JAR and patches it locally under the Minecraft EULA.
- **Not an official Minecraft product.** Not approved by or associated with Mojang, Microsoft, or PaperMC.
