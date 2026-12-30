# Lettuce Guard (LettuceDMai)

Offline Android application that reports lettuce condition as **Healthy** or **Powdery Mildew** using an on-device YOLOv8s TensorFlow Lite model. Other diseases (such as Downy Mildew) are recognised by the model but hidden, and non-lettuce objects are filtered out, so neither produces a result. It also has live camera scanning, GPS-tracked 3×3m field grid mapping, a pinned plants photo gallery, and custom AI model management.

## Requirements

- **Android Studio** (Ladybug or newer recommended)
- **JDK 17** or **JDK 21**
- **Android SDK** (Compile SDK 35, Min SDK 24 / Android 7.0+)

## Getting Started (For Collaborators)

1. **Clone the repository:**
   ```bash
   git clone <REPO_URL>
   cd LettuceDMai
   ```
2. **Open in Android Studio:**
   - Choose **File → Open** and select this project folder.
   - Android Studio will automatically generate `local.properties` with your local Android SDK path and sync Gradle dependencies.
3. **Run the app:**
   - Connect an Android phone via USB (with USB Debugging enabled) or start an emulator.
   - Click **Run ▶** (or build via `./gradlew assembleDebug`).

> **Note:** Release signing uses a private keystore (`keystore/lettuceguard-release.jks`) which is excluded from Git for security. Debug builds work out of the box without any keystore.

## Project Structure

- `app/src/main/java/com/lettuceguard/app/` — Kotlin source files (`MainActivity`, `LettuceDetector`, `FieldMapView`, `LocationTracker`, `PlantFieldRepository`, `ModelManager`, etc.)
- `app/src/main/res/` — Layouts, drawables, colors, and UI resources
- `app/src/main/assets/` — Bundled `lettuce_disease.tflite` model and sample leaf image
- `training/` — Colab notebook and dataset script for retraining the YOLOv8s model (see `training/README.md`)
