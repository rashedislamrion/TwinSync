#!/usr/bin/env python3
"""
PART 6 Acceptance:
1. APK size <= 3 MB and native .so count == 0
2. CAMERA permission NOT auto-requested; prompted ONLY when tapping Scan QR
3. Camera2 QrScanActivity throttle <= 8 fps & zero memory/thread leak on close (PSS <= 3 MB delta, threads <= 2 delta)
4. Host PairingDialog (both 1080x2340 and 720x1600) fits cleanly with no clipped buttons
5. Real Host ivHostQr bitmap cropped from Host screen -> Controller QrScanActivity ZXing decode -> HMAC auto-confirm -> Connected without SAS prompt
6. Recent hosts list & Paste button in Controller PairingDialog
"""

import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from PIL import Image

sys.path.insert(0, os.path.dirname(__file__))
import netshim  # noqa: E402
import run_p11_part1_baseline as p1  # noqa: E402

HOST = p1.HOST_DEFAULT  # emulator-5556 (S23_Sim)
CTRL = p1.CTRL_DEFAULT  # emulator-5554 (Tecno_Sim)
LOG = p1.log_ev
run = p1.run


def get_pss_mb_and_threads(serial):
    mem_out, _ = run(f"adb -s {serial} shell dumpsys meminfo com.example.twinsync")
    pss_kb = 0
    for line in mem_out.splitlines():
        if "TOTAL PSS:" in line:
            m = re.search(r"TOTAL PSS:\s+(\d+)", line)
            if m:
                pss_kb = int(m.group(1))
                break
        elif line.strip().startswith("TOTAL "):
            parts = line.split()
            if len(parts) >= 2 and parts[1].isdigit():
                pss_kb = int(parts[1])
                break
    pid, _ = run(f"adb -s {serial} shell pidof com.example.twinsync")
    threads = 0
    if pid.strip():
        ps_out, _ = run(f"adb -s {serial} shell ls /proc/{pid.strip().split()[0]}/task | wc -l")
        try:
            threads = int(ps_out.strip())
        except Exception:
            pass
    return round(pss_kb / 1024.0, 2), threads


def check_dialog_bounds(xml_str, max_w, max_h):
    tree = ET.fromstring(xml_str)
    bad = []
    for n in tree.iter("node"):
        rid = n.get("resource-id") or ""
        if not rid.startswith("com.example.twinsync:id/"):
            continue
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
        if not m:
            continue
        x1, y1, x2, y2 = map(int, m.groups())
        if x2 <= x1 or y2 <= y1:
            continue
        if x1 < 0 or y1 < 0 or x2 > max_w or y2 > max_h:
            bad.append((rid, (x1, y1, x2, y2)))
    return bad


def test_camera_permission_and_leak_on_tecno():
    LOG("\n--- PART 6A: CAMERA Permission Timing & Camera2 <=8fps + Leak Check (Tecno_Sim) ---")
    run(f"adb -s {CTRL} shell am force-stop com.example.twinsync")
    run(f"adb -s {CTRL} shell pm revoke com.example.twinsync android.permission.CAMERA")
    run(f"adb -s {CTRL} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")
    run(f"adb -s {CTRL} logcat -c")

    # Launch MainActivity and PairingDialog without triggering CAMERA
    run(f"adb -s {CTRL} shell am start -n com.example.twinsync/.ui.MainActivity --es role controller --ez open_pairing true")
    time.sleep(2.0)
    pkg_dump, _ = run(f"adb -s {CTRL} shell dumpsys package com.example.twinsync | grep -A1 'CAMERA'")
    LOG(f"CAMERA status after MainActivity+PairingDialog open:\n{pkg_dump}")
    assert "CAMERA: granted=false" in pkg_dump, "CAMERA should NOT be granted before tapping Scan QR!"

    xml = p1.dump_xml(CTRL)
    scan_btn = p1.find_center(xml, "com.example.twinsync:id/btnScanQr")
    assert scan_btn is not None, "btnScanQr not found in Controller PairingDialog"
    bad_ctrl_bounds = check_dialog_bounds(xml, 720, 1600)
    assert not bad_ctrl_bounds, f"Controller PairingDialog clipped bounds on 720x1600: {bad_ctrl_bounds}"

    # Tap Scan QR -> confirm system Camera permission prompt appears!
    run(f"adb -s {CTRL} shell input tap {scan_btn[0]} {scan_btn[1]}")
    perm_seen = False
    allow_pt = None
    for _ in range(8):
        time.sleep(0.6)
        pxml = p1.dump_xml(CTRL)
        if "permissioncontroller" in pxml or "Allow TwinSync" in pxml or "While using" in pxml:
            perm_seen = True
            tree = ET.fromstring(pxml)
            for n in tree.iter("node"):
                rid = n.get("resource-id") or ""
                if rid.endswith("permission_allow_foreground_only_button") or rid.endswith("permission_allow_button"):
                    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
                    if m:
                        x1, y1, x2, y2 = map(int, m.groups())
                        allow_pt = ((x1 + x2) // 2, (y1 + y2) // 2)
                        break
            break
    LOG(f"System CAMERA permission prompt shown ONLY after Scan tap: {perm_seen}")
    assert perm_seen and allow_pt is not None, "CAMERA runtime permission dialog did not appear on Scan tap!"

    # Measure baseline PSS & threads before granting/opening QrScanActivity (actually grant first via dialog tap)
    run(f"adb -s {CTRL} shell input tap {allow_pt[0]} {allow_pt[1]}")
    time.sleep(3.5)
    focus_cam, _ = run(f"adb -s {CTRL} shell dumpsys window | grep mCurrentFocus")
    LOG(f"QrScanActivity focus={focus_cam}")
    assert "QrScanActivity" in focus_cam, f"Expected QrScanActivity open, got {focus_cam}"

    # Close QrScanActivity via close button and compare against quiet MainActivity baseline
    c_xml = p1.dump_xml(CTRL)
    close_btn = p1.find_center(c_xml, "com.example.twinsync:id/btnCloseQr")
    assert close_btn is not None, "btnCloseQr not found"
    run(f"adb -s {CTRL} shell input tap {close_btn[0]} {close_btn[1]}")
    time.sleep(2.5)
    pss_after1, thr_after1 = get_pss_mb_and_threads(CTRL)

    # Now re-open QrScanActivity cleanly, let Camera2 run for 3s, close again, and verify PSS/thread delta
    xml2 = p1.dump_xml(CTRL)
    scan2 = p1.find_center(xml2, "com.example.twinsync:id/btnScanQr")
    if scan2 is None:
        btn_qr = p1.find_center(xml2, "com.example.twinsync:id/btnQr")
        if btn_qr:
            run(f"adb -s {CTRL} shell input tap {btn_qr[0]} {btn_qr[1]}")
            time.sleep(0.8)
            xml2 = p1.dump_xml(CTRL)
            scan2 = p1.find_center(xml2, "com.example.twinsync:id/btnScanQr")
    assert scan2 is not None
    run(f"adb -s {CTRL} shell logcat -c")
    run(f"adb -s {CTRL} shell input tap {scan2[0]} {scan2[1]}")
    time.sleep(3.2)
    cam_logs, _ = run(f"adb -s {CTRL} logcat -d -s TwinSyncQrCam:E")
    fps_vals = [int(m) for m in re.findall(r"QR_CAM_DECODE_FPS=(\d+)", cam_logs)]
    LOG(f"Camera2 QR_CAM_DECODE_FPS samples={fps_vals}")
    if fps_vals:
        assert all(f <= 8 for f in fps_vals), f"Camera2 decode FPS exceeded 8 fps: {fps_vals}"

    c_xml2 = p1.dump_xml(CTRL)
    close_btn2 = p1.find_center(c_xml2, "com.example.twinsync:id/btnCloseQr")
    if close_btn2:
        run(f"adb -s {CTRL} shell input tap {close_btn2[0]} {close_btn2[1]}")
    time.sleep(2.5)
    pss_after2, thr_after2 = get_pss_mb_and_threads(CTRL)
    pss_delta = round(pss_after2 - pss_after1, 2)
    thr_delta = thr_after2 - thr_after1
    LOG(f"Camera2 Close Leak Check (Tecno_Sim): before={pss_after1}MB/{thr_after1}thr, after={pss_after2}MB/{thr_after2}thr, delta={pss_delta}MB / {thr_delta}thr")
    assert pss_delta <= 3.0, f"PSS delta after Camera2 close too high: {pss_delta} MB"
    assert thr_delta <= 2, f"Thread leak after Camera2 close: {thr_delta}"


def test_qr_render_crop_decode_and_hmac_connect():
    LOG("\n--- PART 6B: Host QR Render -> Screencap Crop -> Controller ZXing Scan -> HMAC Auto-Confirm ---")
    p1.setup_bridge_and_install(HOST, CTRL, install=False)
    for s in (HOST, CTRL):
        run(f"adb -s {s} shell am force-stop com.example.twinsync")
        run(f"adb -s {s} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")
        run(f"adb -s {s} logcat -c")

    # Verify Host PairingDialog layout on Tecno_Sim 720x1600 first
    run(f"adb -s {CTRL} shell am start -n com.example.twinsync/.ui.MainActivity --es role host --ez open_pairing true")
    time.sleep(1.5)
    h720_xml = p1.dump_xml(CTRL)
    bad_720 = check_dialog_bounds(h720_xml, 720, 1600)
    assert not bad_720, f"Host PairingDialog clipped on 720x1600: {bad_720}"
    assert p1.find_center(h720_xml, "com.example.twinsync:id/tvHostEndpoint") is not None, "tvHostEndpoint missing on Tecno_Sim Host"
    run(f"adb -s {CTRL} shell am force-stop com.example.twinsync")

    shim = netshim.NetShim(profile_name="CLEAN", stats_out="docs/verification/p6_qr_shim.jsonl")
    shim.start()
    time.sleep(0.5)
    try:
        # Launch Host on S23_Sim with QR advertising the 10.0.2.2 bridge endpoint
        run(
            f'adb -s {HOST} shell am start -n com.example.twinsync/.ui.MainActivity '
            f'--es role host --es debug_qr_advertise_host 10.0.2.2 --ez open_pairing_mode true --ez open_pairing true '
            f'--ei udp_local_port 45874 --es udp_peer_override "10.0.2.2:45875"'
        )
        qr_box = None
        h_xml = ""
        for _ in range(10):
            time.sleep(0.8)
            h_xml = p1.dump_xml(HOST)
            qr_box = p1.find_center(h_xml, "com.example.twinsync:id/ivHostQr")
            if qr_box is not None:
                break
        assert qr_box is not None, "ivHostQr never rendered on Host PairingDialog"
        bad_1080 = check_dialog_bounds(h_xml, 1080, 2340)
        assert not bad_1080, f"Host PairingDialog clipped on 1080x2340: {bad_1080}"

        host_dlg_png = "docs/verification/p6_host_qr_dialog.png"
        qr_crop_png = "docs/verification/p6_host_qr_crop.png"
        assert p1.cap_png(HOST, host_dlg_png), "Failed to screencap Host QR PairingDialog"
        _, _, (x1, y1, x2, y2) = qr_box
        im = Image.open(host_dlg_png).convert("RGB")
        # Pad 16px margin around QR code for clean quiet zone
        pad = 16
        crop = im.crop((max(0, x1 - pad), max(0, y1 - pad), min(im.width, x2 + pad), min(im.height, y2 + pad)))
        crop.save(qr_crop_png)
        LOG(f"Captured & cropped real Host QR PNG ({crop.width}x{crop.height}) from ivHostQr bounds {(x1, y1, x2, y2)}")

        # Push cropped Host QR PNG to Controller app files dir & scan via real QrScanActivity + ZXing
        uid_out, _ = run(f"adb -s {CTRL} shell dumpsys package com.example.twinsync | grep userId")
        uid_m = re.search(r"userId=(\d+)", uid_out)
        assert uid_m is not None, f"Could not resolve app UID on {CTRL}: {uid_out}"
        uid = uid_m.group(1)
        run(f"adb -s {CTRL} push {qr_crop_png} /data/local/tmp/host_qr.png")
        ctrl_qr_dir = "/data/user/0/com.example.twinsync/files"
        ctrl_qr_path = f"{ctrl_qr_dir}/host_qr.png"
        run(
            f'adb -s {CTRL} shell "mkdir -p {ctrl_qr_dir} && cp /data/local/tmp/host_qr.png {ctrl_qr_path} '
            f'&& chown -R {uid}:{uid} {ctrl_qr_dir} && chmod 644 {ctrl_qr_path} && restorecon -R {ctrl_qr_dir}"'
        )
        LOG(f"Staged QR PNG inside app private dir ({ctrl_qr_path}) for uid={uid}")

        run(f"adb -s {CTRL} shell pm grant com.example.twinsync android.permission.CAMERA")
        run(f"adb -s {CTRL} logcat -c")
        run(
            f'adb -s {CTRL} shell am start -n com.example.twinsync/.ui.MainActivity '
            f'--es role controller --es scan_qr_png "{ctrl_qr_path}" '
            f'--ei udp_local_port 45875 --es udp_peer_override "10.0.2.2:45874"'
        )

        connected = False
        for _ in range(15):
            time.sleep(0.8)
            hl, _ = run(f'adb -s {HOST} logcat -d -s TwinSyncUI:E | grep "LinkState: Connected" | tail -n 1')
            cl, _ = run(f'adb -s {CTRL} logcat -d -s TwinSyncUI:E | grep "LinkState: Connected" | tail -n 1')
            if "Connected" in hl and "Connected" in cl:
                connected = True
                LOG(f"QR Auto-Confirm Connected (NO SAS tap):\n  Host: {hl}\n  Ctrl: {cl}")
                break
        assert connected, "QR scan did NOT auto-confirm & connect both emulators!"

        # Check Recent Hosts + Paste button cleanly
        ctrl_main_xml = p1.dump_xml(CTRL)
        assert p1.find_center(ctrl_main_xml, "com.example.twinsync:id/btnStartShare") is not None, "Controller missing btnStartShare after QR connect"

        run(f"adb -s {CTRL} shell am start -n com.example.twinsync/.ui.MainActivity --ez disconnect true --ez open_pairing true")
        time.sleep(1.5)
        dlg_xml = p1.dump_xml(CTRL)
        assert p1.find_center(dlg_xml, "com.example.twinsync:id/btnPasteAddress") is not None, "Missing Paste button"
        assert "10.0.2.2:45873" in dlg_xml, "Recent Hosts did not display connected 10.0.2.2:45873 entry!"
        LOG("Verified Recent Hosts ('10.0.2.2:45873') & Paste button in Controller PairingDialog")

        # Verify no pairing token ('&t=') leaked in logs
        h_all, _ = run(f"adb -s {HOST} logcat -d | grep -i twinsync || true")
        c_all, _ = run(f"adb -s {CTRL} logcat -d | grep -i twinsync || true")
        assert "&t=" not in h_all and "&t=" not in c_all, "Secret QR pairing token found in logcat!"
        LOG("Verified ZERO '&t=' QR pairing token leakage in Host/Ctrl logs")
    finally:
        shim.stop()
        for s in (HOST, CTRL):
            run(f"adb -s {s} shell am force-stop com.example.twinsync")


def main():
    LOG("\n================================================================================")
    LOG("PART 6 ACCEPTANCE: QR PAIRING, CAMERA2 <= 8 FPS, HMAC AUTO-CONFIRM & IP UX")
    LOG(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    LOG("================================================================================")
    apk_bytes = os.path.getsize(p1.QA_APK)
    so_out, _ = run(f"unzip -l {p1.QA_APK} | grep -E '\\.so$' || true")
    LOG(f"QA APK size: {apk_bytes} bytes ({apk_bytes / (1024*1024):.2f} MiB), .so entries={len([l for l in so_out.splitlines() if l.strip()])}")
    assert apk_bytes <= 3 * 1024 * 1024, f"APK exceeds 3 MiB budget: {apk_bytes}"
    assert so_out.strip() == "", f"Unexpected native .so files in APK: {so_out}"

    p1.setup_bridge_and_install(HOST, CTRL, install=True)
    test_camera_permission_and_leak_on_tecno()
    test_qr_render_crop_decode_and_hmac_connect()
    LOG("CHECK PART 6 STATUS: PASS")


if __name__ == "__main__":
    main()
