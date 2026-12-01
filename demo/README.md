# Ứng Dụng Mobile Demo: Biometric Authentication (Xác thực Sinh Trắc Học)

Ứng dụng mẫu minh họa cơ chế **Xác thực Sinh trắc học (Biometric Authentication)** phục vụ bài thuyết trình Seminar. Ứng dụng được xây dựng bằng **Kotlin** và giao diện hiện đại **Jetpack Compose**.

---

## 1. Tính Năng & Kiến Trúc Dự Án

* **Đăng nhập truyền thống (Fallback):** Nhập Tên đăng nhập & Mật khẩu.
* **Xác thực Vân tay (Fingerprint):**
  * Sử dụng thư viện chuẩn của Android: `androidx.biometric:biometric` (`BiometricPrompt` & `BiometricManager`).
  * Minh họa quy trình **Verification 1:1** (So khớp trực tiếp mẫu sinh trắc học với Template lưu an toàn trong phần cứng TEE/SE).
  * Xử lý đầy đủ các kịch bản: Thành công, Thất bại (sai vân tay), Người dùng bấm Hủy, Chưa đăng ký vân tay trên máy.
* **Xác thực Khuôn mặt & Passive Liveness (2D Face Anti-Spoofing):**
  * Xử lý hoàn toàn trên thiết bị (*on-device*, không gọi API ngoài) bằng **CameraX** (camera trước) + **Google ML Kit Face Detection** + **LiteRT**.
  * Kiểm tra **Passive Liveness** bằng mô hình `silentface.tflite` (`MiniFASNetV2`, input `80×80` BGR) để chặn ảnh chụp/màn hình giả mạo trước khi trích xuất đặc trưng.
  * Trích xuất embedding 192 chiều qua `mobile_face_net.tflite` (**MobileFaceNet**), hỗ trợ **Enrollment** (gom 5 frame đạt chuẩn), **Verification 1:1** (Cosine Similarity), hiển thị **Matching Score**, **Liveness Score**, và thanh điều chỉnh **Threshold** / **Liveness Threshold** trực tiếp khi thuyết trình seminar.

---

## 2. Cách Mở và Chạy Dự Án Trên Android Studio

### Bước 1: Mở dự án trong Android Studio
1. Khởi động **Android Studio** (Hedgehog, Iguana, Jellyfish, Koala hoặc mới hơn).
2. Chọn **File $\rightarrow$ Open...**
3. Trỏ đường dẫn đến thư mục **`demo`** trong repository này (`.../mobile_seminar/demo`) và nhấn **OK**.
4. Chờ Android Studio đồng bộ Gradle (**Sync Project with Gradle Files**).
   * Dự án sử dụng **Gradle 8.7** và **JDK 17** (được tích hợp sẵn trong Android Studio).

### Bước 2: Thiết lập vân tay trên Máy ảo (Android Emulator)
Để thử nghiệm tính năng xác thực vân tay trên máy ảo:
1. Mở máy ảo Android (Pixel với API 28 trở lên).
2. Vào **Settings $\rightarrow$ Security $\rightarrow$ Fingerprint** (hoặc Pixel Imprint).
3. Thiết lập mã PIN dự phòng, sau đó tiến hành đăng ký vân tay.
4. Khi màn hình máy ảo yêu cầu chạm ngón tay vào cảm biến:
   * **Cách 1:** Nhấp vào nút **Ba chấm (...)** ở thanh công cụ máy ảo $\rightarrow$ Mục **Fingerprint** $\rightarrow$ Bấm nút **Touch Sensor**.
   * **Cách 2:** Chạy lệnh Terminal qua adb:
     ```bash
     adb emu finger touch 1
     ```

### Bước 3: Chạy ứng dụng và Demo các kịch bản
1. Nhấn nút **Run 'app'** (tam giác xanh) trên Android Studio.
2. Kiểm thử các tình huống theo checklist seminar:
   * **Thành công:** Nhấn *Xác thực bằng Vân tay* $\rightarrow$ Gửi tín hiệu vân tay hợp lệ (`Touch Sensor` với ID 1) $\rightarrow$ Ứng dụng chuyển sang màn hình **HomeScreen** hiển thị chi tiết phiên.
   * **Không khớp:** Gửi tín hiệu vân tay không hợp lệ (ví dụ ID 2 chưa đăng ký) $\rightarrow$ Thông báo *"Mẫu sinh trắc học không khớp"*.
   * **Hủy xác thực:** Nhấn *Hủy bỏ* trên dialog $\rightarrow$ Trạng thái chuyển về an toàn, không bị crash ứng dụng.

---

## 3. Kiểm Thử Khuôn Mặt & Passive Liveness (Seminar Demo)

1. Nhập `username` tại màn hình đăng nhập (hoặc mở **Đăng ký Khuôn mặt** sau khi đăng nhập) và cấp quyền **Camera trước**.
2. Thực hiện **Enrollment** (thu 5 frame đạt chuẩn: mắt mở, nhìn thẳng, cự ly mặt, **Người thật** `✓`).
3. Thử **Verification 1:1** với khuôn mặt thật (xác thực thành công kèm `Matching Score` & `Threshold`) và thử đưa ảnh khuôn mặt trên màn hình điện thoại khác vào để minh họa **Liveness Score** giảm và bị chặn bởi **Passive Liveness Gate**.
4. Dùng biểu tượng chỉnh ngưỡng (`Tune`) để minh họa sự đánh đổi FAR/FRR và độ nhạy chống giả mạo bằng hai thanh trượt **Threshold** và **Liveness Threshold**.
5. Xem chi tiết kiến trúc, đường ống xử lý, đặc tả tensor và máy trạng thái tại [Tài liệu Mô tả Kỹ thuật Face Biometric](../docs/biometric-face-architecture.md).

---

## 4. Cấu Trúc Thư Mục Source Code

```text
demo/
├── app/
│   ├── build.gradle.kts
│   └── src/
│       ├── main/
│       │   ├── assets/
│       │   │   ├── mobile_face_net.tflite       # Model MobileFaceNet trích xuất embedding
│       │   │   └── silentface.tflite            # Model MiniFASNetV2 kiểm tra Passive Liveness
│       │   └── java/com/seminar/biometric/
│       │       ├── MainActivity.kt               # Activity chính tích hợp Compose & BiometricPrompt
│       │       ├── BiometricApp.kt               # Application class
│       │       ├── biometric/                    # Tầng kiến trúc sinh trắc học
│       │       │   ├── BiometricAuthenticator.kt # Interface cốt lõi
│       │       │   ├── BiometricModels.kt        # Enums, Sealed classes kết quả & trạng thái
│       │       │   ├── FingerprintAuthenticator.kt # Triển khai Vân tay qua BiometricPrompt
│       │       │   ├── FaceAuthenticator.kt      # Điều phối luồng Enrollment & Verification khuôn mặt
│       │       │   └── face/                     # Pipeline CameraX + ML Kit + LiteRT
│       │       │       ├── CameraFaceFrameAnalyzer.kt
│       │       │       ├── FaceAuthEngine.kt
│       │       │       ├── FaceAuthModels.kt
│       │       │       ├── FaceScanActivity.kt
│       │       │       ├── MobileFaceNetEmbedder.kt
│       │       │       ├── SharedPreferencesFaceTemplateStore.kt
│       │       │       ├── SilentFaceAntiSpoofingDetector.kt
│       │       │       └── TfliteInterpreterRunner.kt
│       │       ├── data/                         # Tầng dữ liệu & phiên đăng nhập
│       │       │   ├── AuthRepository.kt
│       │       │   └── UserSession.kt
│       │       └── ui/                           # Giao diện Jetpack Compose
│       │           ├── theme/                    # Material 3 Theme, Typography, Colors
│       │           ├── login/                    # LoginScreen & LoginViewModel
│       │           └── home/                     # HomeScreen hiển thị kết quả xác thực
│       └── test/                                 # JVM unit tests cho Engine, Store, ViewModel & Lifecycle
└── gradle/
    └── libs.versions.toml                        # Quản lý phiên bản thư viện hiện đại
```
