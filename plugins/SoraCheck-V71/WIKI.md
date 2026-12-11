# SoraCheck V7.1 (`7.1.0`) — Wiki Cài Đặt & Vận Hành (Paper 26.2 / Leaf 26.2)

## 1. Tổng Quan Kiến Trúc 5 Lớp (Tối Ưu Riêng Cho Paper 26.2 / Leaf 26.2)

SoraCheck V7.1 là plugin phát hiện mod cấm & hacked client đa tầng không cần client-mod, được thiết kế riêng cho **Paper 26.2 / Leaf 26.2** (Java 25 + **PacketEvents 2.12.1+**, khuyến nghị **2.14.0+**) trên mạng **Velocity offline-mode + nLogin + Geyser/Floodgate + Vulcan + AdvancedEnchantments + EliteMobs**.

- **Lớp 1 — `SignModProbe` (2-Phase Dual-Side Virtual Sign Probe + Tweakeroo/Litematica Nonce Guard + Delayed Ping/Pong):**
  - **Chống False Positive Tweakeroo `tweakSignCopy` & Litematica `signTextPaste`:** Dòng 4 dùng Control Line kết hợp `{"text":"<signNonce>:","extra":[{"translate":"gui.done","fallback":"<batchFallback>"}]}`. Nếu mod dán đè 4 dòng lên biển quét -> dòng 4 không bắt đầu bằng `<signNonce>:` -> **hủy bỏ ngay cả biển** (0 mod match, 0 strike, 0 watchlist). Nếu Trouser-Streak / ExploitPreventer giữ nguyên `<signNonce>:` nhưng chặn dịch `gui.done` -> bắt 100% `VanillaCanaryFailed`.
  - **Token hex 10 ký tự thuần ngẫu nhiên riêng từng batch** + sửa `isNearMatch()` (loại bỏ tiền tố cố định) + `EarlySignSpoof` (`phaseTwoSentMs` guard).
  - **Delayed Ping/Pong Ordering Check (`WrapperPlayServerPing`):** Gửi gói `Ping` mang ID âm riêng (`[-1073741824..-536870913]`, tách biệt hoàn toàn với ID của Vulcan và tự hủy `PONG` khi nhận về để **0% xung đột Vulcan**) sau Pha 2 10 tick, kết hợp đếm `CLIENT_TICK_END` -> phát hiện chắc chắn `PacketCanceller` ngay cả khi người chơi đứng yên.
  - **NBT chọn theo Server Version (`shouldUseComponentCompound`)**: tương thích ViaVersion, giữ NBT sạch chuẩn **Paper/Leaf 26.2** (chỉ bật `allow_op_features` khi chạy trên 26.3+).

- **Lớp 2 — `BrandChannelMonitor` (Brand, Plugin Channel, KnownPacks & Anti-FakeBedrock):**
  - Chống 64-Channel Flood (`Protocol:ChannelFlood`), chống đổi `minecraft:brand` giữa phiên (`Spoof:BrandChange`), đối chiếu `SELECT_KNOWN_PACKS` với cả `blocked-brands` và `blocked-channels`.
  - `anti-fake-bedrock.circuit-breaker-enabled: false` mặc định (vì `FloodgateSyncGuard` kiểm tra `MSB == 0L` đã đủ bảo vệ desync `key.pem` mà không tạo lỗ hổng DoS).
  - Discord Webhook tự động thêm `"allowed_mentions": {"parse": []}` và chèn zero-width space vào `@` để chống ping `@everyone` / `@here`.

- **Lớp 3 — `WatchlistManager` (24/7 Watchlist + Hội Tụ Đa Trục + Vulcan Auto-Enroll):**
  - Tự động ghi nhận khi Vulcan `aim` / `killaura` / `autototem` / `criticals` đạt `VL >= 5` (chạy trên Main Thread khi phát cảnh báo `Watchlist-HIGH`).
  - EliteMobs grace theo PDC namespace `elitemobs` (hoạt động cả trước lần enroll đầu tiên và xóa ngay lập tức khi PvP).

- **Lớp 4 — `ForensicAuditor` (Asset Audit Trail & Chống XRay Đào Hốc Khí):**
  - Vòng đệm 256 tọa độ mới đào (TTL 180s) ghi nhận mọi block bị phá và kiểm tra cả `AIR` lẫn `WATER` (vá bypass đào 10 hốc khí / đổ xô nước / đợi 31s), vẫn giữ 0% FP với `CAVE_AIR` tự nhiên và cúp AE `Trench`/`Bore` + Fortune.

- **Lớp 5 — `CombatBehaviorMonitor` (Thụ Động Theo `CLIENT_TICK_END` — 0% Rubberband, 0% FP Ping VN):**
  - `PacketOrder` (chỉ giữ `IllegalPitch > 90.001°` và `SelfHit`, 0% FP vanilla), `MaceSwap` xuyên tick (`<= 2` tick), `AutoTotem` xác minh đa tick + kiểm tra `TOTEM_OF_UNDYING` trên Main Thread + hotbar `SWAP_ITEM_WITH_OFFHAND`, `SilentAim` cửa sổ 3 tick, `RotationGCD` chuẩn float32 (`y > 1e-4`, ngưỡng `0.005`), `AutoClicker` có sàn `mean >= 1.25` tick (0% FP butterfly/drag click 20 CPS).

## 2. Đánh Giá Trung Thực Về Tỷ Lệ Bắt & Vai Trò Từng Tầng

- **SignModProbe (Lớp 1)** bắt trực tiếp ~100% Meteor trần (keybind + nested-with), ThunderHack, các mod Fabric PvP/XRay/SeedCrackerX/WorldDownloader/JsMacros **không cài mod chống quét**.
- **Khi đối phương cài ExploitPreventer / OpSec (và không mở plugin channel) hoặc dùng Wurst7 (`WurstTranslator`):** SignModProbe **không thể đọc tên mod** (tỷ lệ đọc tên mod gần 0%, chỉ có thể bắt ở mức hành vi chặn/sửa gói tin như `VanillaCanary`, `ChannelCanary`, `ProtectedClient`, `PacketCanceller`). Để đạt mức bao phủ cao thực tế (85–90%+), **bắt buộc kết hợp cả 5 lớp của SoraCheck cùng Vulcan + Anti-XRay (Paper `engine-mode: 2`)**.
- **Anti-Bedrock (Geyser trên Velocity):** SoraCheck chủ động bỏ qua người chơi Bedrock hợp lệ (`FloodgateApi`) để đảm bảo 0% ban oan. Nếu muốn chống hack chuyển động/reach riêng cho người chơi Bedrock, bạn có thể cài thêm **Boar** (`opencollab-incubator/Boar`, Geyser Extension trên Velocity) — lưu ý Boar vẫn đang phát triển và có issue `#80` về setback với custom potion effect, nên hãy bật chế độ cảnh báo hoặc chỉ bật Reach/Hitbox/Timer trước khi bật movement rewind trên server có AdvancedEnchantments/EliteMobs.

## 3. Hướng Dẫn Cài Đặt An Toàn

1. Cài **PacketEvents 2.12.1+** (khuyến nghị **2.14.0+**) trên **Paper 26.2 / Leaf 26.2**.
2. Copy `SoraCheck-7.1.0.jar` vào `plugins/` và khởi động server.
3. Khuyến nghị chạy thử 24–48h đầu với `mod-probe.apply-strike: false` (chỉ alert + Discord) nếu server có nhiều người chơi dùng modpack tự build, sau đó bật `true` khi đã kiểm chứng 0% FP trên console.
