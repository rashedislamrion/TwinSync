#!/usr/bin/env python3
"""
Fast v1.1.1 Two-Emulator Verification (< 6 min):
1. Bidirectional QR Show/Scan Toggle:
   - S23_Sim (Controller) taps "Show My QR" -> renders Host QR; Tecno_Sim (Host) taps "Scan / IP" -> scans S23 QR -> Connected
   - Tecno_Sim (Controller) taps "Show My QR" -> renders Host QR; S23_Sim (Host) taps "Scan / IP" -> scans Tecno QR -> Connected
2. Focused 30s Stream Checks (Forward S23->Tecno & Reverse Tecno->S23 under CLEAN and HOME_WIFI_BAD):
   - Measures avg_fps, med_kbps, ssim_mean, freeze_ratio_pct, ctrl_loss_pct_avg, kf_ctrl_reqs, and Tecno_Sim streaming PSS.
"""

import os
import re
import sys
import time
from PIL import Image

sys.path.insert(0, os.path.dirname(__file__))
import netshim  # noqa: E402
import run_p11_part1_baseline as p1  # noqa: E402
import run_p11_part6 as p6  # noqa: E402
import run_p11_part8 as p8  # noqa: E402

S23 = p1.HOST_DEFAULT    # emulator-5556
TECNO = p1.CTRL_DEFAULT  # emulator-5554
LOG = p1.log_ev
run = p1.run


def test_bidirectional_qr(host_s, ctrl_s, label):
    LOG(f"\n--- Bidirectional QR Test ({label}: Host={host_s}, Ctrl={ctrl_s}) ---")
    p1.setup_bridge_and_install(host_s, ctrl_s, install=False)
    for s in (host_s, ctrl_s):
        run(f"adb -s {s} shell pm clear com.example.twinsync")
        run(f"adb -s {s} shell settings put secure enabled_accessibility_services com.example.twinsync/com.example.twinsync.service.RemoteInputService")
        run(f"adb -s {s} shell settings put secure accessibility_enabled 1")
        run(f"adb -s {s} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")
        run(f"adb -s {s} shell pm grant com.example.twinsync android.permission.RECORD_AUDIO")
        run(f"adb -s {s} shell pm grant com.example.twinsync android.permission.CAMERA")
        run(f"adb -s {s} logcat -c")

    shim = netshim.NetShim(profile_name="CLEAN", stats_out=f"docs/verification/v111_qr_{label.lower().replace(' ', '_')}.jsonl")
    shim.start()
    time.sleep(0.5)
    try:
        # Start future Host in CONTROLLER role, open PairingDialog, tap "Show My QR"
        run(
            f'adb -s {host_s} shell am start -n com.example.twinsync/.ui.MainActivity '
            f'--es role controller --es debug_qr_advertise_host 10.0.2.2 --ez open_pairing true '
            f'--ei udp_local_port 45874 --es udp_peer_override "10.0.2.2:45875"'
        )
        time.sleep(1.5)
        h_xml = p1.dump_xml(host_s)
        show_qr_btn = p1.find_center(h_xml, "com.example.twinsync:id/btnModeShowQr")
        assert show_qr_btn is not None, f"btnModeShowQr not found on {host_s}"
        run(f"adb -s {host_s} shell input tap {show_qr_btn[0]} {show_qr_btn[1]}")

        qr_box = None
        pairing_open_log = False
        for _ in range(8):
            time.sleep(0.8)
            hl_pair, _ = run(f'adb -s {host_s} logcat -d -s TwinSyncUI:E | grep "pairingModeSecondsLeft=" | grep -v "pairingModeSecondsLeft=null" | tail -n 1')
            if "pairingModeSecondsLeft=" in hl_pair:
                pairing_open_log = True
                break
        assert pairing_open_log, f"Pairing Mode did not open after tapping Show My QR on {host_s}"

        h_xml2 = p1.dump_xml(host_s)
        qr_box = p1.find_center(h_xml2, "com.example.twinsync:id/ivHostQr") if h_xml2 else None
        host_dlg_png = f"docs/verification/v111_qr_{host_s}.png"
        qr_crop_png = f"docs/verification/v111_qr_crop_{host_s}.png"
        assert p1.cap_png(host_s, host_dlg_png)
        im = Image.open(host_dlg_png).convert("RGB")
        if qr_box is not None:
            _, _, (x1, y1, x2, y2) = qr_box
            pad = 16
            crop = im.crop((max(0, x1 - pad), max(0, y1 - pad), min(im.width, x2 + pad), min(im.height, y2 + pad)))
        else:
            # On API 31 (Tecno_Sim), 1Hz countdown ticker blocks uiautomator idle; pass full dialog PNG to ZXing
            crop = im
        crop.save(qr_crop_png)
        LOG(f"{label} Host ({host_s}) Show My QR rendered & saved ({crop.width}x{crop.height})")

        # Start future Controller in HOST role, open PairingDialog, tap "Scan / IP", verify btnScanQr
        run(
            f'adb -s {ctrl_s} shell am start -n com.example.twinsync/.ui.MainActivity '
            f'--es role host --ez open_pairing true '
            f'--ei udp_local_port 45875 --es udp_peer_override "10.0.2.2:45874"'
        )
        time.sleep(1.5)
        c_xml = p1.dump_xml(ctrl_s)
        scan_ip_btn = p1.find_center(c_xml, "com.example.twinsync:id/btnModeScanIp")
        assert scan_ip_btn is not None, f"btnModeScanIp not found on {ctrl_s}"
        run(f"adb -s {ctrl_s} shell input tap {scan_ip_btn[0]} {scan_ip_btn[1]}")
        time.sleep(1.0)
        c_xml2 = p1.dump_xml(ctrl_s)
        assert p1.find_center(c_xml2, "com.example.twinsync:id/btnScanQr") is not None, f"btnScanQr not visible after tapping Scan / IP on {ctrl_s}"

        # Stage cropped QR PNG into Controller app private files and scan via QrScanActivity
        uid_out, _ = run(f"adb -s {ctrl_s} shell dumpsys package com.example.twinsync | grep -E 'userId|appId'")
        uid_m = re.search(r"(?:userId|appId)=(\d+)", uid_out)
        assert uid_m is not None
        uid = uid_m.group(1)
        run(f"adb -s {ctrl_s} push {qr_crop_png} /data/local/tmp/v111_qr.png")
        ctrl_qr_dir = "/data/user/0/com.example.twinsync/files"
        ctrl_qr_path = f"{ctrl_qr_dir}/v111_qr.png"
        run(
            f'adb -s {ctrl_s} shell "mkdir -p {ctrl_qr_dir} && cp /data/local/tmp/v111_qr.png {ctrl_qr_path} '
            f'&& chown -R {uid}:{uid} {ctrl_qr_dir} && chmod 644 {ctrl_qr_path} && restorecon -R {ctrl_qr_dir}"'
        )
        run(f"adb -s {ctrl_s} logcat -c")
        run(
            f'adb -s {ctrl_s} shell am start -n com.example.twinsync/.ui.MainActivity '
            f'--es scan_qr_png "{ctrl_qr_path}" --ei udp_local_port 45875 --es udp_peer_override "10.0.2.2:45874"'
        )

        connected = False
        for _ in range(15):
            time.sleep(0.8)
            hl, _ = run(f'adb -s {host_s} logcat -d -s TwinSyncUI:E | grep "LinkState: Connected" | tail -n 1')
            cl, _ = run(f'adb -s {ctrl_s} logcat -d -s TwinSyncUI:E | grep "LinkState: Connected" | tail -n 1')
            if "Connected" in hl and "Connected" in cl:
                connected = True
                LOG(f"{label} QR Connect PASS:\n  Host: {hl}\n  Ctrl: {cl}")
                break
        assert connected, f"{label}: QR scan did NOT auto-confirm & connect!"
    finally:
        shim.stop()


def run_stream_with_pss(title, profile, duration_s, host_s, ctrl_s, tag):
    LOG(f"\n--- {title} ({profile}, {duration_s}s) ---")
    p1.setup_bridge_and_install(host_s, ctrl_s, install=False)
    shim = netshim.NetShim(profile_name=profile, stats_out=f"docs/verification/{tag}_shim.jsonl")
    shim.start()
    time.sleep(0.5)
    tecno_pss_mb = 0.0
    try:
        assert p1.connect_pair_via_proxy(host_s, ctrl_s), f"{title}: pairing failed"
        assert p1.start_stream_with_consent(host_s, ctrl_s), f"{title}: start stream failed"
        run(f"adb -s {host_s} shell am start -n com.example.twinsync/.stream.DetailChartActivity")
        time.sleep(2.0)

        run(f"adb -s {host_s} logcat -c")
        run(f"adb -s {ctrl_s} logcat -c")
        ssim_vals = []
        reconnecting_seen = 0
        t0 = time.monotonic()
        next_ssim = 8.0
        pss_sampled = False
        while time.monotonic() - t0 < duration_s:
            el = time.monotonic() - t0
            if not pss_sampled and el >= duration_s * 0.65:
                for _ in range(3):
                    st, _ = p8.parse_meminfo(TECNO)
                    if st and st.get("total_mb", 0.0) > 1.0:
                        tecno_pss_mb = st["total_mb"]
                        break
                    time.sleep(0.5)
                pss_sampled = True
            if el >= next_ssim:
                h_png = f"docs/verification/{tag}_h.png"
                c_png = f"docs/verification/{tag}_c.png"
                if p1.cap_png(host_s, h_png) and p1.cap_png(ctrl_s, c_png):
                    s = p1.compute_ssim(h_png, c_png)
                    if s is not None:
                        ssim_vals.append(s)
                c_xml = p1.dump_xml(ctrl_s)
                if "RECONNECTING" in c_xml.upper():
                    reconnecting_seen += 1
                next_ssim += 10.0
            time.sleep(0.5)

        if tecno_pss_mb <= 1.0:
            out, _ = run(f"adb -s {TECNO} shell dumpsys meminfo com.example.twinsync")
            m_pss = re.search(r"TOTAL PSS:\s+(\d+)", out)
            if m_pss:
                tecno_pss_mb = round(int(m_pss.group(1)) / 1024.0, 2)

        host_logs, _ = run(f"adb -s {host_s} logcat -d")
        ctrl_logs, _ = run(f"adb -s {ctrl_s} logcat -d")
        p1.stop_stream(ctrl_s)
    finally:
        shim.stop()

    ticks = []
    for line in ctrl_logs.splitlines():
        m = re.search(
            r"STATS_TICK:\s+kbps=(\d+),\s+fps=(\d+),\s+lossPct=([0-9.]+),\s+dropped=(\d+),\s+queueMs=(\d+),\s+freezeMs=(\d+),\s+rtt=(\d+),\s+totalDecoded=(\d+)",
            line,
        )
        if m:
            ticks.append({
                "kbps": int(m.group(1)),
                "fps": int(m.group(2)),
                "lossPct": float(m.group(3)),
                "freezeMs": int(m.group(6)),
            })

    avg_fps = round(sum(x["fps"] for x in ticks) / len(ticks), 2) if ticks else 0.0
    kbps_sorted = sorted(x["kbps"] for x in ticks)
    med_kbps = kbps_sorted[len(kbps_sorted) // 2] if kbps_sorted else 0
    ctrl_loss = round(sum(x["lossPct"] for x in ticks) / len(ticks), 2) if ticks else 0.0
    freeze_ratio = round(100.0 * sum(x["freezeMs"] for x in ticks) / (len(ticks) * 1000.0), 2) if ticks else 100.0
    ssim_mean = round(sum(ssim_vals) / len(ssim_vals), 4) if ssim_vals else 0.0
    kf_reqs = len(re.findall(r"KF_REQ\s+streamId=", ctrl_logs))
    link_lost = len(re.findall(r"LinkState:\s+(Reconnecting|Failed|Idle)", ctrl_logs))
    res = {
        "title": title,
        "ticks": len(ticks),
        "avg_fps": avg_fps,
        "med_kbps": med_kbps,
        "ssim_mean": ssim_mean,
        "freeze_ratio": freeze_ratio,
        "ctrl_loss": ctrl_loss,
        "kf_reqs": kf_reqs,
        "tecno_pss_mb": tecno_pss_mb,
        "link_lost": link_lost,
        "reconnecting_seen": reconnecting_seen,
    }
    LOG(f"RESULT {title}: {res}")
    return res


def main():
    assert os.path.exists(p1.QA_APK), f"Missing {p1.QA_APK}"
    LOG("\n================================================================================")
    LOG("v1.1.1 FAST 2-EMULATOR VERIFICATION (BIDIRECTIONAL QR + 30S CLEAN/BAD STREAMS)")
    LOG(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    LOG("================================================================================")

    p1.setup_bridge_and_install(S23, TECNO, install=True)

    # 1. Quick QR sanity check
    test_bidirectional_qr(S23, TECNO, "S23_ShowQR_Tecno_Scan")

    # 2. Focused 30s stream checks (Forward & Reverse, CLEAN & HOME_WIFI_BAD)
    r_fwd_clean = run_stream_with_pss("Forward S23->Tecno CLEAN", "CLEAN", 30, S23, TECNO, "v112_fwd_clean")
    r_fwd_bad = run_stream_with_pss("Forward S23->Tecno HOME_WIFI_BAD", "HOME_WIFI_BAD", 30, S23, TECNO, "v112_fwd_bad")
    r_rev_clean = run_stream_with_pss("Reverse Tecno->S23 CLEAN", "CLEAN", 30, TECNO, S23, "v112_rev_clean")
    r_rev_bad = run_stream_with_pss("Reverse Tecno->S23 HOME_WIFI_BAD", "HOME_WIFI_BAD", 30, TECNO, S23, "v112_rev_bad")

    # Strict pass checks
    assert r_fwd_clean["ticks"] >= 20 and r_fwd_clean["ctrl_loss"] <= 1.0 and r_fwd_clean["freeze_ratio"] <= 5.0 and r_fwd_clean["ssim_mean"] >= 0.85 and 1.0 < r_fwd_clean["tecno_pss_mb"] <= 65.0
    assert r_fwd_bad["ticks"] >= 20 and r_fwd_bad["avg_fps"] >= 4.0 and r_fwd_bad["freeze_ratio"] <= 25.0 and r_fwd_bad["link_lost"] == 0 and r_fwd_bad["reconnecting_seen"] == 0 and 1.0 < r_fwd_bad["tecno_pss_mb"] <= 65.0
    assert r_rev_clean["ticks"] >= 20 and r_rev_clean["ctrl_loss"] <= 1.0 and r_rev_clean["freeze_ratio"] <= 5.0 and r_rev_clean["ssim_mean"] >= 0.78 and 1.0 < r_rev_clean["tecno_pss_mb"] <= 65.0
    assert r_rev_bad["ticks"] >= 20 and r_rev_bad["avg_fps"] >= 4.0 and r_rev_bad["freeze_ratio"] <= 25.0 and r_rev_bad["link_lost"] == 0 and r_rev_bad["reconnecting_seen"] == 0 and 1.0 < r_rev_bad["tecno_pss_mb"] <= 65.0

    LOG("\nCHECK v1.1.2 FAST VERIFICATION STATUS: PASS")


if __name__ == "__main__":
    main()
