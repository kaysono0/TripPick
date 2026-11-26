# Third-Party Notices & Model Provenance

TripPick bundles and depends on the following open-source libraries, icons, and on-device machine learning models.

## 1. On-Device Models & Native Assets

| Asset | SHA-256 | Source & License |
| :--- | :--- | :--- |
| `app/src/main/assets/models/mobilenet_v3_large.tflite` | `11af3c560dfeed7737cb4c03c23bf52a8403020784192d4dea0b74862a12828d` | MediaPipe Image Embedder (MobileNetV3-Large) · Apache-2.0 |
| `app/src/main/assets/models/face_landmarker.task` | `64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff` | MediaPipe Face Landmarker · Apache-2.0 |
| `app/src/main/assets/models/blaze_face_full_range.tflite` | `3698b18f063835bc609069ef052228fbe86d9c9a6dc8dcb7c7c2d69aed2b181b` | MediaPipe BlazeFace Full-Range · Apache-2.0 |
| `app/src/main/assets/models/nima.tflite` | `2b840d614b70469ca63b3b119c85b909f9606f67c1ef37a2ebba9fcb9abac26e` | Converted from `idealo/image-quality-assessment` (upstream code: Apache-2.0). *Note: upstream does not publish a separate weight-only license file and weights were trained on AVA; downstream commercial redistributors should review upstream terms independently.* |
| `app/src/main/jniLibs/arm64-v8a/liblargenative.so` | `253277ec64010653586c49028b455cdab219753a2fd5fddc66c528e3688d01a8` | Built from `android/nima-probe/native/` (LittleCMS 2.19 MIT + Pillow 12.3.0 HPND + Apache Arrow C header Apache-2.0) |

## 2. Core Android Dependencies

- **AndroidX, Jetpack Compose, Room, Navigation, ExifInterface** — Apache License 2.0
- **Kotlin & Kotlinx Coroutines** — Apache License 2.0
- **Coil 3** — Apache License 2.0
- **Google LiteRT & MediaPipe Tasks Vision** — Apache License 2.0
- **Hugeicons Free (Stroke Rounded)** — MIT License (`app/src/main/assets/licenses/hugeicons-MIT.txt`)
- **Material Icons** — Apache License 2.0
- **Alibaba Cloud EMAS Crash Analysis SDK** *(optional, disabled unless build-time credentials are provided)* — Alibaba Cloud SDK Terms
