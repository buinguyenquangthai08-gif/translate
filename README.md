# VeloTrans Zero-Cast — Ultra-Lightweight Floating Screen Translator (Android 11+)

**VeloTrans Zero-Cast** là ứng dụng dịch màn hình nổi siêu nhẹ cho Android (chuyển mượt **EN / KO / ZH / JA → VI** và chiều ngược **VI → EN / KO / ZH / JA**), hoạt động **100% không cần quay phát màn hình (`MediaProjection`), không icon ghi hình trên thanh trạng thái, không ForegroundService thông báo chạy nền**.

## Kiến trúc Zero-Cast siêu gọn

- **Host duy nhất:** `VeloAccessibilityService` với `TYPE_ACCESSIBILITY_OVERLAY` và `AccessibilityService.takeScreenshot()` (Android 11+ / `minSdk = 30`).
  - Chỉ đăng ký duy nhất sự kiện `typeWindowStateChanged` → **CPU chờ = 0%**.
  - Tự động ẩn bong bóng 45 ms trước khi chụp và hiện lại ngay sau khi chụp xong.
  - Cooldown thông minh **1050 ms** tương thích giới hạn 1 giây của `takeScreenshot()`.
  - Giải phóng `HardwareBuffer` và `Bitmap` nghiêm ngặt trong `try/finally`.
- **Lõi Rust (`velotrans-core` qua UniFFI `0.28`):**
  - Release profile `opt-level = "z"`, `lto = true`, `codegen-units = 1`, `strip = true`, `panic = "abort"`, căn lề **16 KB (`0x4000`)**.
  - Tier-0 Cache: **LRU (512 mục) + SQLite WAL** (`< 1 ms` cho câu lặp lại ngay cả khi mất mạng).
  - Tier-1 Dịch miễn phí theo lô (`⟪0⟫` 1 request/màn hình): GTX → Lingva → MyMemory + circuit breaker 60s.
  - Gộp đoạn văn ngang + **Tategaki** manga dọc phải → trái, bảo vệ từ điển Glossary (`⟦G0⟧`), 64-bit dHash.
- **Không bloat:** Không Compose, không Hilt/Dagger, không RxJava, không Room, không Glide/Coil/Picasso, không `mlkit:translate` (~15.6 MB đã gỡ bỏ).
- **OCR lazy-load 4 script (`EN/KO/ZH/JA`):** Dùng unbundled Play Services ML Kit OCR, tự `.close()` sau **30 giây** không sử dụng.

## 5 Chế độ dịch VIP

1. **Bong bóng nổi từ tính** (tự mờ 40% sau 3s, 1 chạm xoay vòng ngôn ngữ, giữ/vuốt mở thanh 5 công cụ, kéo xuống `X` để ẩn).
2. **Dịch toàn màn hình tại chỗ** (`FullScreenOverlayView`: nền trung vị + tương phản WCAG + co giãn chữ `StaticLayout` + thanh xem gốc/Copy/TTS/Glossary).
3. **Kéo vùng dịch** (`RegionSelectorView` + `ResultCardOverlay`: vẽ/kéo 4 góc, thẻ nổi **ghim được**, sửa bản gốc & dịch lại, Copy Dịch/Gốc/Cả hai, TTS, Yêu thích).
4. **Bôi đen & Copy mọi dòng chữ** (`TextSelectCopyView`: chạm hoặc vuốt chọn nhiều dòng, chế độ **Từng từ**, Copy Gốc, Dịch & Copy, Dịch Xem Ngay).
5. **Dịch tự động vùng cố định** (`AutoTranslateOverlay`: khung khóa xuyên thấu xuống game, chu kỳ `1.2s / 1.8s / 2.5s` an toàn, dHash chống gọi OCR/mạng thừa) + **Menu bôi đen hệ thống `ACTION_PROCESS_TEXT` ("Dịch (VeloTrans)")** + **Quick Settings Tile**.

## Thiết lập 1 bước trên Android 13–16

1. Mở VeloTrans → nhấn **Bật Dịch Vụ Bong Bóng (Trợ Năng)** → bật **VeloTrans Bong Bóng Dịch**.
2. Nếu cài APK ngoài và công tắc Trợ năng bị khóa (Restricted Settings): vào **Thông tin ứng dụng VeloTrans → menu ⋮ góc phải → Cho phép cài đặt bị hạn chế** (chỉ cần làm 1 lần).
3. Tùy chọn: nhấn **Tắt tối ưu pin (Chống tắt nền)** cho các ROM aggressive (HyperOS, OriginOS, ColorOS).

## Build cục bộ

```bash
cd rust-core
cargo test
ANDROID_NDK_HOME=/path/to/ndk/27.3.13750724 \
  RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384" \
  cargo ndk -t arm64-v8a --platform 30 -o ../android/app/src/main/jniLibs build --release --lib

cargo build --lib
cargo run --bin uniffi-bindgen --features cli -- generate \
  --library target/debug/libvelotrans_core.so \
  --language kotlin \
  --out-dir ../android/app/src/main/java \
  --no-format

cd ../android
./gradlew clean assembleRelease
```