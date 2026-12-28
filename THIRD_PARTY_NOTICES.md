# Third-Party Notices & Licenses

Gallery Live Lens (`io.github.inify.gallerylivelens`) is licensed under the [MIT License](LICENSE).
The project bundles or depends on the following third-party open-source software and pre-trained models, each governed by its own license terms:

| Component | Usage in Project | License | Source |
| :--- | :--- | :--- | :--- |
| **PaddleOCR (`PP-OCRv6 Small`)** | Bundled offline text detection & recognition ONNX weights (`ppocrv6_small_det.onnx`, `ppocrv6_small_rec.onnx`, `ppocrv6_keys.txt`) | Apache License 2.0 | https://github.com/PaddlePaddle/PaddleOCR |
| **ONNX Runtime (`onnxruntime-android`)** | On-device neural network inference runtime (`libonnxruntime.so`) | MIT License | https://github.com/microsoft/onnxruntime |
| **Google ML Kit Barcode Scanning** | Bundled offline QR & barcode scanning (`com.google.mlkit:barcode-scanning`) | Google APIs / ML Kit Terms of Service | https://developers.google.com/ml-kit/vision/barcode-scanning |
| **AndroidX & Material Components** | Core Android UI and Jetpack libraries | Apache License 2.0 | https://developer.android.com/jetpack |

> Note: The MIT license in [LICENSE](LICENSE) applies solely to the original source code and scripts authored for Gallery Live Lens. All third-party binaries, libraries, and model weights remain subject to their respective licenses above.
