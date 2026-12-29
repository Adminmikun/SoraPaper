# SoraPaper — JVM (Java 25), Linux OS, Pterodactyl & Velocity Tuning Guide

Tài liệu cấu hình chuẩn hóa cho **SoraPaper 26.2** trên **OpenJDK / Eclipse Temurin 25 LTS (HotSpot)**, chia rõ theo từng quy mô hạ tầng để tránh oversubscription CPU, tránh OOM Kill trong Docker/Pterodactyl (`Exit 137`) và tránh `ZAllocationStall` trên Generational ZGC.

> [!IMPORTANT]
> **Yêu cầu bản build JVM (Bắt buộc):**
> - Dùng **OpenJDK / Eclipse Temurin 25 HotSpot** bản đầy đủ (JRE/JDK chuẩn, **tránh gói `-headless` JRE** và **tuyệt đối KHÔNG dùng Eclipse OpenJ9** vì làm hỏng `Spark` profiler và không hỗ trợ các cờ HotSpot G1/ZGC/JEP 519).
> - Trên **JDK 25**, nếu bật ZGC hãy chỉ dùng **`-XX:+UseZGC`** (chế độ non-generational ZGC đã bị xóa từ JDK 24 theo JEP 490; cờ `-XX:+ZGenerational` đã lỗi thời/obsolete).

---

## 1. Profile A — Container Pterodactyl 20 GB RAM / 7 Threads (SoraMC `chill` Mặc Định)

**Hạ tầng mục tiêu:** AMD Ryzen 9 9950X (`700%` cgroup CPU quota = 7 luồng), `20 GB` hard RAM limit, ~96–98 plugin (gồm `BlueMap`, `SoraBotHost`, SQLite WAL, `PacketEvents`, `Vulcan`), 31–36 datapack, chạy sau Velocity 4.4.1.

### 1.1. Tính toán ngân sách bộ nhớ trong Container 20 GB (`20,480 MiB`)

| Thành phần RSS bên trong Container | Ước tính thực tế | Ghi chú |
| :--- | :---: | :--- |
| **Java Heap (`-Xms` = `-Xmx`)** | **12–14 GB** | Trần an toàn tuyệt đối = `14 GB` (khuyến nghị `12 GB` ở 30–60 player) |
| Metaspace (~98 plugin + Skript + Paper 26.2) | 0.5–0.8 GB | Tăng theo số class nạp bởi plugin/Skript |
| JIT CodeCache (C2 + C2ME bytecode) | 0.25–0.35 GB | Tự quản bởi HotSpot |
| Off-heap / Direct Memory (Netty, SQLite WAL, BlueMap, SVC, PacketEvents) | 1.0–2.0 GB | **Khóa trần bằng `-XX:MaxDirectMemorySize=2G`** |
| Thread Stacks (~180–240 luồng) | 0.2–0.4 GB | Gồm Moonrise, Netty, plugin async & `SoraBotHost` |
| Cấu trúc nội bộ G1GC (Remembered Sets / Card Tables) + OS Page Cache | 1.5–2.0 GB | Chừa đệm an toàn tránh kernel OOM Killer |
| **Tổng RSS đỉnh mục tiêu** | **15.5–17.5 GB** | Giữ `< 17.5 GB / 20 GB` (`< 87.5%`) |

### 1.2. Tại sao KHÔNG dùng Generational ZGC làm mặc định ở Container 20 GB?

- **Thuế CompressedOops:** ZGC tắt CompressedOops (mọi object reference tăng từ `4 byte` → `8 byte`), khiến live heap giàu tham chiếu của Minecraft phình **+30–40%**.
- **Hiệu ứng JEP 519 (`-XX:+UseCompactObjectHeaders`):** Có hỗ trợ cùng cả G1GC và ZGC trên JDK 25, rút object header từ `12/16 byte` xuống `8 byte` (~10–15% tiết kiệm). Tuy nhiên **ZGC + JEP 519 vẫn tốn hơn G1GC + JEP 519 khoảng +20–30% live heap**, đồng thời tiêu tốn thêm CPU barrier và luồng GC đồng thời trên ngân sách chỉ có **7 luồng**.
- Khi server có nguồn cấp phát rác cao (ví dụ datapack `vanilla-refresh-1.4.32` từng ghi nhận **`544–764 MB/s`**), ZGC trong container 20 GB rất dễ rơi vào **`jdk.ZAllocationStall`** (đóng băng tick âm thầm) hoặc vượt trần `20 GB` bị Pterodactyl giết bằng **Exit 137**.

### 1.3. Startup Flags Chuẩn (Java 25 + G1GC + JEP 519)

```bash
java \
  -Xms12G -Xmx12G \
  -XX:+AlwaysPreTouch \
  -XX:+UseG1GC \
  -XX:+UseCompactObjectHeaders \
  -XX:MaxDirectMemorySize=2G \
  -XX:ParallelGCThreads=6 \
  -XX:ConcGCThreads=2 \
  -XX:+ParallelRefProcEnabled \
  -XX:MaxGCPauseMillis=130 \
  -XX:+UnlockExperimentalVMOptions \
  -XX:+DisableExplicitGC \
  -XX:G1NewSizePercent=40 \
  -XX:G1MaxNewSizePercent=50 \
  -XX:G1HeapRegionSize=16M \
  -XX:G1ReservePercent=15 \
  -XX:G1HeapWastePercent=5 \
  -XX:G1MixedGCCountTarget=4 \
  -XX:InitiatingHeapOccupancyPercent=20 \
  -XX:G1MixedGCLiveThresholdPercent=90 \
  -XX:G1RSetUpdatingPauseTimePercent=5 \
  -XX:SurvivorRatio=32 \
  -XX:+PerfDisableSharedMem \
  -XX:MaxTenuringThreshold=1 \
  -jar sorapaper-paperclip-26.2.jar --nogui
```

> [!WARNING]
> **Hai bẫy Pterodactyl bắt buộc kiểm tra trước khi khởi động:**
> 1. **Trùng cờ `-Xms`/`-Xmx`:** Một số Pterodactyl Egg tự chèn sẵn `-Xms128M -Xmx{{SERVER_MEMORY}}M` ở đầu dòng lệnh trước biến `{{EXTRA_FLAGS}}` (từng gặp lỗi `-Xms128M -Xmx16384M ... -Xms12288M -Xmx12288M`). Hãy kiểm tra Startup Command của Panel để đảm bảo chỉ có **duy nhất 1 cặp `-Xms12G -Xmx12G`**.
> 2. **KHÔNG bật `-XX:+UseLargePages -XX:+UseTransparentHugePages` trong container không có quyền root host:** Trong Docker/Pterodactyl unprivileged, `/sys/kernel/mm/transparent_hugepage/*` là read-only. Nếu host đặt `THP=always` + `defrag=always`, ép cờ LargePages sẽ gây khựng compaction nghiêm trọng; nếu host đặt `never`, JVM chỉ xả cảnh báo và fallback. Chỉ thêm 2 cờ này khi đã xác minh chính xác cấu hình THP trên host theo Mục 3.1.
> 3. **Cờ SIMD (`--add-modules=jdk.incubator.vector`):** Chỉ thêm nếu bật `opt.simd-vector-api: true` trong `config/sorapaper.yml` và đã xác nhận `avx2`/`avx512f` trong `/proc/cpuinfo` bên trong container.

### 1.4. Ngân sách 7 luồng trên Pterodactyl (Chống Linux CFS Throttling)

- `config/sorapaper.yml`: `moonrise-io: 1`, `moonrise-worker: 2`, `netty-io: 2`, `async-mob-spawning: 1`, `async.pathfinding.enabled: false`, `async.entity-tracker.enabled: false`, `async.parallel-world-ticking.enabled: false`.
- **Giới hạn luồng plugin phụ:** Đặt `BlueMap` `render-thread-count: 1` (hoặc tạm dừng render giờ cao điểm) để tổng nhu cầu CPU nền duy trì `<= 5–6` luồng, luôn chừa ít nhất 1 luồng trống cho **Main Tick Thread** không dính `nr_throttled`.

---

## 2. Profile B — Máy Chủ Dedicated / VDS 32–64 GB RAM (Scale 300–500 Players — Generational ZGC)

**Hạ tầng mục tiêu:** 16 lõi vật lý (32 vCPU, vd. AMD Ryzen 9 9950X / EPYC Zen 4–5), **32–64 GB RAM**, kết hợp preset [`docs/presets/sorapaper-scale-500p-proxy.yml`](presets/sorapaper-scale-500p-proxy.yml).

### 2.1. Startup Flags Chuẩn (Java 25 + Generational ZGC + JEP 519)

> [!NOTE]
> Từ **JDK 24+ / JDK 25**, ZGC chỉ còn duy nhất chế độ **Generational** (non-generational đã bị loại bỏ theo JEP 490). **Không** truyền `-XX:+ZGenerational` (cũ/thừa) và tuyệt đối không truyền `-XX:-ZGenerational`.

```bash
java \
  -Xms28G -Xmx28G \
  -XX:SoftMaxHeapSize=24G \
  -XX:+AlwaysPreTouch \
  -XX:+UseZGC \
  -XX:+UseCompactObjectHeaders \
  -XX:MaxDirectMemorySize=4G \
  -XX:+DisableExplicitGC \
  -XX:+PerfDisableSharedMem \
  -jar sorapaper-paperclip-26.2.jar --nogui
```

- **Quy tắc định cỡ Heap ZGC:** Cấp ít nhất **2×–2.5× dung lượng live set** (sau khi cộng thuế +20–30% tắt CompressedOops) và luôn chừa **6–8 GB RAM** cho OS/off-heap/Netty/SQLite trên máy 32–64 GB.
- **KHÔNG ép cứng `-XX:ConcGCThreads` ở giai đoạn đầu:** Generational ZGC trên JDK 25 tự co giãn số luồng GC đồng thời theo tốc độ cấp phát thực tế.
- **Giám sát bắt buộc `jdk.ZAllocationStall`:** Khi tốc độ cấp phát vượt năng lực gom rác của ZGC, luồng tick bị đóng băng âm thầm mà **không hiện** trong thống kê pause STW thông thường; đồng thời ngưỡng mặc định của JFR cho `jdk.ZAllocationStall` là **`10 ms`** (ẩn mất mọi stall 1–9ms!). Luôn đo bằng [`docs/jfr/sorapaper-bench.jfc`](jfr/sorapaper-bench.jfc) đã đặt `threshold="0 ms"`.
- **Chỉ thêm LargePages trên bare-metal đã cấu hình THP đúng chuẩn (Mục 3.1):** `-XX:+UseLargePages -XX:+UseTransparentHugePages`.

*(Thử nghiệm ZGC trên container 20 GB chỉ nên thực hiện **SAU KHI** xử lý xong các nguồn xả rác như `vanilla-refresh` xuống `< 250 MB/s`, với mức `-Xms14G -Xmx14G -XX:SoftMaxHeapSize=12G` và theo dõi sát `memory.peak < 17.5 GB` + `0` `ZAllocationStall`.)*

---

## 3. Tối Ưu Hệ Điều Hành Linux (Bare-Metal / Dedicated Host Chạy Wings)

> Các thao tác dưới đây chạy trên **Host Linux có quyền `root`**, **KHÔNG** chạy được bên trong Pterodactyl container unprivileged.

### 3.1. Transparent Huge Pages (THP) Chuẩn Oracle ZGC — Tuyệt Đối Không Đặt `always`

Chế độ `enabled=always` hoặc `defrag=always` gây *synchronous memory compaction stall*, làm tụt MSPT đột ngột dù CPU còn trống. Cấu hình chuẩn:

```bash
echo madvise > /sys/kernel/mm/transparent_hugepage/enabled
echo advise  > /sys/kernel/mm/transparent_hugepage/shmem_enabled
echo defer   > /sys/kernel/mm/transparent_hugepage/defrag
```

Lưu vĩnh viễn qua reboot bằng `/etc/tmpfiles.d/sorapaper-thp.conf`:

```text
w /sys/kernel/mm/transparent_hugepage/enabled - - - - madvise
w /sys/kernel/mm/transparent_hugepage/shmem_enabled - - - - advise
w /sys/kernel/mm/transparent_hugepage/defrag - - - - defer
```

Áp dụng ngay: `systemd-tmpfiles --create /etc/tmpfiles.d/sorapaper-thp.conf`.

### 3.2. CPU Governor & Ghim Đơn CCD Trên AMD Ryzen 9 9950X (Tránh Infinity Fabric Penalty)

Ryzen 9 9950X là CPU **2 CCD** (CCD 0: physical cores `0–7`, CCD 1: physical cores `8–15`, mỗi CCD có L3 cache 32 MB riêng). Nếu container hoặc tiến trình Java nhảy qua lại giữa CCD 0 và CCD 1 sẽ chịu độ trễ liên-CCD qua Infinity Fabric.

1. **Đặt CPU Governor sang `performance`:**
   ```bash
   cpupower frequency-set -g performance
   ```
2. **Kiểm tra cặp SMT sibling & topology CCD trên máy thực tế:**
   ```bash
   lscpu -e=CPU,CORE,SOCKET,NODE,L3
   ```
3. **Trên Pterodactyl Wings (CPU Pinning trong Panel → Server → Build Configuration):**
   - Ghim container vào **cùng 1 CCD duy nhất** (ví dụ các CPU thuộc cùng `L3=0` như `0-6` hoặc ưu tiên physical core `0,1,2,3,4,5,6` tùy đánh số SMT trên kernel của bạn).
4. **Trên Bare-Metal chạy trực tiếp (`numactl` / `taskset`):**
   - Khóa toàn bộ tiến trình vào **1 NUMA node / 1 CCD** (ví dụ `numactl --cpunodebind=0 --membind=0 ...` hoặc `taskset -c 0-7,16-23 ...`).
   - Dành riêng **1 lõi vật lý (cả 2 luồng SMT sibling)** cho Main Tick Thread nếu muốn tách tải tuyệt đối, và kiểm tra `/proc/interrupts` để đẩy **NIC IRQ affinity** sang các lõi phụ cùng NUMA node (không chung lõi với Main Tick Thread).

### 3.3. Yêu cầu nếu bật Opt-in `network.io-uring.enabled: true`

- **Bắt buộc cấu hình đồng bộ trong `server.properties`:**
  - `use-native-transport=true`
  - **`network-compression-threshold=-1`** — Netty `io_uring` yêu cầu tắt nén ở backend (chỉ dùng ở `deployment.mode: proxy` sau Velocity; **giữ `epoll` ở `deployment.mode: standalone`** khi nén đang hoạt động! SoraPaper sẽ cảnh báo và tự fallback về `epoll` nếu `network-compression-threshold != -1`).
- Linux kernel **`>= 5.15`** (khuyến nghị `6.1+` / `6.6+` / `6.12+`).
- Docker/Pterodactyl seccomp profile cho phép syscall `io_uring_setup` / `io_uring_enter` / `io_uring_register` (seccomp mặc định của Docker nhiều bản chặn `io_uring` — lúc đó hãy giữ `epoll` mặc định!).
- Kiểm tra `ulimit -l` (`RLIMIT_MEMLOCK`) đủ lớn và theo dõi native memory qua `-XX:NativeMemoryTracking=summary`.

---

## 4. Cân Đối Hạ Tầng Velocity Proxy & Geyser 26.2 (Cảnh Báo Điểm Nghẽn Thực Tế)

Khi backend `SoraPaper` chạy ở `deployment.mode: proxy` với `network-compression-threshold: -1`, **toàn bộ tải nén `libdeflate`** cùng với dịch gói tin Java ↔ Bedrock (`Geyser-Velocity`, `Floodgate`, `ResourcePackManager`, `Simple Voice Chat`) dồn sang **Velocity**.

> [!TIP]
> **Ghi chú bắt buộc cho Geyser trên Minecraft 26.2:**
> - Cài đúng bản `ViaVersion` hỗ trợ 26.2 cho mạng cross-play.
> - Đặt **`enforce-secure-profile=false`** trong `server.properties` (tránh từ chối kết nối Bedrock/cross-version).
> - Đặt **`handle-pings-as-inv-acknowledgements: true`** trong cấu hình `ViaBackwards` (giữ ổn định đồng bộ inventory/GUI với client cũ & Bedrock).

> [!CAUTION]
> **Cảnh báo cho SoraMC hiện tại:** Proxy Velocity 4.4.1 đang chạy với **`1 vCPU / 819 MB max heap`** trong khi phải gánh **`Geyser-Velocity` với 6,056 custom items**, `Floodgate`, `ResourcePackManager`, `Simple Voice Chat`, và `compression-level: 1`.
> - Nếu tăng người chơi lên `60–100+` hoặc bật **Anti-Xray `engine-mode: 3`** (tăng entropy dữ liệu chunk so với `mode: 1`), **Velocity 1 vCPU sẽ nghẽn trước backend `chill`**.
> - Luôn benchmark đồng thời CPU% + Heap của Velocity khi đổi cấu hình Anti-Xray hoặc tăng tải người chơi.

| Quy mô Online (Java + Bedrock/Geyser) | Velocity vCPU tối thiểu | Velocity Heap (`-Xms`/`-Xmx`) | `compression-level` (Velocity) | Ghi chú |
| :--- | :---: | :---: | :---: | :--- |
| **30–50 players** (hiện tại) | `1–2 vCPU` | `1024M–1536M` | `1` (ưu tiên CPU) | Nâng từ `819M` lên `1.5G` khi có 6,056 custom items Geyser |
| **100–200 players** | `2–4 vCPU` | `2G–4G` | `1–2` | Dùng `-XX:+UseG1GC -XX:+UseCompactObjectHeaders` |
| **300–500 players** | `4–8 vCPU` | `4G–8G` | `1–4` | Bật `G1GC`/`ZGC` + tách nhiều backend qua Velocity sharding |
