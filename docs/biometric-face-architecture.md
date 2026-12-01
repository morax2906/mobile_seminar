# Tài liệu Mô tả Kỹ thuật — Module Xác thực Khuôn mặt & Passive Liveness (On-Device)

Tài liệu này mô tả chi tiết kiến trúc, luồng xử lý, mô hình AI, cơ chế chống giả mạo (Passive Liveness / PAD), kiểm soát vòng đời luồng (concurrency) và cơ chế lưu trữ của phân hệ **Face Biometric Authentication** trong ứng dụng demo (`demo/`).

---

## 1. Tổng quan & Mục tiêu thiết kế

Phân hệ xác thực khuôn mặt hoạt động **100% on-device (ngoại tuyến hoàn toàn, không gọi API mạng)** trên Android, tuân theo **Strategy Pattern** thông qua interface [`BiometricAuthenticator`](../demo/app/src/main/java/com/seminar/biometric/biometric/BiometricAuthenticator.kt) / [`FaceBiometricAuthenticator`](../demo/app/src/main/java/com/seminar/biometric/biometric/BiometricAuthenticator.kt) để đồng nhất với phương thức vân tay (`FingerprintAuthenticator`).

Các thành phần cốt lõi:
- **CameraX (`1.4.1`)**: thu luồng ảnh từ camera trước (`DEFAULT_FRONT_CAMERA`) với chiến lược backpressure `STRATEGY_KEEP_ONLY_LATEST`.
- **Google ML Kit Face Detection (`16.1.7`)**: phát hiện vị trí khuôn mặt (bounding box), góc xoay đầu 3 trục Euler (`X, Y, Z`) và xác suất mở hai mắt (`leftEyeOpenProbability`, `rightEyeOpenProbability`).
- **LiteRT (`1.4.0`)**: thực thi 2 mô hình `.tflite` trực tiếp trên CPU thiết bị (`4` luồng):
  1. `silentface.tflite` (**MiniFASNetV2** — ~1.85 MB, Apache-2.0): kiểm tra **Passive Liveness** (phát hiện ảnh in/màn hình điện thoại giả mạo).
  2. `mobile_face_net.tflite` (**MobileFaceNet** — ~5.24 MB): trích xuất vector đặc trưng khuôn mặt (**Face Embedding**) 192 chiều.
- **FaceAuthEngine**: máy trạng thái thuần Kotlin xử lý **Quality Gate**, **Enrollment** (5 frame), và **Verification 1:1** (Cosine Similarity).
- **SharedPreferencesFaceTemplateStore**: lưu **Biometric Template** (dạng vector float đã chuẩn hóa L2, tách riêng theo từng `username`) cùng 2 ngưỡng cấu hình (**Matching Threshold** và **Liveness Threshold**).

---

## 2. Kiến trúc phân tầng & Sơ đồ luồng xử lý

```text
LoginViewModel / HomeScreen
        │
        ▼ (Strategy Pattern: FaceBiometricAuthenticator)
FaceAuthenticator  ──(ActivityResult)──►  FaceScanActivity (Jetpack Compose)
                                                 │
                                                 ▼ (CameraX ImageAnalysis)
                                       CameraFaceFrameAnalyzer
                                        ├── 1. ML Kit FaceDetector (BoundingBox, Euler X/Y/Z, Eyes Open)
                                        ├── 2. SilentFaceAntiSpoofingDetector (Liveness Score [0..1])
                                        └── 3. MobileFaceNetEmbedder (Embedding 192-d, chỉ chạy khi đạt Liveness)
                                                 │
                                                 ▼ (Main Thread callback)
                                           FaceAuthEngine
                                        ├── Quality Gate (Kích thước, Góc mặt, Mắt mở, Liveness, Embedding)
                                        ├── Enrollment (Gom 5 mẫu -> Trung bình -> L2-Normalize -> Lưu Template)
                                        └── Verification 1:1 (L2-Normalize -> Cosine Similarity vs Threshold)
                                                 │
                                                 ▼
                                  SharedPreferencesFaceTemplateStore
```

### Danh sách module chính trong `biometric/face/`

| Thành phần | Trách nhiệm chính |
|---|---|
| `FaceAuthenticator` | Kiểm tra phần cứng camera trước (`hasFrontCamera`), kiểm tra trạng thái đã đăng ký (`checkAvailability`), mở `FaceScanActivity` ở chế độ `MODE_ENROLL` hoặc `MODE_VERIFY`, quy đổi kết quả sang `BiometricAuthResult`. |
| `FaceScanActivity` | Quản lý quyền `CAMERA`, vòng đời CameraX, giao diện Compose (preview, khung nhận diện, 4 quality pills, telemetry real-time, 2 thanh trượt Threshold phục vụ demo FAR/FRR & Liveness). |
| `CameraFaceFrameAnalyzer` | Triển khai `ImageAnalysis.Analyzer` + `Closeable`. Điều phối ML Kit Face Detection, gọi `FaceLivenessDetector` trước, chỉ gọi `FaceEmbedder` khi đạt ngưỡng liveness, chuyển việc nặng sang luồng nền và đẩy kết quả về Main Thread. |
| `SilentFaceAntiSpoofingDetector` | Wrapper LiteRT cho `silentface.tflite` (`FaceLivenessDetector`). Cắt vùng mặt mở rộng `2.7×`, chuẩn hóa NCHW BGR `[0, 255]`, trả về xác suất lớp `Live`. |
| `MobileFaceNetEmbedder` | Wrapper LiteRT cho `mobile_face_net.tflite` (`FaceEmbedder`). Cắt vùng mặt pad `15%`, scale `112×112`, chuẩn hóa RGB `[-1, 1]`, trả về vector 192 chiều. |
| `TfliteInterpreterRunner` | Wrapper an toàn luồng quanh `InterpreterApi` dùng chung cho cả hai model; đảm bảo không gọi `run()` sau khi `close()` và `close()` chờ inference đang chạy kết thúc. |
| `FaceAuthEngine` | Logic nghiệp vụ thuần Kotlin (không phụ thuộc Android SDK): kiểm tra quality gate, gộp mẫu Enrollment, tính Cosine Similarity và đếm số lần không khớp liên tiếp. |
| `FaceAuthModels` | Định nghĩa `DetectedFaceSample`, `FaceQualityIssue`, `FaceEnrollmentUpdate`, `FaceVerificationUpdate`, và interface `FaceTemplateStore`. |
| `SharedPreferencesFaceTemplateStore` | Lưu/đọc vector template (chuẩn hóa key theo `username.trim().lowercase()`), `Matching Threshold` và `Liveness Threshold` trong `SharedPreferences`. |

---

## 3. Chi tiết đường ống xử lý từng Frame (`CameraFaceFrameAnalyzer`)

Mỗi frame camera đi qua các bước sau:

1. **Chống nghẽn & Kiểm tra vòng đời (`isClosed` / `isProcessing`)**:
   - Nếu `isClosed` là `true` hoặc đang có frame khác xử lý (`!isProcessing.compareAndSet(false, true)`), `imageProxy.close()` được gọi ngay và bỏ qua frame.
   - `detector.process(inputImage)` được bảo vệ bằng `detectorLock` để không gọi vào ML Kit detector đã đóng.

2. **Phát hiện khuôn mặt (ML Kit Face Detection)**:
   - Cấu hình `PERFORMANCE_MODE_FAST`, `CLASSIFICATION_MODE_ALL` (để lấy xác suất mở mắt), `minFaceSize = 0.18f`.
   - Nếu không có khuôn mặt (`faces.isEmpty()`): phát kết quả `NO_FACE`.
   - Nếu có nhiều khuôn mặt (`faces.size > 1`): chỉ định danh theo khuôn mặt lớn nhất cho overlay, nhưng `FaceScanActivity` từ chối với thông báo `MULTIPLE_FACES`.
   - Tọa độ bounding box được lật gương theo trục X (`mirroredNormalizedBox`) để khớp với preview camera trước.

3. **Chuyển đổi ảnh & Chấm điểm Passive Liveness (`SilentFaceAntiSpoofingDetector`)**:
   - Frame từ `ImageProxy` được chuyển sang `Bitmap` và xoay theo `rotationDegrees` trên `inferenceExecutor` (luồng nền).
   - **Đặc tả mô hình `silentface.tflite` (`MiniFASNetV2`)**:
     - **Vùng cắt mở rộng (`2.7×`)**: từ bounding box gốc $(w, h)$ tại tâm $(c_x, c_y)$, mở rộng kích thước theo hệ số $\text{scale} = \min\left(\frac{H_{\text{img}}-1}{h}, \frac{W_{\text{img}}-1}{w}, 2.7\right)$ và dịch biên để nằm gọn trong ảnh. Việc lấy thêm vùng viền giúp mô hình nhận diện mép màn hình điện thoại, khung giấy hoặc sự bất liên tục hậu cảnh.
     - **Tensor đầu vào**: `[1, 3, 80, 80]` dạng **NCHW**, thứ tự kênh **BGR**, kiểu `FLOAT32` giữ nguyên dải **`[0.0, 255.0]`** (không chia `255.0`, khớp đúng transform `ToTensor` trong huấn luyện gốc của Minivision `Silent-Face-Anti-Spoofing`).
     - **Tensor đầu ra**: `[1, 3]` phân phối Softmax qua 3 lớp; trong đó `output[0][1]` là xác suất **Live / Real** (`[0.0, 1.0]`), còn `output[0][0]` và `output[0][2]` tương ứng các lớp giả mạo (print / replay).
   - **Tối ưu CPU (Early Skip)**: nếu `livenessScore == null` hoặc `livenessScore < livenessThresholdProvider()`, analyzer **bỏ qua** bước chạy `MobileFaceNetEmbedder` (`embedding = null`) và trả về ngay mẫu kèm `livenessScore` để tầng UI và `FaceAuthEngine` cảnh báo giả mạo.

4. **Trích xuất đặc trưng khuôn mặt (`MobileFaceNetEmbedder`)**:
   - Chỉ chạy khi frame đã vượt qua kiểm tra Passive Liveness.
   - **Đặc tả mô hình `mobile_face_net.tflite`**:
     - Cắt vùng mặt từ bounding box với phần đệm `15%` mỗi chiều (`padX = width * 0.15`, `padY = height * 0.15`), resize về `112×112`.
     - **Tensor đầu vào**: `[1, 112, 112, 3]` dạng **NHWC**, thứ tự kênh **RGB**, chuẩn hóa về khoảng xấp xỉ `[-1, 1]` theo công thức:
       $$x_{\text{norm}} = \frac{x - 127.5}{128.0}$$
     - **Tensor đầu ra**: `[1, 192]` — vector embedding 192 chiều kiểu `FloatArray`.

---

## 4. Máy trạng thái nghiệp vụ (`FaceAuthEngine`)

### 4.1. Quality Gate (Áp dụng cho cả Enrollment và Verification)
Một `DetectedFaceSample` chỉ hợp lệ khi vượt qua tuần tự tất cả các điều kiện:

| Thứ tự | Điều kiện kiểm tra | Ngưỡng mặc định | Mã lỗi nếu không đạt |
|---|---|---|---|
| 1 | Có khuôn mặt | `sample != null` | `NO_FACE` |
| 2 | Kích thước mặt đủ gần | `boundingBoxWidthRatio >= 0.22f` | `FACE_TOO_SMALL` |
| 3 | Mặt nhìn thẳng (Pitch / Yaw / Roll) | `\|angleX\|, \|angleY\|, \|angleZ\| <= 15f` | `FACE_NOT_FRONTAL` |
| 4 | Hai mắt mở tự nhiên | `leftOpen >= 0.5f && rightOpen >= 0.5f` | `EYES_CLOSED` |
| 5 | Có điểm Liveness (Fail-closed) | `livenessScore != null` | `LIVENESS_UNVERIFIED` |
| 6 | Vượt ngưỡng Passive Liveness | `livenessScore >= templateStore.getLivenessThreshold()` (mặc định `0.55f`) | `SPOOF_DETECTED` |
| 7 | Trích xuất được vector đặc trưng | `embedding != null && embedding.isNotEmpty()` | `EMBEDDING_MISSING` |

> **Thiết kế Fail-closed:** Nếu chưa kiểm tra được điểm liveness (`livenessScore == null`) hoặc điểm dưới ngưỡng, mẫu bị từ chối ngay tại Quality Gate trước khi kiểm tra embedding. Trong quá trình Verification, các lần từ chối tại Quality Gate **không** làm tăng bộ đếm `consecutiveMismatches`.

### 4.2. Quy trình Enrollment (Đăng ký khuôn mặt)
- Người dùng giữ mặt đạt chuẩn trước camera; hệ thống lấy mẫu hợp lệ cách nhau tối thiểu `300 ms` (tránh thu nhiều frame trùng nhau liên tiếp).
- Thu đủ **5 frame** hợp lệ (`DEFAULT_REQUIRED_ENROLLMENT_FRAMES = 5`).
- Tính vector trung bình cộng trên từng chiều:
  $$\bar{v}_i = \frac{1}{N} \sum_{k=1}^{N} v^{(k)}_i, \quad N = 5$$
- Chuẩn hóa L2 để thu được **Biometric Template** đơn vị:
  $$\hat{v} = \frac{\bar{v}}{\|\bar{v}\|_2}$$
- Lưu $\hat{v}$ vào `SharedPreferencesFaceTemplateStore` theo key `face_template_<username_lowercase>`.

### 4.3. Quy trình Verification 1:1 (Xác thực khuôn mặt)
- Kiểm tra template đã tồn tại cho `username`; nếu chưa có trả về `NotEnrolled` (mã lỗi `902`).
- Hệ thống đánh giá các mẫu hợp lệ cách nhau tối thiểu `350 ms`.
- Chuẩn hóa L2 cả vector đầu vào $\hat{p}$ và template $\hat{t}$, tính **Matching Score** bằng Cosine Similarity:
  $$\text{score} = \sum_{i=0}^{D-1} \hat{p}_i \cdot \hat{t}_i \in [-1, 1]$$
- So sánh với `Threshold` (mặc định `0.75f`, chỉnh được trong `[0.50, 0.92]`):
  - Nếu `score >= threshold`: đặt lại bộ đếm lỗi, trả về `Matched(score, threshold)` → đăng nhập thành công (`UserSession` lưu kèm `matchingScore` và `threshold`).
  - Nếu `score < threshold`: tăng `consecutiveMismatches`. Khi đạt **4 lần liên tiếp** (`DEFAULT_MAX_CONSECUTIVE_MISMATCHES = 4`), trả về `Failed(lastScore, threshold)`.

---

## 5. An toàn luồng & Quản lý vòng đời (Concurrency & Lifecycle)

Do CameraX, ML Kit và Compose hoạt động bất đồng bộ trên nhiều luồng, pipeline được bảo vệ qua 3 lớp:

1. **Lớp Interpreter (`TfliteInterpreterRunner`)**:
   - Dùng `synchronized(lock)` kết hợp cờ `@Volatile private var closed = false` bao bọc cả `interpreter.run(...)` và `interpreter.close()`.
   - Nếu `close()` được gọi khi một inference đang chạy trên luồng nền, `close()` chờ inference hiện tại xong rồi mới đóng native interpreter; mọi lời gọi sau đó trả về `null` thay vì ném `IllegalStateException: The Interpreter has already been closed.`.
2. **Lớp Analyzer (`CameraFaceFrameAnalyzer`)**:
   - Dùng `AtomicBoolean isClosed` và `detectorLock` để chặn `detector.process(...)` sau khi `close()`.
   - Dùng `taskListenerExecutor` bọc `inferenceExecutor`: nếu `inferenceExecutor` đã shutdown khi ML Kit trả kết quả muộn, tác vụ hoàn tất chạy inline nhánh cleanup để đảm bảo `isProcessing.set(false)` và `imageProxy.close()` luôn được thực thi, không rò rỉ buffer CameraX hay ném `RejectedExecutionException`.
   - Kết quả phân tích được post về Main Thread qua `callbackExecutor`, kiểm tra lại `!isClosed.get()` trước khi chạm vào state Compose.
3. **Lớp UI (`FaceScanActivity`)**:
   - Tách riêng `DisposableEffect(embedder)`, `DisposableEffect(livenessDetector)`, `DisposableEffect(analysisExecutor)` và `DisposableEffect(lifecycleOwner, analyzer)` để không đóng nhầm tài nguyên khi effect camera re-bind.
   - Khi hoàn tất hoặc bấm Hủy (`finishWithResult` / `handleCancel`), `stopCameraAnalysis()` gọi ngay `clearAnalyzer()`, `unbindAll()` và `analyzer.close()` trước khi `Activity.finish()`.

---

## 6. Lưu trữ & Giá trị cấu hình mặc định

Lưu trong `SharedPreferences` (`biometric_face_templates`) nhằm phục vụ quan sát/debug trực tiếp khi thuyết trình seminar; **không lưu ảnh khuôn mặt gốc** (chỉ lưu vector float nối chuỗi dấu phẩy).

| Tham số | Giá trị mặc định | Phạm vi cho phép | Ghi chú |
|---|---|---|---|
| `Matching Threshold` | `0.75f` | `0.50f .. 0.92f` | Điều chỉnh sự đánh đổi FAR / FRR |
| `Liveness Threshold` | `0.55f` | `0.30f .. 0.90f` | Ngưỡng xác suất lớp Real từ `silentface.tflite` |
| Số frame Enrollment | `5` | Cố định | Trung bình cộng + L2-normalize |
| Số lần không khớp tối đa | `4` | Cố định | Số frame thật sai danh tính liên tiếp trước khi `Failed` |
| Mã lỗi tích hợp | `900..904` | — | `900`: thiếu camera trước; `901`: lỗi nạp model `.tflite`; `902`: chưa enroll; `903`: lỗi mở camera; `904`: thiếu username |

---

## 7. Hạn chế hiện tại & Điểm lưu ý khi thuyết trình Seminar

1. **Giới hạn của Passive Liveness trên camera 2D RGB:**
   - Vì điện thoại Android phổ thông không có cảm biến chiều sâu 3D/hồng ngoại (IR/ToF), `MiniFASNetV2` phân tích dựa trên kết cấu 2D, moiré màn hình, phản chiếu ánh sáng và ngữ cảnh viền quanh mặt (`2.7×`).
   - Kết quả có thể bị ảnh hưởng khi ánh sáng quá yếu, ngược sáng gắt, camera mờ (tăng False Reject) hoặc khi tấn công bằng màn hình độ phân giải rất cao ở khoảng cách che kín viền máy (tăng nguy cơ vượt qua).
2. **Bảo mật lưu trữ mẫu cho mục đích Seminar:**
   - Template được lưu trong `SharedPreferences` thông thường để tiện minh họa; trong hệ thống sản phẩm thực tế cần mã hóa bằng **Android Keystore / EncryptedSharedPreferences** hoặc lưu trong **TEE / StrongBox** qua `BiometricPrompt` Class 3.
3. **Chiến lược kiểm thử:**
   - Logic nghiệp vụ (`FaceAuthEngine`, `SharedPreferencesFaceTemplateStore`), tiền xử lý tensor & an toàn vòng đời (`SilentFaceAntiSpoofingDetector`, `MobileFaceNetEmbedder`, `CameraFaceFrameAnalyzer`), và `LoginViewModel` được kiểm thử tự động bằng 25 JVM unit test trong `demo/app/src/test/`.
   - Độ chính xác thực tế với khuôn mặt thật và ảnh/màn hình điện thoại cần kiểm thử trực tiếp trên thiết bị Android thật có camera trước.
