# SoraPaper — Benchmarking, Spark/JFR Telemetry & Staging QA Playbook

**Nguyên tắc vàng:** Tuyệt đối **không** gộp toàn bộ thay đổi rồi đẩy thẳng lên production. Mọi bản build `SoraPaper` phải đi qua quy trình **kiểm tra invariant → stress-test staging → đo A/B tuần tự từng nhóm tính năng** bằng Spark, JDK 25 JFR và telemetry cgroup Pterodactyl.

---

## 1. Quy Trình Đo A/B Tuần Tự (Staging Clone 7-Thread / 20 GB)

Dựng môi trường staging giống hệt production (`world` clone + toàn bộ ~96–98 plugin + 31–36 datapack + Velocity 4.4.1 `1 vCPU / 819 MB` + `Geyser-Velocity` 6,056 custom items + `Floodgate`).

Mỗi mốc chạy **60 phút** (**15 phút warmup JIT/chunk** + **45 phút ghi đo**), khôi phục bản sao world sạch giữa các mốc để cùng điều kiện tải:

| Mốc | Cấu hình thử nghiệm | Mục tiêu chứng minh |
| :--- | :--- | :--- |
| **`A0`** | Leaf 26.2 hiện tại + G1GC `12G` (đã xóa cờ `-Xms/-Xmx` trùng) | Điểm chuẩn thực tế hiện tại |
| **`A0-Clean`** | `A0` tắt/vá `vanilla-refresh-1.4.32` (`544–764 MB/s`) & fix `AeternumSeasons` `isBedrock()` (`~2.42 ms/t`) | Tách bạch lag do datapack/plugin khỏi lag lõi server |
| **`B1`** | `SoraPaper` Phase 1 + Phase 2 + G1GC `12G` + `-XX:+UseCompactObjectHeaders` | Đo lợi ích hot-path L1, Lithium Sleeping BE, DAB hardened, Async Mob Spawn |
| **`B1-ZGC`** *(tùy chọn)* | Như `B1` nhưng `-XX:+UseZGC -Xms14G -Xmx14G -XX:SoftMaxHeapSize=12G` *(chỉ chạy nếu alloc `< 250 MB/s`)* | Kiểm chứng `0` `ZAllocationStall` & `memory.peak < 17.5 GB` |
| **`B2`** | `B1` + Phase 3 (Netty Priority Flush, Safe `ReduceUselessPackets`, Split TrackingRange, Draw-Call Caps, Chunk Resend, Particle LOD, `SoraAdaptiveScaler`) | Đo MSPT + FPS client 1% low (Java & Bedrock) + CPU Velocity 1 vCPU (so Anti-Xray `mode: 1` vs `mode: 3`) |
| **`B3-Tracker`** *(tùy chọn)* | `B2` + `async.entity-tracker.enabled: true` *(chỉ test nếu `ChunkMap#updatePlayers > 15%`)* | Đo tỷ trọng `updatePlayers`, lock contention & độ ổn định `PacketEvents`/`Geyser`/`Vulcan` |
| **`B3-PWT`** *(tùy chọn — không dùng cho `chill`)* | `B2` + `async.parallel-world-ticking.enabled: true`, `unsafe-read-policy: STRICT` trên kịch bản `>= 2` world nặng đều nhau | Đo per-world `/sorapaper mspt` & săn sạch cross-world unsafe read |

---

## 2. Bộ Lệnh Đo Spark, JDK 25 JFR & Pterodactyl Cgroup

### 2.1. Spark & SoraPaper Console Commands

Chạy từng lệnh riêng trong console vào giai đoạn tải đỉnh (phút 15 → phút 60):

```bash
spark profiler --timeout 180
```

```bash
spark profiler --only-ticks-over 50 --timeout 300
```

```bash
spark profiler --only-ticks-over 100 --timeout 300
```

```bash
spark gc
```

```bash
spark healthreport --memory --network
```

```bash
sorapaper status
```

```bash
sorapaper mspt
```

**Chỉ số cần trích xuất từ Spark:**
- `MSPT` (`min / med / 95%ile / max`) và tỷ trọng `%` của `ServerChunkCache.tick()`, `EntityTickList.forEach()`, `ChunkMap#updatePlayers()`, `Level#tickBlockEntities()`.
- `Allocation Rate (MB/s)` và tổng GC pause time/count.
- Top 10 plugin & datapack theo % tick.

### 2.2. JDK 25 Java Flight Recorder (JFR) & Native Memory Tracking (NMT)

Thêm vào startup flags của server **staging** (dùng profile [`docs/jfr/sorapaper-bench.jfc`](jfr/sorapaper-bench.jfc) đã hạ ngưỡng `jdk.ZAllocationStall` xuống `0 ms`):

```bash
-XX:NativeMemoryTracking=summary \
-XX:StartFlightRecording=filename=sorapaper-bench.jfr,settings=docs/jfr/sorapaper-bench.jfc,dumponexit=true
```

Hoặc kích hoạt nóng trên server đang chạy:

```bash
jcmd <PID> JFR.start name=sora settings=docs/jfr/sorapaper-bench.jfc duration=45m filename=sorapaper-bench.jfr
```

Phân tích file `.jfr` sau phiên đo:

```bash
jfr summary sorapaper-bench.jfr
```

```bash
jfr print --events jdk.ZAllocationStall,jdk.GCPhasePause,jdk.SafepointBegin sorapaper-bench.jfr
```

```bash
jfr print --events jdk.JavaMonitorEnter --stack-depth 8 sorapaper-bench.jfr
```

Kiểm tra rò rỉ bộ nhớ off-heap / Netty / native:

```bash
jcmd <PID> VM.native_memory summary
```

### 2.3. Giám Sát Cgroup v2 (Pterodactyl Container) & Velocity Proxy

Chạy trong container staging (hoặc trên host Wings đối với cgroup của container) mỗi 30 giây để phát hiện sớm **OOM cận biên** và **CFS CPU throttling** (dấu hiệu oversubscription luồng):

```bash
while true; do
  date -u +"%Y-%m-%dT%H:%M:%SZ"
  awk '{printf "mem_current_mb=%.1f ", $1/1048576}' /sys/fs/cgroup/memory.current 2>/dev/null || true
  awk '{printf "mem_peak_mb=%.1f ", $1/1048576}' /sys/fs/cgroup/memory.peak 2>/dev/null || true
  awk '/nr_throttled|throttled_usec/ {printf "%s=%s ", $1, $2}' /sys/fs/cgroup/cpu.stat 2>/dev/null || true
  echo ""
  sleep 30
done
```

Trên **Velocity 4.4.1 proxy**, ghi song song `CPU%` (nhắm `< 75%` của 1 vCPU), heap sử dụng (vs trần `819 MB` / `1.5 GB`) và độ trễ ping của client Bedrock.

---

## 3. Kịch Bản Stress-Test Thực Tế (2–4 Giờ)

Không chỉ chạy bot đứng yên hoặc đi thẳng. Chạy **40 → 80 → 120 bot** (hoặc **300–500 bot** cho preset dedicated) qua Velocity (`SoulFire` / `MCProtocolLib` 26.2) trong **2–4 giờ** với phân bổ tải thật:

- **40% sinh & tải chunk mới:** `SoraRTP` + `TerraformGenerator` + bay Elytra ở rìa world.
- **20% PvP & chiến đấu:** `PvPManager` + `Vulcan` + arena `/teamchien` (đánh knockback, cung tên, enderpearl, shield, potion).
- **20% farm & kho đồ:** Cụm hopper sorter đang hoạt động, `SmartSpawner`, `BreweryX`, Allay thu gom item.
- **10% boss & particle nặng:** `EliteMobs` đánh skill liên tục + `UltraCosmetics` bật hiệu ứng hàng loạt.
- **10% tương tác GUI & SQLite WAL:** Mở `DeluxeMenus`, `AuctionHouse`, `SoraPass`, `SoraTeam` bank/vault, dịch chuyển liên world (`world` ↔ `world_nether` ↔ `world_the_end`).
- **Người kiểm thử thật đồng thời:** Tối thiểu 1 client **Java 26.2** (kèm `Litematica` + F3/frame-time graph) và 1 client **Bedrock/PE** (qua `Geyser-Velocity` + `Floodgate`).

---

## 4. Checklist Kiểm Chứng Invariant Bắt Buộc (SoraMC QA Gates)

Tất cả các mục dưới đây **PHẢI PASS 100%** trước khi đưa lên production:

### 4.1. Rig Hopper & Vanilla Item Sorter (10.000 Ticks ≈ 8.3 Phút)
- [ ] Xác nhận config: `item-despawn-rate: 6000`, `alt-item-despawn-rate: false`, `merge-radius.item: 1.0`, `opt.lithium-sleeping-block-entities: true`, `opt.hopper-full-push-cooldown-ticks: 0`.
- [ ] Dựng cùng lúc: **ImpulseSV 5-slice sorter** + **Multi-Item Sorter (MIS)** + **Shulker Box Unloader** + **luồng nước thu item**.
- [ ] Nạp chính xác `10,000` item hỗn hợp (stackable 64, 16 và unstackable) và cho chạy hết 10.000 tick, kèm thử nghiệm làm **đầy hoàn toàn 1 rương đích** rồi rút đồ ra để kiểm chứng `Lithium Sleeping Block Entities` đánh thức hopper đúng tick.
- [ ] **Yêu cầu đạt:** `0` item thất lạc, `0` item sai ngăn, `0` hopper bị kẹt ngủ vĩnh viễn khi rương đích có chỗ trống lại.

### 4.2. Allay & DAB Whitelist (`24` Blocks)
- [ ] Đặt 1 Allay thu item và thả về Note Block ở khoảng cách **20–28 block** tính từ người chơi (lớn hơn `dab.start-distance: 12`).
- [ ] **Yêu cầu đạt:** Allay giữ nguyên 100% nhịp bay/nhặt/thả đồ (`minecraft:allay` trong `blacklisted-entities`).
- [ ] Spawn boss `EliteMobs` (có CustomName / foreign PDC) ở khoảng cách `18–24` block: boss vẫn thi triển skill đầy đủ, không bị đóng băng AI.

### 4.3. `Litematica` EasyPlace & Schematic Paste
- [ ] Dùng client Java 26.2 + `Litematica` đặt nhanh liên tục `200+` block phức tạp (slab, stair, hopper hướng xoay, chest đôi).
- [ ] **Yêu cầu đạt:** `ClientboundBlockChangedAckPacket` được Priority Flush tức thì; không xuất hiện ghost block, không bị `chunk-caps` chặn đặt chest/sign/banner (`-1`).

### 4.4. `Vulcan` Anticheat & PvP Hit Registration
- [ ] Đấu PvP 1v1 và 3v3 liên tục 15 phút (sprint-reset, knockback, cung tên, enderpearl, pearl-clutch, nước/block clutch).
- [ ] **Yêu cầu đạt:**
  - Tỷ lệ false flag của `Vulcan` (Movement / Combat / BadPackets / Ping) tăng **không quá `+5%`** (lý tưởng `0%`) so với mốc `A0`.
  - Không có hiện tượng giật xoay đầu khi nhìn hướng Nam (`yaw = 0, pitch = 0`) hoặc biến mất mũi tên/TNT.

### 4.5. Cross-Play Bedrock / `Geyser-Velocity` (6,056 Custom Items + `Floodgate`)
- [ ] Xác nhận tương thích 26.2: `ViaVersion` cập nhật đúng nhánh 26.2, `server.properties` đặt `enforce-secure-profile=false`, và `ViaBackwards` đặt `handle-pings-as-inv-acknowledgements: true`.
- [ ] Client Bedrock đăng nhập qua `sorabel.xyz` (`Floodgate` prefix rỗng), mở toàn bộ menu `DeluxeMenus` (kiểm tra chuỗi `[close]` + `<delay=3>` mở GUI plugin khác không bị tự đóng).
- [ ] Kiểm tra hiển thị **custom items**, `SoraPet` (`ArmorStand` follower), `UnlimitedNameTags`, `FancyHolograms` và quái vật đứng yên/di chuyển (không tàng hình, không đóng băng animation).
- [ ] Kích hoạt bão particle (`UltraCosmetics` + `EliteMobs` ở `< 16` block và `> 32` block): Bedrock nhận diện qua `bedrock-uuid-prefix`, giữ được telegraph boss ở gần (`< 16` block) và FPS ổn định ở xa (`> 32` block, trần `30/tick`).

### 4.6. Chuyển Đổi `deployment.mode: proxy` ↔ `standalone`
- [ ] Khởi động ở `mode: proxy` + `network-compression-threshold=-1`: log không báo cảnh báo nén, kết nối qua Velocity bình thường.
- [ ] Khởi động thử ở `mode: standalone` + `network-compression-threshold=256`: nén native `libdeflate` hoạt động sạch, client nối trực tiếp bình thường.

---

## 5. Tiêu Chuẩn Lên Production & Quy Trình Rollback

### Cổng Duyệt Lên Production (Hard Promotion Gates)
- **Hiệu năng:** Mean MSPT giảm `>= 5–10%` **HOẶC** p99 MSPT giảm `>= 15–20%` (hoặc FPS client 1% low tăng rõ rệt mà không tăng MSPT).
- **Ổn định:** `0` `ConcurrentModificationException`, `0` Watchdog dump, `0` lỗi dupe (`BetterAntiDupe`/`AuctionHouse`/`SoraTeam`), `0` hỏng dữ liệu chunk/PDC.
- **JVM & Container:** `0` `jdk.ZAllocationStall` (ngưỡng `0 ms`), `memory.peak < 17.5 GB` trên container 20 GB, `nr_throttled ≈ 0%`, CPU Velocity 1 vCPU `< 75%`.

### Quy Trình Triển Khai & Rollback Nhanh
1. Thông báo khung bảo trì và dừng server sạch (`/stop`).
2. Sao lưu toàn bộ `world*`, `plugins/`, `config/`, và file Paperclip JAR cũ ra ngoài host.
3. Thay file `sorapaper-paperclip-26.2.jar` + đặt `config/sorapaper.yml` từ preset đã kiểm chứng.
4. Khởi động lại, kiểm tra log khởi động (`0` lỗi khởi tạo plugin), chạy `/sorapaper status` và theo dõi `/spark profiler` liên tục **15–30 phút**.
5. **Nếu phát sinh hồi quy:** `/stop` → trả lại đúng 1 file JAR Leaf/Paperclip cũ + bản backup `config/` (nếu cần) → khởi động lại ngay (RTO `< 3 phút`).
