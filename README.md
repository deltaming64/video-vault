# Video Vault (JavaFX desktop)

Requirements: JDK 21+, Maven, FFmpeg + ffprobe on PATH, VLC installed.
Optional (for link downloads): Python + yt-dlp (the app can install it via pip).

Run:   mvn javafx:run
"C:\Maven\apache-maven-3.10.3\bin\mvn.cmd" javafx:run

- Import file: re-encodes to HEVC, stored in ~/VideoVault
- Paste link + "Download & import": downloads with yt-dlp, compresses, stores
- Double-click a row to play


