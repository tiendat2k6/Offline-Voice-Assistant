# Jarvis Custom Voice Trainer

Pipeline thu âm chuẩn trên **OPPO A6 Pro** (`AudioRecord VOICE_RECOGNITION + NoiseSuppressor 16kHz`) và train mô hình phân loại giọng nói cá nhân hóa trên **Laptop/PC CPU**.

## Bước 1 — Thu mẫu giọng nói trên điện thoại
1. Mở app **Jarvis System Core** -> bấm **VOICE DATASET RECORDER**.
2. Chọn từng nhãn lệnh và nhấn giữ **GIỮ ĐỂ THU LỆNH** khoảng **20–30 lần/lệnh** (nói gần, nói xa 2–3m, nói nhỏ — bạn có thể đọc câu gợi ý hoặc bất kỳ câu nào bạn thấy tự nhiên nhất cho mỗi chức năng):
   - `lockdown`: VD `"Đóng băng hệ thống"`
   - `lock_screen`: VD `"Chế độ ngủ đông"`
   - `light`: VD `"Bật công tắc đèn"`
   - `time`: VD `"Kiểm tra đồng hồ"`
   - `override`: VD `"Bật chế độ tập trung"`
   - `trigger_relax`: VD `"Chế độ giải lao"`
   - `trigger_assistant`: VD `"Mở trợ lý Google"`
3. Chọn `background` -> bấm **THU NỀN LIÊN TỤC** 2–3 đoạn (30–60s): quạt phòng, mở YouTube tiếng Việt/Anh, nói chuyện bình thường không chứa lệnh.

## Bước 2 — Chuyển dữ liệu sang Laptop (USB hoặc Wi-Fi)
- **Cách 1 (USB ADB):**
  ```powershell
  .\trainer\pull_dataset.ps1
  ```
- **Cách 2 (Không cần dây cáp — Wi-Fi):**
  1. Trên Laptop chạy `python trainer\receive_server.py`
  2. Trên điện thoại bấm **GỬI WI-FI SANG PC** -> nhập `IP:5050` hiển thị trên Laptop.

## Bước 3 — Cài môi trường & Train mô hình trên Laptop
```powershell
.\trainer\setup_venv.ps1
.\trainer\.venv\Scripts\python.exe .\trainer\train_kws.py
```
Mô hình train xong (`commands_head.onnx`, `labels.json`) sẽ tự xuất vào `trainer\export\` và copy sang `app\src\main\assets\kws\`.
