# phone-scan

Phone-only version of the apartment scanner: what the clip-on add-on collects, as close as an iPhone or an
Android phone can get by itself. Scans are written in the same `.sscan` bundle and uploaded with the same
cloud API as the add-on path (space-scan pipeline), marked `capture_kind: phone_only`.

- Stream-by-stream comparison (Hebrew): [docs/stream-mapping.md](docs/stream-mapping.md)
- `ios/StrayScannerFork/` — fork of [strayrobots/scanner](https://github.com/strayrobots/scanner) (MIT) + `StrayScanner/PhoneScan/`
- `android/` — fork of google-ar/arcore-android-sdk `samples/raw_depth_java` (Apache-2.0) +
  `android/phonecore` (phone logic, plain Kotlin, tested) + `android/spacescan-core` (vendored space-scan core; `tools/sync-core.sh`)
- `tools/check_phone_bundle.py` — runs a phone bundle through the real space-scan cloud ingest

CI (`.github/workflows/build.yml`) runs the phone-logic tests, builds a debug APK and builds the iOS app unsigned.
