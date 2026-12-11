# SoraChatGames Wiki

## 1. Lệnh & Quyền (Permissions)

| Lệnh | Quyền | Mô tả |
| :--- | :--- | :--- |
| `/cg help` | *(mặc định)* | Xem danh sách lệnh |
| `/cg top` | `sorachatgames.top` (default: true) | Mở Chest GUI bảng xếp hạng tuần |
| `/cg claim` | `sorachatgames.claim` (default: true) | Nhận Money/Item đang chờ trong hòm quà |
| `/cg stats` | `sorachatgames.stats` (default: true) | Xem thống kê cá nhân & số quà chờ |
| `/cg toggle` | `sorachatgames.toggle` (default: true) | Tự tắt/bật thông báo và tham gia minigame |
| `/cg start <chế_độ> [money\|item]` | `sorachatgames.start` (op) | Mở thủ công 1 ván ngay lập tức |
| `/cg stop` | `sorachatgames.stop` (op) | Dừng ván đang diễn ra |
| `/cg reload` | `sorachatgames.reload` (op) | Kiểm duyệt và tải lại toàn bộ YAML an toàn |
| `/cg ai generate <chế_độ> <số_lượng> [chủ_đề]` | `sorachatgames.ai` (op) | Sinh thêm câu hỏi bằng AI theo lô (cần bật trong `config.yml`) |
| *(Tự động)* | `sorachatgames.alert` (op) | Nhận cảnh báo khi có người giải nhanh bất thường |

## 2. PlaceholderAPI
- `%sorachatgames_wins%` — Tổng số lần thắng của người chơi.
- `%sorachatgames_weekly_wins%` — Số lần thắng trong tuần hiện tại.
- `%sorachatgames_best_time%` — Thời gian trả lời nhanh nhất (vd `1.84s`).
- `%sorachatgames_top_1_name%` đến `%sorachatgames_top_10_name%` — Tên người chơi Top 1–10 tuần.
- `%sorachatgames_top_1_wins%` đến `%sorachatgames_top_10_wins%` — Điểm thắng tuần của Top 1–10.

## 3. Mở rộng từ điển tiếng Việt (30.000 – 74.000 từ)
Plugin nạp sẵn 2 file văn bản UTF-8 tại `plugins/SoraChatGames/dictionary/`:
- `vietnamese_words.txt`: Mỗi dòng 1 từ ghép 2 tiếng (có thể thay hoặc dán trực tiếp bộ từ điển mở *Viet74K* vào đây — chỉ tốn ~1 MB ổ đĩa và ~5–10 MB RAM).
- `custom_words.txt`: Cụm từ riêng của cộng đồng SoraMC.

Sau khi sửa file, gõ `/cg reload` để nạp lại vào `HashSet` mà không cần khởi động lại server.

## 4. Cấu hình AI Batch Generator (Tùy chọn)
Mở `plugins/SoraChatGames/config.yml`, mục `ai-generator`:
```yaml
ai-generator:
  enabled: true
  api-url: "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
  api-key: "API_KEY_CUA_BAN"
  model: "gemini-2.5-flash"
  batch-size: 30
  write-to-staging: true
```
Chạy thử trong game:
`/cg ai generate multiple-choice 50 "Hóa học và Vật lý THPT"`
Kết quả đã lọc trùng và kiểm duyệt cấu trúc sẽ xuất ra `plugins/SoraChatGames/games/ai_staging_multiple-choice.yml` để bạn rà nhanh trước khi gộp vào `multiple-choice.yml`.

## 5. Lịch 15 phút, Xoay vòng Chế độ & Chốt chặn kinh tế 50000 tiền
- **Lịch 15 phút & không lặp chế độ (`interval-seconds: 900`)**: Cứ sau 15 phút hệ thống tự mở 1 ván mới và đi theo hàng đợi xoay vòng không lặp giữa 7 chế độ (không bao giờ lặp lại 2 ván cùng loại liên tiếp, kể cả sau `/cg start` hay `/cg reload`).
- **Playtime 3 giờ (`min-playtime-minutes: 180`)**: Plugin đọc `Statistic.PLAY_ONE_MINUTE` (đơn vị ticks: `180 * 1200 = 216.000 ticks`) trên Main Thread. Người chơi mới `< 3h` thắng vẫn được vinh danh và nhận `fallback-item-reward` trong `rewards.yml`.
- **Trần ngày & Reset tuần**: Mọi mốc ngày (`daily_money_claims`) và tuần (`ISO week`) tính theo `timezone: "Asia/Ho_Chi_Minh"`, lưu bền trong `sorachatgames.db` (SQLite WAL), không bị mất hay phát trùng khi server restart.
- **Velocity Forwarding**: Nếu console báo cảnh báo IP loopback `127.0.0.1`, hãy kiểm tra lại cấu hình `player-info-forwarding-mode = "modern"` giữa Velocity và Leaf để bộ đếm unique IP hoạt động chính xác.
