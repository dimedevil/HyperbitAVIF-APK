# Hyperbit AVIF Studio — Android Native (1:1 Port)

Porting native Android (Kotlin + C++ JNI) 1:1 dari **Hyperbit AVIF Studio**, dilengkapi **libavif v1.4.1 + libaom v3.13.2** asli yang dikompilasi langsung ke dalam APK melalui **GitHub Actions**.

## Fitur Lengkap (1:1 Parity)
- **Format Output**: AVIF (libavif 1.4.1 + libaom 3.13.2 JNI), WebP, HEIC, HEIF, JPG, PNG.
- **Input Multi-Format**: JPG, PNG, WebP, AVIF, HEIC/HEIF, BMP, GIF, dan vektor SVG (via AndroidSVG).
- **Kontrol AV1 Mendalam**: Kualitas 1–100, Speed 0–10, Lossless, Chroma Subsampling (4:2:0 / 4:2:2 / 4:4:4), Perceptual Tuning (Auto / IQ / SSIM / PSNR).
- **Dimensi & Geometri**: Preset resolusi (720p–4K), Custom W/H, Crop Rasio Aspek (1:1, 4:3, 3:4, 16:9, 9:16, 3:2, 4:5) + 9-Anchor Fokus.
- **Unsharp Mask C++ Native**: Penajaman gambar (Off / Ringan / Sedang / Kuat) langsung di buffer RGBA C++.
- **Batch & Arsip**: Import File/Folder/Share Intent, Filter Sumber, Estimasi Ukuran Live, Multi-Thread Profile, Perbandingan Visual Before/After Split-Slider, serta Ekspor Batch `.ZIP` dan `.7Z` (LZMA2).

## Cara Build APK di GitHub Actions
1. Push seluruh isi folder ini ke repository GitHub Anda (pastikan `.github/workflows/build-apk.yml` ikut ter-upload).
2. Buka tab **Actions** pada repository GitHub.
3. Workflow **Build Hyperbit AVIF Android APK** akan berjalan otomatis dan membangun signed APK (`arm64-v8a` + `x86_64`).
4. Setelah selesai, unduh **Hyperbit-AVIF-Android-APK** dari bagian **Artifacts** dan pasang di perangkat Android Anda (Android 9 / API 28+).
