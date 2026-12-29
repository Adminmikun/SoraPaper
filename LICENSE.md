# SoraPaper License & Third-Party Attribution

## 1. Combined Fork & Binary License (`GPL-3.0-only`)

**SoraPaper** is a hard fork of [PaperMC/Paper](https://github.com/PaperMC/Paper) (branch `ver/26.2`) inheriting licenses from upstream Bukkit, CraftBukkit, Spigot, Paper, and the explicitly licensed open-source performance projects attributed below.

- **Combined Server Patches, Fork Source Code & Executable Paperclip Binaries:** Licensed under the **GNU General Public License v3.0 only (`GPL-3.0-only`)** — verbatim text in [`licenses/GPL-3.0.txt`](licenses/GPL-3.0.txt).
- **Paperweight Build Tooling & Gradle Scaffold Files:** Licensed under the **MIT License (`MIT`)** — verbatim text in [`licenses/MIT.txt`](licenses/MIT.txt).
- **Individual Patch Headers:** Patches derived from upstream projects retain their original `Author:` lines, copyright headers, and SPDX license designations (`MIT`, `GPL-3.0-only`, `LGPL-3.0-only`, or `Apache-2.0`), all of which are legally compatible one-way into the combined **`GPL-3.0-only`** work.
- **Verbatim License Texts Bundled:**
  - [`licenses/GPL-3.0.txt`](licenses/GPL-3.0.txt)
  - [`licenses/LGPL-3.0.txt`](licenses/LGPL-3.0.txt)
  - [`licenses/MIT.txt`](licenses/MIT.txt)
  - [`licenses/Apache-2.0.txt`](licenses/Apache-2.0.txt)

---

## 2. Mojang EULA & Minecraft Server Distribution Rules (MC 26.1+ Unobfuscated)

Even though Minecraft: Java Edition 26.1+ ships unobfuscated server bytecode, Mojang Studios retains full copyright over the vanilla Minecraft server JAR and assets.

1. **Paperclip-Only Binary Distribution:** Any distributed binary **MUST** be packaged exclusively via **`./gradlew createPaperclipJar`** (`PaperMC/Paperclip`, MIT). Paperclip contains only binary diff patches (`bsdiff`) and hashes, downloading Mojang's official vanilla server JAR directly from Mojang's CDN at runtime. Distributing a pre-patched or fat Mojang `server.jar` is strictly prohibited.
2. **No Mojang Sources in Version Control:** Extracted or decompiled Minecraft server sources (`*-server/src/minecraft/`, `work/`, `.gradle/caches/paperweight/`) **MUST NEVER** be committed or pushed to Git. Only minimal patch diff hunks and original Java/Gradle files are stored in this repository.
3. **Explicit EULA Acceptance:** SoraPaper never auto-accepts `eula.txt`; server operators must explicitly accept the [Minecraft EULA](https://aka.ms/MinecraftEULA).

---

## 3. Private Execution vs. Public Distribution (`GPL-3.0` §§4–6)

- **Private / Internal Server Execution:** Running a self-built SoraPaper server strictly on private infrastructure (without conveying the binary to third parties) does **not** trigger GPL-3.0 §6 public source disclosure obligations.
- **Public Distribution (Conveying a Paperclip JAR to Any Third Party):** Whenever a compiled Paperclip JAR is distributed outside the operator's organization, the distributor **MUST**:
  1. Provide complete, **unobfuscated** Corresponding Source (all `.patch` files, `sorapaper-api/src/`, `sorapaper-server/src/`, Gradle build files, and the exact upstream `PaperMC/Paper` commit SHA) under **`GPL-3.0-only`**.
  2. Preserve all upstream copyright notices, patch `Author:` headers, `// Gale` / `// Leaf` / `// Lithium` markers, and include verbatim license files (`licenses/*.txt`) per GPL-3.0 §4.
  3. Include prominent modification notices with dates on modified files/patches per GPL-3.0 §5(a).

---

## 4. Upstream Project Attribution & Provenance Ledger

Every third-party optimization incorporated into SoraPaper is sourced strictly from repositories with explicit, GPL-3.0-compatible licenses:

| Upstream Project | Repository | License | Attributed Authors / Scope in SoraPaper |
| :--- | :--- | :--- | :--- |
| **Paper** | `PaperMC/Paper` (`ver/26.2`) | `GPL-3.0` (dual-`MIT` for listed contributors) | Base Minecraft 26.2 server platform, Moonrise Starlight/Chunk System, Anti-Xray, Hopper & EntityScheduler upstream patches. |
| **Paperclip** | `PaperMC/Paperclip` (`3.0.4`) | `MIT` | Copyright (c) 2021 Kyle Wood (DenWav) & PaperMC Contributors — `bsdiff` Paperclip binary launcher. |
| **Paperweight** | `PaperMC/paperweight` (`2.0.0-beta.21`) | `MIT` | PaperMC Contributors — `paperweight-patcher` Gradle build toolchain. |
| **Velocity Native** | `PaperMC/velocity` (`velocity-native`) | `MIT` | Velocity Powered / PaperMC Contributors — native `libdeflate` compression & cipher JNI bindings. |
| **Leaf** | `Winds-Studio/Leaf` (`ver/26.2`, selected `ver/26.3` bugfixes) | `GPL-3.0-only` binaries; `MIT` / `GPL-3.0` / `LGPL-3.0` / `Apache-2.0` per patch header | Copyright (c) 2022–2026 Leaf authors & contributors (Dreeam, HaHaWTH, hayanesuru, lilingfengdev, MrlingXD, OverwriteMC, Taiyou, et al.) — ServerEntity/canSee/MC-117075 ports, BlockState tag/pathType cache, PalettedContainer/DataComponent/equipment opts, DAB 26.2+fixes, Async Mob Spawning, Petal Async Pathfinding (#943), Netty `lazyExecute` & `io_uring`, Multithreaded Tracker (`0270`/`0331`), PWT base (`0188`/`0189`/`0047`/`0048`/`0054`). |
| **Gale** | `GaleMC/Gale` (`ver/26.2`) | `GPL-3.0` (Paperweight files `MIT`; branding/images excluded) | Copyright (c) 2022–2026 Gale authors & contributors (Martijn Muijsers, Dreeam, noramibu, RuleGaed, et al.) & Airplane contributors (TECHNOVE) — `PathTypeCache` sizing, `SpatialGrid` `Mob#checkDespawn`, `NaturalSpawner` Nether Fortress no-chunk-load, `RandomSource` reuse. |
| **Lithium** | `CaffeineMC/lithium` | `LGPL-3.0-only` | Copyright (c) CaffeineMC / JellySquid & Lithium Contributors — Sleeping Block Entities (via Leaves/Leaf), equipment tracking (`ChangePublisher`), combined heightmap update, Brain memory lookup reduction. |
| **Leaves** | `LeavesMC/Leaves` | `GPL-3.0` (listed contributors `MIT`) | LittleChest, Helvetica Volubi & Leaves Contributors — Paper/Bukkit port of Lithium Sleeping Block Entities & item max-stack-size caching. |
| **Pufferfish (OSS)** | `pufferfish-gg/Pufferfish` | `GPL-3.0` (`PATCH-LICENSE`) | Pufferfish Contributors (open-source repository only; no proprietary Pufferfish+ code) — Dynamic Activation of Brain (DAB), Async Mob Spawning origins, chunk-tick random optimizations. |
| **Purpur** | `PurpurMC/Purpur` | `MIT` | Copyright (c) 2019–2026 PurpurMC — API/patch compatibility references (note: buggy `0158` entity packet drop is **excluded**). |
| **Sakura** | `Samsuik/Sakura` (`ver/26.2.x`) | `MIT` | Samsuik & Slice Contributors — Slice foreign entity metadata reduction (`0007`, excludes `ServerPlayer`) and FallingBlock column limits (`0028`). |
| **DivineMC** | `BX-Team/DivineMC` (`ver/26.2`) | `GPL-3.0` | BX-Team & DivineMC Contributors — XP orb clumping (`0045`) and PWT `explosionDensityCache.clear()` placement reference. |
| **C2ME (Open-Source Modules)** | `RelativityMC/C2ME-fabric` | `LGPL-3.0-only` | ishland & C2ME Contributors — `DensityFunction` JVM bytecode compiler (ported via Leaf `0327`; excludes proprietary `c2me-opts-accel-opencl/`). |

### Unlicensed Upstream Exclusion Guarantee

`SparklyPower/SparklyPaper` does **not** contain a repository `LICENSE` file. To maintain unambiguous legal compliance, **ZERO standalone unlicensed source files from `SparklyPower/SparklyPaper` are copied into SoraPaper**. All comparable functionality is either sourced from explicitly licensed `Winds-Studio/Leaf` patches (e.g., Paper PR #9970 `GPL-3.0-only`, Fish PWT API `MIT`, Leaf `GPL-3.0-only` ports) or written **clean-room** by SoraPaper contributors under `GPL-3.0-only` (including `SoraBoundedTaskWaiter` timeout enforcement, per-world `/mspt` formatting, `SoraAdaptiveScaler`, `PriorityFlushClassifier`, `ParticleThrottleBucket`, `TrackingRangeSplit`, and `ChunkDrawCallCaps`).
