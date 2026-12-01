# Third-Party Notices

Wallet Watcher Android is licensed under the Apache License, Version 2.0.
This project bundles or depends on the following permissive open-source components (Apache-2.0 / MIT only):

## 1. ONNX Runtime (`com.microsoft.onnxruntime:onnxruntime-android`)
- **License**: MIT License
- **Additional Bundled Notice**: `classes.jar` inside `onnxruntime-android-1.32.0.aar` includes `META-INF/LICENSE-1DS` (Apache License, Version 2.0).
- **Telemetry Configuration**: Wallet Watcher explicitly disables ONNX Runtime telemetry at initialization via `OrtEnvironment.getEnvironment().setTelemetry(false)` and performs purely offline local inference with zero outbound network traffic.
- **Copyright**: Copyright (c) Microsoft Corporation
- **Source**: https://github.com/microsoft/onnxruntime
- **Maven Artifact**: `com.microsoft.onnxruntime:onnxruntime-android:1.32.0`

## 2. Zip4j (`net.lingala.zip4j:zip4j`)
- **License**: Apache License, Version 2.0
- **Source**: https://github.com/srikanth-lingala/zip4j
- **Maven Artifact**: `net.lingala.zip4j:zip4j:2.11.5`

## 3. PP-OCRv4 Mobile ONNX Weights (Detection & Recognition)
- **License**: Apache License, Version 2.0
- **Copyright**: Copyright (c) PaddlePaddle Authors / RapidAI Contributors
- **Upstream Sources**:
  - Model weights: https://huggingface.co/SWHL/RapidOCR/tree/main/PP-OCRv4 (RapidAI/RapidOCR)
  - Original architecture & training: https://github.com/PaddlePaddle/PaddleOCR
- **Bundled Assets & SHA-256**:
  - `app/src/main/assets/ocr/ch_PP-OCRv4_det_infer.onnx` (`4,745,517` bytes)
    - SHA-256: `d2a7720d45a54257208b1e13e36a8479894cb74155a5efe29462512d42f49da9`
  - `app/src/main/assets/ocr/ch_PP-OCRv4_rec_infer.onnx` (`10,857,958` bytes)
    - SHA-256: `48fc40f24f6d2a207a2b1091d3437eb3cc3eb6b676dc3ef9c37384005483683b`

## 4. PaddleOCR Character Dictionary (`ppocr_keys_v1.txt`)
- **License**: Apache License, Version 2.0
- **Copyright**: Copyright (c) PaddlePaddle Authors. All Rights Reserved.
- **Upstream Source**: https://raw.githubusercontent.com/PaddlePaddle/PaddleOCR/main/ppocr/utils/ppocr_keys_v1.txt
- **Bundled Asset & SHA-256**:
  - `app/src/main/assets/ocr/ppocr_keys_v1.txt` (`26,250` bytes, `6,623` entries)
    - SHA-256: `a1c84d9bdb9ab29043c58896224d32941783eb821629618416dcb08f12886492`
