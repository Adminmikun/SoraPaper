# SoraPaper (`ver/26.2`)

**SoraPaper** là bản hard-fork hiệu năng tối đa trực tiếp từ [`PaperMC/Paper`](https://github.com/PaperMC/Paper) (nhánh `ver/26.2`, Java 25, unobfuscated Mojang Mappings) được thiết kế cho **SoraMC** và các máy chủ sinh tồn / mạng lưới quy mô lớn (scale từ container **7 threads / 20 GB** đến backend dedicated **300–500 players**), hỗ trợ chuyển đổi linh hoạt giữa chế độ **`proxy` (Velocity)** và **`standalone`** mà không làm hỏng vanilla contraption, anticheat hay cross-play Bedrock.

---

## 1. Kiến Trúc & Điểm Nổi Bật / Architecture Highlights

- **Lockstep Paper 26.2 Toolchain:** `PaperMC/Paper@ver/26.2` (`e4d6dfd1597968e78a3d405dce73d1d1f14a4b81`), `io.papermc.paperweight.patcher` `2.0.0-beta.21`, Gradle `9.4.1`, JDK 25, `paperclip:3.0.4`.
- **Zero-Overhead Config (`SoraStaticConfig` + `SoraRuntimeConfig`):** Nạp `config/sorapaper.yml` trong `Main#main` **trước `Bootstrap.bootStrap()`** để HotSpot C2 JIT constant-fold các nhánh nóng (`public static final boolean`), đồng thời cho phép reload nóng các tham số số học & whitelist qua `/sorapaper reload`.
- **Layer 1 — Hot Paths & Zero-Allocation (Vanilla-Safe):**
  - `Lithium Sleeping Block Entities` (`0299`+`0300`) — tối ưu hopper/lò/rương với **100% độ tương thích ImpulseSV/MIS item sorter** (không dùng kiểu `setCooldown` khóa `suckInItems`).
  - `ServerEntity#sendChanges` (`Vec3` identity skip), `CraftPlayer#canSee` (`Object2ObjectOpenHashMap` + `isEmpty()`), `BlockEntityTickersList` (MC-117075) + 2-register `lastChunkKey` cache, 3-hook `BlockStateBase` tag/pathType cache, `PathTypeCache` 32K, `SpatialGrid` `Mob#checkDespawn`, `PatchedDataComponentMap#equals` (giữ `ItemLore` là `record`), `C2ME DensityFunction` bytecode compiler, không load chunk đồng bộ khi lan cỏ / kiểm tra Nether Fortress.
- **Layer 2 — AI & Mob Spawning:**
  - `Lithium` Brain/GoalSelector/Sensing micro-opts; **Hardened DAB 26.2** (phủ mọi Brain mob 26.2 mới, mặc định blacklist `minecraft:allay` + miễn trừ entity có `CustomName`/foreign PDC như `EliteMobs`/`SoraPet`); **JMM-safe Async Mob Spawning** (`volatile` + `try/finally`) kèm công tắc `opt.optimize-mob-spawning-chunks` (có thể đặt `false` để khôi phục đúng thứ tự chọn chunk spawn vanilla của Paper cho mob farm kỹ thuật); **Short-Path Guarded Async Pathfinding** (`min-async-distance: 8`, `CALLER_RUNS` only).
- **Layer 4 — Netty Priority Flush & Dual Deployment (`proxy` / `standalone`):**
  - Tách luồng flush thông minh: flush tức thì (`0 ms` delay) cho `ClientboundPingPacket` (`Vulcan`/`Grim`), `KeepAlive`, `DamageEvent`, `HurtAnimation`, self-`SetEntityMotion`, `PlayerPosition`, `BlockChangedAck` (`Litematica`), và gói `Container*` (`DeluxeMenus`/Bedrock); tách riêng công tắc `network.lazy-execute-non-flush: true` cho batch cuối tick bằng Netty `lazyExecute` (có thể tắt riêng nếu dùng `ProtocolLib` mà vẫn giữ Priority Flush).
  - Hỗ trợ `epoll` mặc định & opt-in `io_uring` (`Netty 4.2.17+`, yêu cầu `use-native-transport=true` và `network-compression-threshold=-1`; giữ `epoll` ở chế độ `standalone` khi bật nén).
- **Section 5 — Client FPS Protection & `SoraAdaptiveScaler`:**
  - `ReduceUselessPackets` an toàn tuyệt đối cho `Vulcan` & `Geyser` (chỉ dùng bộ 3 an toàn: Airplane `0016` + Lithium equipment `0241` + Slice `Sakura 0007` — loại bỏ hoàn toàn các patch lỗi `Leaf 0158`/`0286`).
  - Tách riêng `TrackingRange` `decoration` (`32`) & `items` (`28`) khỏi `players`/`projectiles`/`monsters`/`animals`/`display` (mặc định `-1` **kế thừa trực tiếp `spigot.yml`** — giữ nguyên Paper `players: 128`, không bao giờ cắt tầm nhìn cung thủ hay co Player/Arrow/TNT/Allay).
  - Runtime draw-call caps (`item-frame: 128` tương thích tốt với map-art `SoraDraw`, `chest`/`sign`/`banner: -1` bảo vệ kho đồ & `Litematica`; `falling-block: 64` tự hẹn lại block tick khi chạm trần nên cát/sỏi/cát khả nghi **không bao giờ treo lơ lửng**), chunk resend qua Anti-Xray (`>= 512` blocks), **Particle LOD token bucket** (nhận diện Bedrock bằng Floodgate UUID prefix không tốn proxy roundtrip) và **`SoraAdaptiveScaler`** tự đọc baseline thật từ Moonrise (`max: -1`, hồi phục đủ về đúng baseline của từng world và không bao giờ đẩy vượt mức cấu hình gốc).
- **Layer 3 — Opt-In Heavy Multithreading (Mặc định `false`):**
  - **Hardened Async Entity Tracker** (`0270`+`0331` post-entity-tick read barrier, FIFO main-thread drain, tự nhận diện Citizens, bounded `Future#get(timeout)`).
  - **Hardened Parallel World Ticking** (đã vá race `explosionDensityCache.clear()`, bounded `Future#get(timeout)` + Watchdog thread dump, mặc định `STRICT`, Per-World `/mspt`).

---

## 2. Quick Start & Build Instructions (JDK 25)

### Yêu cầu / Requirements
- **JDK 25 LTS HotSpot** (OpenJDK / Eclipse Temurin 25 bản đầy đủ — **tránh `-headless` JRE và OpenJ9** vì làm hỏng `Spark`; khi dùng ZGC trên JDK 25 chỉ truyền `-XX:+UseZGC`, không dùng `-XX:+ZGenerational` đã lỗi thời).
- **Geyser / Cross-Play trên 26.2:** Đảm bảo cài `ViaVersion` phù hợp, đặt `enforce-secure-profile=false` trong `server.properties`, và bật `handle-pings-as-inv-acknowledgements: true` trong cấu hình `ViaBackwards`.
- **RAM build cục bộ:** tối thiểu `8–12 GB` RAM và `20 GB` ổ trống *(nếu quản trị trên điện thoại/Termux, hãy lấy trực tiếp artifact Paperclip JAR từ tab **GitHub Actions** hoặc **Releases** — không cần build local!)*.

### Lệnh Build Paperclip JAR

```bash
# 1. Áp toàn bộ upstream Paper 26.2 + SoraPaper patches
./gradlew applyAllPatches --no-daemon

# 2. Chạy bộ kiểm thử tự động JUnit 5 trên Java 25
./gradlew test check --no-daemon

# 3. Đóng gói Paperclip JAR chuẩn Mojang EULA
./gradlew createPaperclipJar --no-daemon
```

File đầu ra nằm tại `sorapaper-server/build/libs/sorapaper-paperclip-26.2.*.jar`.

---

## 3. Presets & Deployment Modes (`proxy` vs `standalone`)

Sao chép preset phù hợp vào `config/sorapaper.yml` trước khi khởi động:

| Preset | Đường dẫn | Phù hợp cho |
| :--- | :--- | :--- |
| **SoraMC Default (`proxy`)** | [`docs/presets/sorapaper-soramc-7t-20g.yml`](docs/presets/sorapaper-soramc-7t-20g.yml) | Pterodactyl **7 threads / 20 GB RAM** sau Velocity 4.4.1 + Geyser/Floodgate + Vulcan + vanilla item sorters/Allays/Litematica |
| **Scale 300–500 Players (`proxy`)** | [`docs/presets/sorapaper-scale-500p-proxy.yml`](docs/presets/sorapaper-scale-500p-proxy.yml) | Dedicated **16 cores / 32–64 GB RAM** (Generational ZGC + JEP 519) sau Velocity, `async.pathfinding: true`, adaptive sim-distance `3..8` |
| **Standalone (`standalone`)** | [`docs/presets/sorapaper-standalone.yml`](docs/presets/sorapaper-standalone.yml) | Server chạy độc lập không proxy (`online-mode=true`, bật nén native `libdeflate` `threshold: 256`, tăng `netty-io: 4`) |

---

## 4. Lệnh Quản Trị / Operator Commands

| Lệnh | Quyền | Chức năng |
| :--- | :--- | :--- |
| `/sorapaper status` | `sorapaper.command.status` | Xem chế độ `proxy`/`standalone`, ngân sách thread pool, trạng thái `SoraAdaptiveScaler` từng world & cờ tối ưu đang bật |
| `/sorapaper mspt` | `sorapaper.command.mspt` | Xem bảng **Per-World MSPT** (`5s / 10s / 1m`) để soi chính xác world nào đang nghẽn |
| `/sorapaper reload` | `sorapaper.command.reload` | Tải lại các tham số runtime (`SoraRuntimeConfig` / `SoraWorldConfig`: DAB, tracking, caps, particles, scaler) không cần restart |

---

## 5. Tài Liệu Kỹ Thuật / Documentation

- **JVM Java 25, G1GC vs Generational ZGC, Linux THP, CCD Pinning & Velocity Sizing:** [`docs/JVM-AND-OS-TUNING.md`](docs/JVM-AND-OS-TUNING.md)
- **Benchmark A/B Spark, JDK 25 JFR (`sorapaper-bench.jfc`), Cgroup Telemetry & Staging QA:** [`docs/BENCHMARKING-AND-SPARK.md`](docs/BENCHMARKING-AND-SPARK.md)
- **JDK 25 JFR Profile (0ms `ZAllocationStall`):** [`docs/jfr/sorapaper-bench.jfc`](docs/jfr/sorapaper-bench.jfc)

---

## 6. Bản Quyền & Pháp Lý / Mojang EULA & GPLv3 Compliance

- **Giấy phép:** Combined fork và Paperclip binary phát hành theo **`GPL-3.0-only`**; Paperweight build files theo `MIT`. Toàn bộ danh sách ghi công upstream (`Paper`, `Paperclip`, `Leaf`, `Gale`, `Lithium`, `Leaves`, `Pufferfish`, `Purpur`, `Sakura`, `DivineMC`, `C2ME`) và bản sao nguyên văn 4 giấy phép (`GPL-3.0`, `LGPL-3.0`, `MIT`, `Apache-2.0`) nằm trong [`LICENSE.md`](LICENSE.md) và thư mục [`licenses/`](licenses/).
- **Không mã nguồn thiếu giấy phép:** SoraPaper **không** sao chép bất kỳ file độc lập thiếu giấy phép nào từ `SparklyPower/SparklyPaper`.
- **Tuân thủ Mojang EULA:** Tuyệt đối **không** commit mã nguồn Mojang giải nén (`*-server/src/minecraft/`, `work/`) hay file `.jar` vào Git; mọi bản phân phối chỉ xuất dưới dạng **Paperclip JAR** (`createPaperclipJar`). Chi tiết xem [`LICENSE.md`](LICENSE.md).
