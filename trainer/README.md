# Jarvis Custom Voice Trainer

Pipeline thu âm chuẩn trên **OPPO A6 Pro** (`AudioRecord VOICE_RECOGNITION + NoiseSuppressor 16kHz`) và train mô hình phân loại giọng nói cá nhân hóa trên **PC/Laptop CPU**.

## Bước 1 — Thu mẫu giọng nói trên điện thoại
1. Mở app **Jarvis System Core** -> bấm **VOICE DATASET RECORDER**.
2. Chọn từng nhãn lệnh và nhấn giữ **GIỮ ĐỂ THU LỆNH** khoảng **20–30 lần/lệnh** (nói gần, nói xa 2–3m, nói khẽ/thầm):
   - `lockdown`: `"Jarvis phong tỏa"`
   - `lock_screen`: `"Jarvis ngủ đông"`
   - `light`: `"Jarvis bật sáng"`
   - `time`: `"Jarvis mấy giờ"`
   - `override`: `"Jarvis tập trung"`
   - `trigger_relax`: `"Jarvis giải lao"`
   - `trigger_assistant`: `"Jarvis trợ lý"`
3. Chọn `background` -> bấm **THU NỀN LIÊN TỤC** 2–3 đoạn (30–60s): quạt phòng, mở YouTube tiếng Việt/Anh, nói chuyện bình thường không chứa lệnh.

## Bước 2 — Kéo dữ liệu về Laptop
Cắm cáp USB bật gỡ lỗi và chạy từ thư mục gốc repo:
```powershell
.\trainer\pull_dataset.ps1
```
Các file `.wav` cá nhân nằm trong `trainer/data/` (đã được `.gitignore` loại trừ khỏi GitHub).
