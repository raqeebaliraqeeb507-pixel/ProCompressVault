1. Copy `app/` into your repo (back up any same-named files first).
2. After your PIN/fingerprint succeeds, show: VaultScreen(accountId = <signed-in Gmail id>, sync = VaultSyncHook { id, json -> <your cloud upload> })
3. Gradle: androidx.activity:activity-compose, Compose material3, media3-exoplayer and media3-ui (same version as your transformer), kotlinx-coroutines-android.
4. Manifest: WRITE_EXTERNAL_STORAGE with android:maxSdkVersion="28".
5. Your lock must not remove VaultScreen while the video picker or delete dialog is open, or the result is lost.
6. The hook sends folder metadata only, not video files. Videos already in filesDir/vault are not listed or changed.
