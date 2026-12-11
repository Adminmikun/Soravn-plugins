package vn.soramc.chatgames.game;

import vn.soramc.chatgames.model.GameModeType;
import vn.soramc.chatgames.model.QuestionEntry;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Bộ sinh câu hỏi tính nhẩm ĐỘNG thuần Java (KHÔNG dùng ScriptEngine/Nashorn) cho học sinh Cấp 2 (THCS) & Cấp 3 (THPT):
 * - Số học & Hình học THCS (tính nhẩm, chu vi/diện tích hình chữ nhật/tam giác/hình thang, định lý Pytago, giải phương trình bậc 1)
 * - Toán THPT (giai thừa, căn bậc 2, logarit cơ bản, tổ hợp C(n,2), Vi-ét, cấp số cộng, đạo hàm tại điểm)
 * - Vật lý THCS & THPT (s = v*t, F = m*a, U = I*R, P = U*I, áp suất p = F/S, nhiệt lượng Q = m*c*Δt, động năng, thế năng, bước sóng)
 * - Hóa học THCS & THPT (số mol n = m/M, khối lượng m = n*M, nồng độ mol CM, nồng độ phần trăm C%)
 * - Tin học / Sinh học / Minecraft (nhị phân -> thập phân, đổi KB/Byte, nguyên phân 2^k, ADN 2A+2G, tính stack, tọa độ Nether)
 *
 * Mọi câu sinh ra đều đảm bảo đáp án là SỐ NGUYÊN DƯƠNG chính xác tuyệt đối và chấp nhận cả đáp án kèm đơn vị.
 */
public final class DynamicSubjectGenerator {

    private record Chemical(String formula, String name, int molarMass) {
    }

    private static final List<Chemical> EXACT_CHEMICALS = List.of(
            new Chemical("H2O", "nước (H₂O)", 18),
            new Chemical("NaOH", "NaOH", 40),
            new Chemical("CO2", "CO₂", 44),
            new Chemical("CaO", "CaO", 56),
            new Chemical("H2SO4", "H₂SO₄", 98),
            new Chemical("CaCO3", "CaCO₃", 100),
            new Chemical("CuSO4", "CuSO₄", 160),
            new Chemical("Fe", "Sắt (Fe)", 56),
            new Chemical("Cu", "Đồng (Cu)", 64),
            new Chemical("O2", "khí O₂", 32),
            new Chemical("Mg", "Magie (Mg)", 24),
            new Chemical("Al", "Nhôm (Al)", 27),
            new Chemical("Zn", "Kẽm (Zn)", 65)
    );

    // Các bộ ba Pytago nguyên (a, b, c) thân thiện cho học sinh THCS
    private static final int[][] PYTHAGOREAN_TRIPLES = {
            {3, 4, 5}, {6, 8, 10}, {5, 12, 13}, {8, 15, 17},
            {9, 12, 15}, {12, 16, 20}, {7, 24, 25}, {15, 20, 25}
    };

    public QuestionEntry generateRandom() {
        final int bucket = ThreadLocalRandom.current().nextInt(100);
        if (bucket < 18) {
            return generateArithmetic();
        } else if (bucket < 38) {
            return generateMiddleSchoolMath();
        } else if (bucket < 58) {
            return generateHighSchoolMath();
        } else if (bucket < 76) {
            return generatePhysics();
        } else if (bucket < 89) {
            return generateChemistry();
        } else {
            return generateExtraSubjects();
        }
    }

    private QuestionEntry generateArithmetic() {
        final ThreadLocalRandom rng = ThreadLocalRandom.current();
        final int kind = rng.nextInt(4);
        final String expr;
        final int ans;

        switch (kind) {
            case 0 -> {
                int a = rng.nextInt(15, 95);
                int b = rng.nextInt(12, 85);
                expr = a + " + " + b + " = ?";
                ans = a + b;
            }
            case 1 -> {
                int b = rng.nextInt(12, 65);
                int ansVal = rng.nextInt(10, 75);
                int a = b + ansVal;
                expr = a + " - " + b + " = ?";
                ans = ansVal;
            }
            case 2 -> {
                if (rng.nextBoolean()) {
                    int a = rng.nextInt(4, 16);
                    int b = rng.nextInt(3, 13);
                    expr = a + " × " + b + " = ?";
                    ans = a * b;
                } else {
                    int b = rng.nextInt(3, 15);
                    int q = rng.nextInt(4, 18);
                    int a = b * q;
                    expr = a + " ÷ " + b + " = ?";
                    ans = q;
                }
            }
            default -> {
                int a = rng.nextInt(5, 20);
                int b = rng.nextInt(3, 15);
                int c = rng.nextInt(2, 7);
                expr = "(" + a + " + " + b + ") × " + c + " = ?";
                ans = (a + b) * c;
            }
        }
        return mathQuestion("Tính nhẩm", "<yellow>Tính: <white><bold>" + expr + "</bold></white></yellow>", ans);
    }

    private QuestionEntry generateMiddleSchoolMath() {
        final ThreadLocalRandom rng = ThreadLocalRandom.current();
        final int kind = rng.nextInt(5);

        return switch (kind) {
            case 0 -> { // Định lý Pytago (Toán 7-8)
                int[] triple = PYTHAGOREAN_TRIPLES[rng.nextInt(PYTHAGOREAN_TRIPLES.length)];
                if (rng.nextBoolean()) {
                    yield mathQuestion("Toán THCS",
                            "<yellow>Tam giác vuông có 2 cạnh góc vuông <white>" + triple[0] + "cm</white> và <white>"
                                    + triple[1] + "cm</white>. Cạnh huyền dài bao nhiêu cm?</yellow>",
                            triple[2], "cm");
                } else {
                    yield mathQuestion("Toán THCS",
                            "<yellow>Tam giác vuông có cạnh huyền <white>" + triple[2] + "cm</white>, một cạnh góc vuông <white>"
                                    + triple[0] + "cm</white>. Cạnh góc vuông còn lại (cm)?</yellow>",
                            triple[1], "cm");
                }
            }
            case 1 -> { // Diện tích tam giác S = (a * h) / 2
                int base = rng.nextInt(3, 12) * 2;
                int h = rng.nextInt(3, 15);
                int area = (base * h) / 2;
                yield mathQuestion("Toán THCS",
                        "<yellow>Tam giác có đáy <white>" + base + "cm</white>, chiều cao <white>" + h
                                + "cm</white>. Diện tích (cm²)?</yellow>",
                        area, "cm2", "cm²");
            }
            case 2 -> { // Giải phương trình bậc nhất a*x + b = c
                int a = rng.nextInt(2, 9);
                int x = rng.nextInt(2, 15);
                int b = rng.nextInt(3, 25);
                int c = a * x + b;
                yield mathQuestion("Toán THCS",
                        "<yellow>Giải phương trình <white><bold>" + a + "x + " + b + " = " + c + "</bold></white>. Tìm x?</yellow>",
                        x);
            }
            case 3 -> { // Diện tích hình thang S = (a + b) * h / 2
                int a = rng.nextInt(4, 14);
                int b = rng.nextInt(6, 18);
                int h = rng.nextInt(2, 8) * 2;
                int area = ((a + b) * h) / 2;
                yield mathQuestion("Toán THCS",
                        "<yellow>Hình thang có 2 đáy <white>" + a + "cm</white>, <white>" + b
                                + "cm</white> và chiều cao <white>" + h + "cm</white>. Diện tích (cm²)?</yellow>",
                        area, "cm2", "cm²");
            }
            default -> { // Tổng góc trong hoặc tìm góc tam giác (Toán 7)
                int g1 = rng.nextInt(25, 80);
                int g2 = rng.nextInt(25, 80);
                int g3 = 180 - g1 - g2;
                yield mathQuestion("Toán THCS",
                        "<yellow>Tam giác có hai góc bằng <white>" + g1 + "°</white> và <white>" + g2
                                + "°</white>. Góc thứ ba bằng bao nhiêu độ?</yellow>",
                        g3, "độ", "do", "°");
            }
        };
    }

    private QuestionEntry generateHighSchoolMath() {
        final ThreadLocalRandom rng = ThreadLocalRandom.current();
        final int kind = rng.nextInt(7);

        return switch (kind) {
            case 0 -> {
                int[] bases = {2, 3, 5, 10};
                int base = bases[rng.nextInt(bases.length)];
                int maxPow = (base == 2) ? 8 : (base == 3 ? 5 : 4);
                int k = rng.nextInt(2, maxPow + 1);
                int val = (int) Math.pow(base, k);
                yield mathQuestion("Toán THPT",
                        "<yellow>Tính giá trị <white><bold>log" + base + "(" + val + ")</bold></white> = ?</yellow>", k);
            }
            case 1 -> {
                int n = rng.nextInt(3, 7);
                int fact = 1;
                for (int i = 2; i <= n; i++) fact *= i;
                yield mathQuestion("Toán THPT",
                        "<yellow>Tính giai thừa <white><bold>" + n + "!</bold></white> = ?</yellow>", fact);
            }
            case 2 -> {
                int n = rng.nextInt(4, 11);
                int comb = n * (n - 1) / 2;
                yield mathQuestion("Toán THPT",
                        "<yellow>Tổ hợp chập 2 của " + n + " — <white><bold>C(" + n + ", 2)</bold></white> = ?</yellow>", comb);
            }
            case 3 -> {
                int r = rng.nextInt(6, 21);
                int sq = r * r;
                yield mathQuestion("Toán THPT",
                        "<yellow>Tính căn bậc hai <white><bold>√" + sq + "</bold></white> = ?</yellow>", r);
            }
            case 4 -> {
                int x1 = rng.nextInt(1, 9);
                int x2 = rng.nextInt(1, 9);
                while (x2 == x1) {
                    x2 = rng.nextInt(1, 9);
                }
                int sum = x1 + x2;
                int prod = x1 * x2;
                if (rng.nextBoolean()) {
                    yield mathQuestion("Toán THPT",
                            "<yellow>Tổng 2 nghiệm của <white><bold>x² - " + sum + "x + " + prod + " = 0</bold></white> là?</yellow>", sum);
                } else {
                    yield mathQuestion("Toán THPT",
                            "<yellow>Tích 2 nghiệm của <white><bold>x² - " + sum + "x + " + prod + " = 0</bold></white> là?</yellow>", prod);
                }
            }
            case 5 -> {
                int u1 = rng.nextInt(2, 12);
                int d = rng.nextInt(2, 8);
                int n = rng.nextInt(4, 10);
                int un = u1 + (n - 1) * d;
                yield mathQuestion("Toán THPT",
                        "<yellow>Cấp số cộng có u₁=" + u1 + ", công sai d=" + d + ". Tìm <white><bold>u" + n + "</bold></white>?</yellow>", un);
            }
            default -> {
                int a = rng.nextInt(1, 5);
                int b = rng.nextInt(1, 10);
                int x0 = rng.nextInt(1, 6);
                int ans = 2 * a * x0 + b;
                String aStr = (a == 1) ? "" : String.valueOf(a);
                yield mathQuestion("Toán THPT",
                        "<yellow>Cho f(x) = " + aStr + "x² + " + b + "x. Tính <white><bold>f'(" + x0 + ")</bold></white>?</yellow>", ans);
            }
        };
    }

    private QuestionEntry generatePhysics() {
        final ThreadLocalRandom rng = ThreadLocalRandom.current();
        final int kind = rng.nextInt(8);

        return switch (kind) {
            case 0 -> {
                int v = rng.nextInt(5, 25);
                int t = rng.nextInt(2, 12);
                yield mathQuestion("Vật lý",
                        "<yellow>Vật đi đều vận tốc <white>" + v + " m/s</white> trong <white>" + t + "s</white>. Quãng đường (m)?</yellow>",
                        v * t, "m");
            }
            case 1 -> {
                int m = rng.nextInt(2, 15);
                int a = rng.nextInt(2, 10);
                yield mathQuestion("Vật lý",
                        "<yellow>Vật khối lượng <white>" + m + "kg</white> có gia tốc <white>" + a + " m/s²</white>. Lực F (N)?</yellow>",
                        m * a, "N");
            }
            case 2 -> {
                int i = rng.nextInt(2, 10);
                int r = rng.nextInt(3, 20);
                yield mathQuestion("Vật lý",
                        "<yellow>Dòng điện <white>" + i + "A</white> chạy qua điện trở <white>" + r + "Ω</white>. Hiệu điện thế U (V)?</yellow>",
                        i * r, "V");
            }
            case 3 -> {
                int u = rng.nextInt(1, 12) * 10;
                int i = rng.nextInt(2, 6);
                yield mathQuestion("Vật lý",
                        "<yellow>Mạch điện có U=<white>" + u + "V</white>, I=<white>" + i + "A</white>. Công suất P (W)?</yellow>",
                        u * i, "W");
            }
            case 4 -> {
                int m = rng.nextInt(1, 8) * 2;
                int v = rng.nextInt(2, 10);
                int ke = (m * v * v) / 2;
                yield mathQuestion("Vật lý",
                        "<yellow>Vật <white>" + m + "kg</white> chuyển động <white>" + v + " m/s</white>. Động năng Wđ (J)?</yellow>",
                        ke, "J");
            }
            case 5 -> { // Áp suất p = F / S (Vật lý 8)
                int s = rng.nextInt(2, 8);
                int p = rng.nextInt(10, 60) * 10;
                int f = p * s;
                yield mathQuestion("Vật lý THCS",
                        "<yellow>Áp lực <white>" + f + "N</white> tác dụng lên diện tích <white>" + s + " m²</white>. Áp suất p (Pa)?</yellow>",
                        p, "Pa");
            }
            case 6 -> { // Nhiệt lượng đun nước Q = m * c * Δt (c = 4200 J/kg.K -> hỏi theo kJ để số gọn!)
                int m = rng.nextInt(1, 5);
                int dt = rng.nextInt(1, 6) * 10; // 10..50 độ C
                // Q (J) = m * 4200 * dt -> Q (kJ) = m * 4.2 * dt -> vì dt chia hết cho 10 nên (42 * m * dt) / 10 luôn là số nguyên!
                int qKj = (42 * m * dt) / 10;
                yield mathQuestion("Vật lý THCS",
                        "<yellow>Đun <white>" + m + "kg</white> nước (c=4200 J/kg.K) tăng thêm <white>" + dt
                                + "°C</white>. Nhiệt lượng cần (kJ)?</yellow>",
                        qKj, "kJ", "kj");
            }
            default -> {
                if (rng.nextBoolean()) {
                    int m = rng.nextInt(2, 12);
                    int h = rng.nextInt(2, 15);
                    yield mathQuestion("Vật lý",
                            "<yellow>Vật <white>" + m + "kg</white> ở độ cao <white>" + h + "m</white> (g=10). Thế năng (J)?</yellow>",
                            m * 10 * h, "J");
                } else {
                    int f = rng.nextInt(2, 12);
                    int lam = rng.nextInt(2, 15);
                    int v = f * lam;
                    yield mathQuestion("Vật lý",
                            "<yellow>Sóng truyền tốc độ <white>" + v + " m/s</white>, tần số <white>" + f + "Hz</white>. Bước sóng λ (m)?</yellow>",
                            lam, "m");
                }
            }
        };
    }

    private QuestionEntry generateChemistry() {
        final ThreadLocalRandom rng = ThreadLocalRandom.current();
        final int kind = rng.nextInt(4);
        final Chemical chem = EXACT_CHEMICALS.get(rng.nextInt(EXACT_CHEMICALS.size()));

        return switch (kind) {
            case 0 -> {
                int n = rng.nextInt(1, 6);
                int mass = n * chem.molarMass();
                yield mathQuestion("Hóa học",
                        "<yellow>Tính số mol của <white>" + mass + "g " + chem.name() + "</white> (M=" + chem.molarMass() + ")?</yellow>",
                        n, "mol");
            }
            case 1 -> {
                int n = rng.nextInt(2, 6);
                int mass = n * chem.molarMass();
                yield mathQuestion("Hóa học",
                        "<yellow>Khối lượng (g) của <white>" + n + " mol " + chem.name() + "</white> (M=" + chem.molarMass() + ") là?</yellow>",
                        mass, "g");
            }
            case 2 -> {
                int v = rng.nextInt(1, 5);
                int cm = rng.nextInt(1, 5);
                int n = v * cm;
                yield mathQuestion("Hóa học",
                        "<yellow>Hòa tan <white>" + n + " mol</white> chất tan thu được <white>" + v + " lít</white> dung dịch. Nồng độ mol (M)?</yellow>",
                        cm, "M");
            }
            default -> {
                int[] dds = {100, 200, 300, 400, 500};
                int mdd = dds[rng.nextInt(dds.length)];
                int pct = rng.nextInt(1, 6) * 5;
                int mct = (mdd * pct) / 100;
                yield mathQuestion("Hóa học",
                        "<yellow>Khối lượng dung dịch <white>" + mdd + "g</white> chứa <white>" + mct + "g</white> muối. Nồng độ C% là bao nhiêu (%)?</yellow>",
                        pct, "%");
            }
        };
    }

    private QuestionEntry generateExtraSubjects() {
        final ThreadLocalRandom rng = ThreadLocalRandom.current();
        final int kind = rng.nextInt(5);

        return switch (kind) {
            case 0 -> {
                int val = rng.nextInt(5, 32);
                String bin = Integer.toBinaryString(val);
                yield mathQuestion("Tin học",
                        "<yellow>Đổi số nhị phân <white><bold>" + bin + "₂</bold></white> sang hệ thập phân?</yellow>", val);
            }
            case 1 -> { // Tin học THCS: đổi KB sang Byte (1 KB = 1024 Byte)
                int kb = rng.nextInt(2, 9);
                yield mathQuestion("Tin học",
                        "<yellow>Theo hệ nhị phân (1 KB = 1024 Byte), <white>" + kb + " KB</white> bằng bao nhiêu Byte?</yellow>",
                        kb * 1024, "byte", "bytes", "B");
            }
            case 2 -> {
                if (rng.nextBoolean()) {
                    int k = rng.nextInt(2, 7);
                    int cells = 1 << k;
                    yield mathQuestion("Sinh học",
                            "<yellow>Từ 1 tế bào ban đầu, nguyên phân liên tiếp <white>" + k + " lần</white> tạo ra bao nhiêu tế bào con?</yellow>",
                            cells, "tế bào");
                } else {
                    int a = rng.nextInt(1, 9) * 100;
                    int g = rng.nextInt(1, 9) * 100;
                    int total = 2 * (a + g);
                    yield mathQuestion("Sinh học",
                            "<yellow>Đoạn ADN có A=<white>" + a + "</white>, G=<white>" + g + "</white>. Tổng số nucleotit là?</yellow>", total);
                }
            }
            case 3 -> {
                int stacks = rng.nextInt(2, 6);
                int rem = rng.nextInt(1, 30);
                int total = stacks * 64 + rem;
                yield mathQuestion("Minecraft",
                        "<yellow><white>" + stacks + " stack + " + rem + "</white> khối bằng tổng cộng bao nhiêu khối?</yellow>",
                        total, "khối", "block", "blocks");
            }
            default -> {
                int nether = rng.nextInt(15, 120);
                int overworld = nether * 8;
                yield mathQuestion("Minecraft",
                        "<yellow>Tọa độ X=<white>" + overworld + "</white> ở Overworld tương ứng X bằng mấy ở Nether?</yellow>", nether);
            }
        };
    }

    private QuestionEntry mathQuestion(final String category, final String prompt, final int answer, final String... optionalUnits) {
        final String ansStr = String.valueOf(answer);
        final List<String> accepted = new ArrayList<>(1 + optionalUnits.length * 2);
        accepted.add(ansStr);
        for (final String unit : optionalUnits) {
            if (unit != null && !unit.isBlank()) {
                accepted.add(ansStr + unit);
                accepted.add(ansStr + " " + unit);
            }
        }
        return new QuestionEntry(
                GameModeType.MATH,
                category,
                "<gray>[" + category + "]</gray> " + prompt,
                ansStr,
                accepted,
                true,
                null,
                false
        );
    }
}
