# Litematica AutoMiner 3x3 (Fabric 1.21.11)

Mod Fabric client-side cho **Minecraft 1.21.11** tự động đào block theo bản vẽ **Litematica**, tối ưu chuyên biệt cho **cúp đào diện rộng 3x3** (nhắm đúng tâm khối 3x3) kết hợp tự động tỉa mép 1x1.

## Tính năng chính (v2.0.0)
- **Nhắm đúng tâm khối 3x3 (`Area3x3Calculator` + `SchematicScanner`):**
  - Tự tính mặt phẳng 3x3 theo mặt block nhìn thấy (`UP/DOWN` -> ngang `X-Z`, `NORTH/SOUTH` -> dọc `X-Y`, `EAST/WEST` -> dọc `Z-Y`).
  - Chấm điểm số block dọn được trong từng khối 9 ô và ưu tiên nhắm vào **block tâm** cho điểm cao nhất (tối đa 9/9).
- **Chống đào lẹm bản vẽ (Strict Anti-Overmine):**
  - Tự đọc vùng giới hạn của các Placement đang bật trong Litematica (`SchematicBounds`).
  - Không bao giờ dùng cúp 3x3 nếu bất kỳ ô nào trong 9 ô bị phá lẹm vào block đã khớp bản vẽ hoặc vượt ra ngoài vùng schematic.
- **Tự động đổi cúp 3x3 / 1x1 (`ToolManager`):**
  - Tự nhận diện cúp 3x3 qua tên/Lore (`3x3`, `Amethyst`, `Hammer`, `Drill`, `Excavator`) hoặc khóa trực tiếp ô hotbar bằng lệnh `/automine 3x3slot <1-9>`.
  - Tự chuyển sang công cụ 1x1 nhanh nhất khi tỉa các block sát mép.
- **Xoay mượt chuẩn GCD & An toàn toàn vùng 3x3:**
  - Raycast xác nhận đúng mặt block trước khi đào.
  - Quét dung nham (`LAVA`) quanh toàn bộ 9 block của khối 3x3; tự dừng nếu độ bền dưới `15` hoặc nhân vật mất máu.

## Phím tắt & Lệnh Client
- Phím bật/tắt mặc định: **`K`**
- `/automine start` | `/automine stop`
- `/automine mode <auto|3x3|1x1>`
- `/automine 3x3slot <1-9|auto>` — Khóa ô hotbar chứa cúp 3x3 (khuyên dùng nếu cúp có tên riêng).
- `/automine minscore <1-9>` — Số block tối thiểu trong cụm 3x3 để dùng cúp 3x3 (mặc định `2`).
- `/automine strictbounds <true|false>` — Giới hạn chặt trong hộp bounding box của schematic (mặc định `true`).
- `/automine status` — Xem trạng thái và ô cúp 3x3 đang nhận diện.

## Xuất file `.jar` bằng GitHub Actions
1. Giải nén file `.zip` này và upload toàn bộ lên một repository GitHub (bao gồm `.github/workflows/build.yml`).
2. Vào tab **Actions** -> chạy workflow **Build Fabric Mod JAR (1.21.11)**.
3. Tải file `.jar` tại mục **Artifacts** (`litematica-autominer-3x3-1.21.11-jar`) và chép vào `.minecraft/mods` cùng Fabric API, MaLiLib và Litematica bản `1.21.11`.
