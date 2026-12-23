# Contributing to Gendev Webcam

Contributions are welcome! Please keep changes focused, permissively licensed (MIT / Apache-2.0 / BSD), and performance-first.

## Engineering Rules
1. Never introduce unnecessary CPU-side frame copies or unbounded queues.
2. Prefer hardware codecs (`MediaCodec` on Android, Media Foundation on Windows).
3. Keep LAN operation fully functional without cloud servers or accounts.
4. Ensure all interactive Android UI controls maintain >= 48dp touch targets and proper accessibility descriptions.
5. Verify builds before opening a PR (`./gradlew :app:assembleDebug`).
