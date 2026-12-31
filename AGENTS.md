# AGENTS.md — SoraPaper Repository Rules & Invariants

This repository (`Adminmikun/SoraPaper`, branch `ver/26.2`) is a high-performance hard-fork of `PaperMC/Paper` built via `paperweight-patcher`. Any human or AI agent contributing to this codebase MUST follow these hard invariants without exception.

---

## 1. Version Pins (DO NOT UPGRADE UNPROMPTED)
- **Minecraft / Paper Upstream:** `PaperMC/Paper` `ver/26.2` (`e4d6dfd1597968e78a3d405dce73d1d1f14a4b81`)
- **Java Toolchain:** JDK `25` HotSpot LTS (`JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64` in CI/devboxes)
- **Gradle:** `9.4.1` (`paperweight-patcher 2.0.0-beta.21`, `paperclip:3.0.4`)
- **Native Transport / Compression:** Netty `4.2.17.Final`, `com.velocitypowered:velocity-native:4.4.1`
- Do not upgrade Gradle, paperweight, or Minecraft targets right before Staging freeze unless explicitly instructed.

---

## 2. Hard Gameplay, ABI & Compatibility Invariants
1. **Vanilla Hopper & Item Sorter Parity (ImpulseSV / MIS):**
   - Never apply shared `setCooldown()` on full destination containers that would block `suckInItems()`.
   - Keep `opt.hopper-full-push-cooldown-ticks: 0` by default; `sorapaper$pushCooldown` only gates push attempts and is skipped when `InventoryMoveItemEvent` is cancelled.
   - Always restore temporary `origStack.setCount(1)` mirrors inside `try / finally` around `callPushMoveEvent` and `callPullMoveEvent`.
   - Keep `Direction.DOWN` in `HopperBlockEntity#lithiumInsert` (source-face extraction check; `WorldlyContainer` hoppers are excluded earlier).
   - Never rely on Java `assert` for production safety (`-ea` is off in production); use explicit runtime guards (`if (takenItem.isEmpty()) continue;`).
2. **Record & NMS ABI Safety:**
   - Keep `net.minecraft.world.item.component.ItemLore` as a genuine Java `public record` (`ItemLoreFastEquals` accelerates equality without changing record ABI).
   - Keep Paper's `EntityScheduler` (`0017`) intact.
   - Preserve the non-null `FallingBlockEntity` return contract of `FallingBlockEntity.fall(...)` to avoid caller NPEs; throttle via tick rescheduling (`FallingBlockRetryHelper`) so sand/gravel/suspicious-sand/scaffolding never float permanently.
3. **Anticheat (Vulcan/Grim), Bedrock (Geyser/Floodgate) & Litematica Safety:**
   - Never drop `ServerPlayer` position/rotation/motion packets in `ReduceUselessPackets`.
   - Keep Priority Flush enabled for `Ping`, `KeepAlive`, `DamageEvent`, `HurtAnimation`, self-`SetEntityMotion`, `PlayerPosition`, `BlockChangedAck`, and `Container*` packets.
   - Keep `network.lazy-execute-non-flush` as a separate toggle from `priority-flush` (ProtocolLib compatibility).
   - Keep `fps.tracking-range.{players,projectiles,monsters,animals,display}: -1` by default so `spigot.yml` ranges (`players=128`) are inherited; only `decoration` and `items` scale dynamically.
   - Keep `minecraft:allay` (plus `warden`, `copper_golem`, `creaking`, `breeze`, named/PDC entities) exempt from DAB, and keep `chest`/`sign`/`banner` chunk caps at `-1`.
4. **Adaptive Scaler Safety:**
   - `adaptive-scaler.simulation-distance.max` and `view-distance.max` default to `-1` (auto-detect each world's real Moonrise baseline) and MUST NEVER raise a world above its configured server baseline.
   - `adaptive-scaler.observe-only` defaults to `true` and `adaptive-scaler.simulation-distance.enabled` / `view-distance.enabled` default to `false` in `SoraConfigBootstrap` and `docs/presets/sorapaper-soramc-7t-20g.yml` so world distances are never lowered silently without admin review.
5. **Opt-In Layer 3 Defaults:**
   - `async.entity-tracker.enabled`, `async.parallel-world-ticking.enabled`, `async.pathfinding.enabled`, `network.io-uring.enabled`, `opt.simd-vector-api`, `opt.mutable-blockpos-random-tick`, and `opt.faster-random.use-for-worldgen` MUST remain `false` by default in `SoraConfigBootstrap` and `docs/presets/sorapaper-soramc-7t-20g.yml`.
6. **Thread Safety & Shutdown:**
   - Every async task submitted to executors (`mobSpawnExecutor`, `AsyncPath`, `AsyncTracker`, PWT) must log unexpected `Throwable`s (rate-limited if recurring), reset synchronization flags in `finally`, avoid reading live mutable `Entity` state off-thread, and use bounded deadlines (`SoraBoundedTaskWaiter` / `SoraLevelLifecycleHelper`) that restore `Thread.currentThread().interrupt()`.
   - Preserve original upstream packages and GPLv3/LGPLv3/MIT/Apache-2.0 headers (e.g., `org.dreeam.leaf.*`, `net.caffeinemc.mods.lithium.*`, `me.samsuik.sakura.*`).

---

## 3. Legal, Licensing & Repo Hygiene (Mojang EULA + GPL-3.0-only)
- **NEVER commit:**
  - Decompiled Mojang sources (`sorapaper-server/src/minecraft/`, `work/`, `paper-api/`, `paper-server/`)
  - Binary `.jar` files (only `gradle/wrapper/gradle-wrapper.jar` is permitted)
  - Secrets or credentials (`forwarding.secret`, `.env`, `*.pem`, `*.key`, `ghp_*`, `github_pat_*`)
  - Any code from `net.sparklypower` or unlicensed third-party repositories
- Activate the local pre-commit hygiene hook once per clone:
  ```bash
  git config core.hooksPath .githooks
  ```

---

## 4. Required Patch, Test & Verification Workflow
1. After editing any file under `sorapaper-server/src/minecraft/java/` or `paper-server/src/main/java/`, ALWAYS regenerate patches before committing:
   ```bash
   ./gradlew :sorapaper-server:fixupMinecraftSourcePatches :sorapaper-server:fixupPaperServerFilePatches :sorapaper-server:rebuildAllServerFilePatches --no-daemon
   ```
2. Run `applyAllPatches` as its **own separate Gradle invocation** before tests/packaging (Gradle 9 configuration validation):
   ```bash
   ./gradlew applyAllPatches --no-daemon
   ./gradlew :sorapaper-api:test :sorapaper-server:test check --no-daemon
   ./gradlew createPaperclipJar --no-daemon
   ```
3. Whenever changing `config/sorapaper.yml` defaults in `SoraConfigBootstrap.java`, update all 3 presets under `docs/presets/` to maintain 100% key and DAB-blacklist parity.
4. Keep commits atomic and follow Conventional Commits (`fix(scope): ...`, `feat(scope): ...`, `refactor(scope): ...`, `chore(scope): ...`).
