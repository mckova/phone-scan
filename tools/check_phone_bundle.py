"""Feeds a phone-only .sscan (written by the Android phonecore test, or by the iOS app) through the REAL
space-scan cloud: POST the light bundle, upload every device file in tier/priority order with the same
chunked PUT the add-on relay uses, then print what the package says.

    python tools/check_phone_bundle.py out/phone.sscan out/phone_files
Needs space-scan/pipeline installed (pip install -e space-scan/pipeline) plus fastapi, httpx.
"""
import json
import sys
import tempfile
from pathlib import Path

from fastapi.testclient import TestClient
from spacescan.cloud import LocalStore
from spacescan.cloud.api import create_app
from spacescan.cloud.uploads import priority


def main(bundle: Path, files: Path) -> dict:
    store = LocalStore(Path(tempfile.mkdtemp()) / "store")
    tok = store.create_account("u-phone", "org-a", "inspector")
    H = {"authorization": f"Bearer {tok}"}
    c = TestClient(create_app(store))
    r = c.post("/v1/scans", content=bundle.read_bytes(), headers=H)
    assert r.status_code == 201, r.text
    sid = r.json()["scan_id"]
    names = sorted((p.relative_to(files).as_posix() for p in files.rglob("*") if p.is_file()), key=lambda n: (priority(n), n))
    for n in names:
        data, off = (files / n).read_bytes(), 0
        while off < len(data):
            st = c.put(f"/v1/scans/{sid}/uploads/{n}", params={"offset": off}, content=data[off:off + 256 * 1024], headers=H)
            assert st.status_code == 200, (n, st.text)
            off = st.json()["received"]
        assert st.json()["verified"], n
    pkg = c.get(f"/v1/scans/{sid}/package", headers=H).json()
    ev = pkg["acoustics"]["events"]
    out = {
        "status": c.get(f"/v1/scans/{sid}", headers=H).json().get("status"),
        "rooms": [(r["id"], r["area_m2"]) for r in pkg["rooms"]],
        "capture.audio": pkg["capture"]["audio"],
        "depth_sensor": pkg["capture"]["depth_sensor"],
        "sweeps": len(ev),
        "sweeps_with_position": sum(1 for e in ev if e.get("position_world")),
        "sweeps_audio_ok": sum(1 for e in ev if e.get("audio_ok")),
        "rt60_example": next((e.get("rt60") for e in ev if e.get("rt60")), None),
        "audio_issues": pkg["summary"]["audio_issues"],
        "pending": pkg.get("pending_on_addon"),
        "files": sorted(f["path"] for f in pkg["files"] if f["path"].startswith("derived/")),
    }
    for name in ("derived/acceptance.json", "derived/cadabra_scan.json"):
        rr = c.get(f"/v1/scans/{sid}/files/{name}", headers=H)
        if rr.status_code == 200:
            out[name] = rr.json()
    return out


if __name__ == "__main__":
    res = main(Path(sys.argv[1]), Path(sys.argv[2]))
    print(json.dumps(res, ensure_ascii=False, indent=1, default=str)[:6000])
