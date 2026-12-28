# CydhsAlarm (Android APK Wrapper + Termux Qwen Ready)

Sistem alarm multi-sensor taktis + pemutar musik lokal (IndexedDB, 5-Band EQ, Repeat/Shuffle/Crossfade/Sleep Timer, Voice Command `id-ID`) + Video-to-Audio Trimmer 16-bit WAV + saklar Qwen AI lokal (*on-demand*) untuk **Meizu 20 Infinity** (non-root).

## Struktur Utama
- `sentinel_alarm.html` — Aplikasi web 1 file (otomatis disalin ke `app/src/main/assets/` oleh GitHub Actions).
- `qwen_termux.sh` — Skrip kontrol `llama-server` lokal di Termux (port `8080`, CORS sudah izinkan `http://127.0.0.1:18765`).
- `app/` — Project Kotlin Android SDK murni (WebView + `LocalAssetServer` `127.0.0.1:18765` + `AlarmGuardService` + sensor Proximity hardware + ekspor WAV ke `Downloads/CydhsAlarm/`).
- `.github/workflows/build-apk.yml` — Workflow otomatis compile APK tanpa `gradlew.jar`.

## Push ke GitHub & Build APK
```bash
cd ~/CydhsAlarm
git init
git add .
git commit -m "Initial CydhsAlarm APK project"
git branch -M main
git remote add origin https://github.com/USERNAME/CydhsAlarm.git
git push -u origin main
```

Setelah push:
1. Buka tab **Actions** → pilih **Build CydhsAlarm APK**.
2. Tunggu build selesai (hijau).
3. Unduh artifact **`CydhsAlarm-debug-apk`** (`CydhsAlarm-debug.apk`).
4. Install di Meizu 20 Infinity & tekan tombol **Bebas Hemat Baterai** di tab **Log & AI** agar tidak dibunuh Flyme OS saat layar mati.

## Opsional: Qwen AI Lokal di Termux
```bash
bash qwen_termux.sh init-config
nano ~/.cydhsalarm_qwen.conf   # sesuaikan MODEL_PATH
bash qwen_termux.sh start
bash qwen_termux.sh status
```
Jika tidak dipakai (misal saat live streaming), matikan lewat `bash qwen_termux.sh stop` dan biarkan saklar **Qwen AI** di aplikasi dalam posisi **OFF**.
