# MediaGrab — shipping rules

- Repo: public `mikhaeelatefrizk/mediagrab` (`main`). Push to `main` triggers
  `.github/workflows/release.yml`, which tests, lints, builds, signs and publishes a new
  GitHub Release (`v1.0.<run_number+1>`) with the APK and `update.json`.
- Every change must ship: edit -> run `.\gradlew.bat testReleaseUnitTest lintRelease
  compileDebugAndroidTestKotlin` -> commit -> `git push origin main` -> wait for CI to go
  green -> verify the new release has the APK + `update.json`. Use `pwsh -File
  scripts\ship.ps1 -Message "..."` to do all of that in one step.
- Releases are read anonymously from the public repo; `UPDATE_TOKEN` is optional (rate-limit
  only) and must never be committed. Never commit `keystore.properties`, `*.jks`,
  `local.properties`, APKs or build output either.
- The phone updates itself from the latest release: background check every 15 minutes, on
  every network reconnect while running, and on foreground; the APK download resumes from
  its `.part` file; checksum, package, versionCode and signer certificate are verified
  before Android's install confirmation is shown. Do not weaken those checks.
- After CI is green, the release is live for the phone; install it once on a connected
  device (`adb install -r`) only when device verification is requested. Never touch the
  root `MediaGrab.apk`, and never connect to the Galaxy A52s (only target the S25's mDNS
  Wireless-debugging service).
- Update `NOTES.md` with decisions/progress and keep docs truthful about what was verified
  on-device vs. only by tests/lint/CI.
