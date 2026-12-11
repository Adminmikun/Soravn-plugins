# SoraChatGames — Minigame Đố Vui Chat Tiếng Việt cho SoraMC (Java 25)

Plugin minigame chat cho **Leaf / Paper 1.21.4+ (Java 25)**, tối ưu cross-play **Java PC & Bedrock Mobile (Geyser + Floodgate)** trên **Velocity**.

## Tính năng nổi bật
- **Chu kỳ 6 phút/lần (`360s`)** tự động xoay vòng không lặp chế độ câu hỏi liên tiếp.
- **Chat thẳng không dùng lệnh**: người chơi chỉ cần gõ `A/B/C/D` (trắc nghiệm) hoặc đáp án trực tiếp trong chat.
- **Thưởng TIỀN (`50000` – `500000 tiền`) HOẶC Vật phẩm giá trị cao (1 trong 2, không item rác, không PlayerPoints, không quặng thô)**:
  - **Thường (72%)**: Top 1 nhận `50000 – 80000 tiền` (70%) **HOẶC** 1 vật phẩm **Hiếm** (`rare`, 30%); Top 2–3 giảm dần theo tiền hoặc tỉ lệ vật phẩm `rare`.
  - **Bạc (20%)**: Top 1 nhận `100000 – 160000 tiền` (65%) **HOẶC** 1 vật phẩm **Hiếm** (`rare`, 35%).
  - **Vàng (6%, cooldown 4 ván)**: Top 1 nhận `220000 – 320000 tiền` (55%) **HOẶC** 1 vật phẩm **Sử Thi** (`epic`, 45%: Công cụ Kim Cương Full Enchant, Khuôn Nâng Cấp Netherite, Sách Mending, Táo Vàng Phù Phép, Mảnh Shulker x2).
  - **★ Độc Đắc (2%, cooldown 12 ván, tối đa 3 lần/ngày)**: Top 1 nhận `400000 – 500000 tiền` (50%) **HOẶC** 1 vật phẩm **Cực Hiếm** (`mythic`, 50%: Công cụ Netherite Full Enchant, Lõi Nặng Heavy Core, Sao Địa Ngục, Táo Vàng Phù Phép x2, và **Elytra Full Enchant** tỉ lệ thấp 8%).
- **Top 1-2-3 giảm dần & Chặn 1 IP/ván**: báo rõ thời gian trả lời (ví dụ `Top #1 Mikun đã trả lời chính xác và nhanh nhất trong 5.00s`), chế độ phản xạ (`UNSCRAMBLE`, `REACTION`) chỉ 1 người nhanh nhất.
- **Ngân hàng câu hỏi THCS (Cấp 2) & THPT (Cấp 3) siêu phong phú**:
  - `150` câu Trắc nghiệm (`multiple-choice.yml`), `130` câu Hỏi nhanh (`trivia.yml`), `77` câu Điền khuyết/Thơ văn/Tục ngữ (`fill-blank.yml`), `107` từ Xáo chữ (`unscramble.yml`), `348` từ Ghép từ tiếng Việt, cùng bộ sinh Toán–Lý–Hóa–Tin–Sinh THCS & THPT động vô hạn.
- **Bảng Trạng Nguyên (GUI + Chat + PlaceholderAPI Hologram)**:
  - Danh hiệu Khoa Bảng: **#1 Trạng Nguyên**, **#2 Bảng Nhãn**, **#3 Thám Hoa**, **#4–10 Tiến Sĩ**.
  - Lệnh: `/cg top` (GUI Tuần/Tổng), `/cg tops [weekly|alltime|fastest]` (hoặc `/cg trangnguyen`, `/cg bxh`).

## Tạo Hologram Bảng Trạng Nguyên (DecentHolograms / FancyHolograms)
Plugin cung cấp đầy đủ PlaceholderAPI đọc trực tiếp từ RAM (không gây lag Main Thread):

```yaml
# Ví dụ DecentHolograms - Bảng Trạng Nguyên Tuần
lines:
  - "&6&l★ BẢNG TRẠNG NGUYÊN TUẦN ★"
  - "&e#1 &6[Trạng Nguyên] &f%sorachatgames_top_weekly_name_1% &7- &a%sorachatgames_top_weekly_wins_1% thắng"
  - "&e#2 &b[Bảng Nhãn] &f%sorachatgames_top_weekly_name_2% &7- &a%sorachatgames_top_weekly_wins_2% thắng"
  - "&e#3 &a[Thám Hoa] &f%sorachatgames_top_weekly_name_3% &7- &a%sorachatgames_top_weekly_wins_3% thắng"
  - "&7#4 &e[Tiến Sĩ] &f%sorachatgames_top_weekly_name_4% &7- &a%sorachatgames_top_weekly_wins_4% thắng"
  - "&7#5 &e[Tiến Sĩ] &f%sorachatgames_top_weekly_name_5% &7- &a%sorachatgames_top_weekly_wins_5% thắng"
```

Các placeholder hỗ trợ khác:
- **Tuần**: `%sorachatgames_top_weekly_name_<1..10>%`, `%sorachatgames_top_weekly_wins_<1..10>%`, `%sorachatgames_top_weekly_title_<1..10>%`, `%sorachatgames_top_weekly_line_<1..10>%`
- **Tổng (All-Time)**: `%sorachatgames_top_alltime_name_<1..10>%`, `%sorachatgames_top_alltime_wins_<1..10>%`, `%sorachatgames_top_alltime_title_<1..10>%`, `%sorachatgames_top_alltime_line_<1..10>%`
- **Tốc độ nhanh nhất**: `%sorachatgames_top_fastest_name_<1..10>%`, `%sorachatgames_top_fastest_time_<1..10>%`, `%sorachatgames_top_fastest_line_<1..10>%`
- **Cá nhân**: `%sorachatgames_wins%`, `%sorachatgames_weekly_wins%`, `%sorachatgames_best_time%`, `%sorachatgames_rank_weekly%`, `%sorachatgames_rank_alltime%`, `%sorachatgames_title%`

## Biên dịch từ mã nguồn (Java 25)
```bash
mvn clean package
```
File JAR đầu ra nằm tại `target/SoraChatGames-1.0.0.jar`.
