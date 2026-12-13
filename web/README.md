# Web app (browser, no install)

Live: https://mckova.github.io/phone-scan/ (GitHub Pages, deployed by .github/workflows/pages.yml).

Flow (screens approved by May 2026-12-13): home (scans + status) -> pick room -> guided scan (scanned
surfaces stay drawn, coverage %, arrow to the largest unseen wall gap, mini map; room can end at 90%)
-> room done (outline, area, sides, ceiling height) -> next room or apartment summary. No server prompt:
scans stay on the phone and upload by themselves once an admin sets a server in Settings.
Signal: near-inaudible 18-20 kHz chirp every 2 s (May's choice; replaces the audible 150 Hz-15 kHz sweep).
Keyframes (AR mode, WebXR camera-access): JPEG + view/projection matrices + 96x72 depth grid every 15 cm
or 12 deg, indexed in media/keyframes/keyframes.jsonl, input for a 1:1 textured model in the cloud.

Static files; serve over HTTPS (camera, mic and WebXR need a secure context).

| | Android Chrome | iPhone Safari / other browsers |
|---|---|---|
| Phone pose (trajectory) | WebXR `immersive-ar` (ARCore) | no |
| Depth points | WebXR `depth-sensing` (ARCore), 40x30 samples every 0.25 s, 2 cm voxels | no |
| Video | no (camera belongs to the AR session) | MediaRecorder + frame times (`requestVideoFrameCallback`) |
| Motion sensors | no | DeviceMotion / DeviceOrientation (permission prompt on iPhone) |
| Sweeps + raw audio | yes: same schedule as the add-on (10 s room noise, 150 Hz-15 kHz, 0.5 s, every 2 s), mic with echo cancellation / noise suppression / AGC requested off, 24-bit WAV | same |
| Temperature, humidity, thermal | no | no |

Each sweep is found in the recording by matched filter (first one within +-1 s of its schedule,
the rest within +-30 ms) and cut as a 2 s window starting 5 ms before the direct sound, like
`phonecore` SweepCutter. Heavy files (sweeps, minute-long raw audio WAVs, video) wait in IndexedDB
until the cloud verifies their SHA-256, then are deleted. Upload = the native apps' API: POST the
light `.sscan`, then chunked PUT per file in priority order. Without a server the scan can be saved
as one zip.

The cloud serves these files at /app/ when SPACESCAN_WEB_APP_DIR points here (same origin), or allows the page origin via SPACESCAN_CORS_ORIGINS (space-scan ffab63d). Scans without geometry (iPhone) are accepted: no rooms, sweeps analysed without position.

Tests: `node web/test/core.test.mjs`. Checked 2026-12-12 in headless Chromium with a simulated
microphone (16/16 sweeps found; upload to a local space-scan cloud verified every file).
Not yet run on a real phone.
