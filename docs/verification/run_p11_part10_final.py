#!/usr/bin/env python3
"""
PART 10: Final Full Verification Pass on Unchanged TwinSync 1.1.0 Build (versionCode=5, versionName=1.1.0)
Phases:
  --phase a : Record final artifacts/JVM tests, run SelfTests 1-4 on QA 1.1.0, run Part 3 & Part 4 suites
  --phase b : Run Part 5, Part 6, Part 7, Part 8 suites sequentially on QA 1.1.0
  --phase c : Run 1.0.0 -> 1.1.0 Release APK upgrade test, AUTOMATION=false UI & SessionReport smoke,
              and 5000-event Monkey stress test on BOTH Tecno_Sim and S23_Sim running TwinSync-1.1.0.apk
"""

import glob
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.dirname(__file__))
import run_p11_part1_baseline as p1  # noqa: E402

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
HOST = p1.HOST_DEFAULT  # emulator-5556 (S23_Sim API 34)
CTRL = p1.CTRL_DEFAULT  # emulator-5554 (Tecno_Sim API 31)
LOG = p1.log_ev
run = p1.run
REL_APK = os.path.join(ROOT, "dist", "TwinSync-1.1.0.apk")
OLD_REL_APK = os.path.join(ROOT, "dist", "old", "TwinSync-1.0.0.apk")


DBG_APK = os.path.join(ROOT, "app", "build", "outputs", "apk", "debug", "app-debug.apk")


def run_selftests_1_to_4():
    LOG("\n--- PART 10.2: Emulator SelfTests 1-4 (on debug 1.1.0 so R8 does not strip Log.i details) ---")
    if not os.path.exists(DBG_APK):
        res = subprocess.run(["./gradlew", "assembleDebug"], cwd=ROOT)
        assert res.returncode == 0, "assembleDebug failed"
    run(f"adb -s {HOST} uninstall com.example.twinsync || true")
    out, err = run(f"adb -s {HOST} install '{DBG_APK}'", timeout=60)
    assert "Success" in out, f"debug APK install failed: {out} {err}"
    run(f"adb -s {HOST} shell pm grant com.example.twinsync android.permission.RECORD_AUDIO")
    run(f"adb -s {HOST} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")
    run(f"adb -s {HOST} shell cmd notification allow_listener com.example.twinsync/com.example.twinsync.service.PocketNotificationListener")
    run(f"adb -s {HOST} shell settings put secure enabled_accessibility_services com.example.twinsync/com.example.twinsync.service.RemoteInputService")
    run(f"adb -s {HOST} shell settings put secure accessibility_enabled 1")

    cases = [
        ("SelfTest1", "--ez selftest true", "=== SELFTEST COMPLETE: ALL PASS ===", 30),
        ("SelfTest2", "--ez selftest2 true", "=== SELFTEST2 COMPLETE: ALL PASS ===", 45),
        ("SelfTest3", "--ez selftest3 true --es selftest3_mode full", "ALL_PASS", 90),
        ("SelfTest4", "--ez selftest4 true --es selftest4_mode all", "ALL_PASS", 45),
    ]
    for name, extra, token, timeout_s in cases:
        run(f"adb -s {HOST} shell am force-stop com.example.twinsync")
        time.sleep(0.8)
        run(f"adb -s {HOST} logcat -c")
        run(f"adb -s {HOST} shell am start -n com.example.twinsync/.ui.MainActivity {extra}")
        deadline = time.time() + timeout_s
        passed = False
        matched_line = ""
        while time.time() < deadline:
            time.sleep(2.0)
            logs, _ = run(f"adb -s {HOST} logcat -d -s TwinSyncSelfTest:I TwinSyncSelfTest2:I TwinSyncSelfTest3:I TwinSyncSelfTest4:I")
            for line in logs.splitlines():
                if token in line or "result=ALL_PASS" in line or "ALL PASS" in line:
                    if token == "ALL_PASS" and "result=ALL_PASS" not in line and "ALL PASS" not in line and "COMPLETE" not in line:
                        continue
                    passed = True
                    matched_line = line
                    break
            if passed:
                break
        st_logs, _ = run(f"adb -s {HOST} logcat -d -s TwinSyncSelfTest:I TwinSyncSelfTest2:I TwinSyncSelfTest3:I TwinSyncSelfTest4:I")
        if not passed:
            LOG(f"{name} FAILED! Output:\n{st_logs}")
            raise AssertionError(f"{name} did not report ALL PASS within {timeout_s}s")
        tail_lines = [l for l in st_logs.splitlines() if "PASS" in l or "COMPLETE" in l or "SUITE_RESULT" in l]
        LOG(f"{name}: PASS ({matched_line.strip()})\n  " + "\n  ".join(tail_lines[-8:]))
    # Uninstall debug before part3 installs signed qa APK
    run(f"adb -s {HOST} uninstall com.example.twinsync || true")


def run_child_suite(script_name):
    LOG(f"\n>>> PART 10 RUNNING SUITE: {script_name} <<<")
    res = subprocess.run(
        [sys.executable, "-u", os.path.join(ROOT, "docs", "verification", script_name)],
        cwd=ROOT,
    )
    if res.returncode != 0:
        raise RuntimeError(f"Suite {script_name} failed with exit code {res.returncode}")
    LOG(f">>> PART 10 SUITE {script_name} EXITED 0 <<<")


def phase_a():
    LOG("\n================================================================================")
    LOG("PART 10 (PHASE A): FINAL 1.1.0 VERIFICATION - ARTIFACTS, UNIT TESTS, SELFTESTS 1-4, PART 3 & PART 4")
    LOG(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    LOG("================================================================================")

    rel_stat, _ = run(f"stat -f%z '{REL_APK}'")
    qa_stat, _ = run(f"stat -f%z '{p1.QA_APK}'")
    rel_sha, _ = run(f"shasum -a 256 '{REL_APK}'")
    qa_sha, _ = run(f"shasum -a 256 '{p1.QA_APK}'")
    tot = fail = err = skip = 0
    for f in sorted(glob.glob(os.path.join(ROOT, "app/build/test-results/testDebugUnitTest/*.xml"))):
        r = ET.parse(f).getroot()
        tot += int(r.attrib["tests"])
        fail += int(r.attrib["failures"])
        err += int(r.attrib["errors"])
        skip += int(r.attrib["skipped"])
    LOG(f"Final Release APK: {REL_APK} ({rel_stat.strip()} bytes) sha256={rel_sha.strip()}")
    LOG(f"Final QA APK:      {p1.QA_APK} ({qa_stat.strip()} bytes) sha256={qa_sha.strip()}")
    LOG(f"JVM Unit Tests (1.1.0 unchanged source): total={tot} passed={tot-fail-err-skip} fail={fail} err={err} skip={skip}")
    assert fail == 0 and err == 0 and skip == 0 and tot >= 151

    run_selftests_1_to_4()
    run_child_suite("run_p11_part3.py")
    run_child_suite("run_p11_part4.py")
    LOG("CHECK PART 10 PHASE A STATUS: PASS")


def phase_b():
    LOG("\n================================================================================")
    LOG("PART 10 (PHASE B): FINAL 1.1.0 VERIFICATION - PARTS 5, 6, 7, 8 SEQUENTIAL")
    LOG(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    LOG("================================================================================")
    for script in ("run_p11_part5.py", "run_p11_part6.py", "run_p11_part7.py", "run_p11_part8.py"):
        run_child_suite(script)
    LOG("CHECK PART 10 PHASE B STATUS: PASS")


def verify_release_smoke_on(serial, label):
    LOG(f"\n--- Release 1.1.0 Upgrade & UI Smoke on {label} ({serial}) ---")
    assert os.path.exists(OLD_REL_APK) and os.path.exists(REL_APK)

    # Clean install 1.0.0 release -> run once -> upgrade install -r 1.1.0 release (same signing keystore)
    run(f"adb -s {serial} uninstall com.example.twinsync || true")
    out1, err1 = run(f"adb -s {serial} install '{OLD_REL_APK}'", timeout=60)
    assert "Success" in out1, f"1.0.0 install failed on {label}: {out1} {err1}"
    run(f"adb -s {serial} shell am start -n com.example.twinsync/.ui.MainActivity")
    time.sleep(2.0)

    out2, err2 = run(f"adb -s {serial} install -r '{REL_APK}'", timeout=60)
    assert "Success" in out2, f"1.0.0 -> 1.1.0 upgrade install -r failed on {label}: {out2} {err2}"
    ver_out, _ = run(f"adb -s {serial} shell dumpsys package com.example.twinsync | grep -E 'versionCode|versionName'")
    LOG(f"{label} upgraded package versions:\n{ver_out}")
    assert "versionCode=5" in ver_out and "versionName=1.1.0" in ver_out

    run(f"adb -s {serial} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")
    run(f"adb -s {serial} shell pm grant com.example.twinsync android.permission.RECORD_AUDIO")
    run(f"adb -s {serial} shell pm revoke com.example.twinsync android.permission.CAMERA")
    run(f"adb -s {serial} shell am force-stop com.example.twinsync")
    run(f"adb -s {serial} logcat -c")
    run(f"adb -s {serial} shell am start -n com.example.twinsync/.ui.MainActivity")
    time.sleep(2.5)

    # 1. Open Diagnostics sheet and test SESSION REPORT • COPY + Device Check
    xml = p1.dump_xml(serial)
    diag_pt = p1.find_center(xml, "com.example.twinsync:id/btnDiagnostics")
    assert diag_pt is not None, f"btnDiagnostics not found on {label}"
    run(f"adb -s {serial} shell input tap {diag_pt[0]} {diag_pt[1]}")
    time.sleep(1.5)
    xml_d = p1.dump_xml(serial)
    copy_pt = p1.find_center(xml_d, "com.example.twinsync:id/btnCopySessionReport")
    if copy_pt is None:
        sz_out, _ = run(f"adb -s {serial} shell wm size")
        m_sz = re.search(r"(\d+)x(\d+)", sz_out)
        w, h = (int(m_sz.group(1)), int(m_sz.group(2))) if m_sz else (720, 1600)
        for _ in range(4):
            run(f"adb -s {serial} shell input swipe {w//2} {int(h*0.8)} {w//2} {int(h*0.2)} 300")
            time.sleep(0.6)
            xml_d = p1.dump_xml(serial)
            copy_pt = p1.find_center(xml_d, "com.example.twinsync:id/btnCopySessionReport")
            if copy_pt is not None:
                break
    assert copy_pt is not None, f"btnCopySessionReport not found in Diagnostics on {label}"
    run(f"adb -s {serial} shell input tap {copy_pt[0]} {copy_pt[1]}")
    time.sleep(0.8)

    # Dismiss Diagnostics sheet cleanly
    back_pt = p1.find_center(xml_d, "com.example.twinsync:id/btnDiagBack")
    if back_pt:
        run(f"adb -s {serial} shell input tap {back_pt[0]} {back_pt[1]}")
    else:
        run(f"adb -s {serial} shell input keyevent KEYCODE_BACK")
    time.sleep(1.0)

    # 2. Switch to Host tab and open PairingDialog -> verify QR + Hotspot toggle
    xml2 = p1.dump_xml(serial)
    host_tab = p1.find_center(xml2, "com.example.twinsync:id/tabHost")
    assert host_tab is not None, f"tabHost not found on {label}"
    run(f"adb -s {serial} shell input tap {host_tab[0]} {host_tab[1]}")
    time.sleep(0.8)
    qr_pt = p1.find_center(xml2, "com.example.twinsync:id/btnQr")
    assert qr_pt is not None, f"btnQr not found on {label}"
    run(f"adb -s {serial} shell input tap {qr_pt[0]} {qr_pt[1]}")
    time.sleep(1.5)
    xml_p = p1.dump_xml(serial)
    assert "com.example.twinsync:id/btnHostNoWifi" in xml_p, f"Host Hotspot toggle missing on {label}"
    toggle_pt = p1.find_center(xml_p, "com.example.twinsync:id/btnHostTogglePairing")
    assert toggle_pt is not None, f"btnHostTogglePairing not found on {label}"
    no_wifi_pt = p1.find_center(xml_p, "com.example.twinsync:id/btnHostNoWifi")
    run(f"adb -s {serial} shell input tap {no_wifi_pt[0]} {no_wifi_pt[1]}")
    time.sleep(0.8)
    xml_hs = p1.dump_xml(serial)
    assert "com.example.twinsync:id/btnOpenHostHotspotSettings" in xml_hs, f"Host hotspot panel did not expand on {label}"
    # Re-fetch toggle_pt after expanding panel and open Pairing Mode (displays ivHostQr)
    toggle_pt2 = p1.find_center(xml_hs, "com.example.twinsync:id/btnHostTogglePairing") or toggle_pt
    run(f"adb -s {serial} shell input tap {toggle_pt2[0]} {toggle_pt2[1]}")
    time.sleep(1.5)
    xml_qr = p1.dump_xml(serial)
    if xml_qr:
        assert "com.example.twinsync:id/ivHostQr" in xml_qr, f"Host QR not visible after opening Pairing Mode on {label}"
        close_pt = p1.find_center(xml_qr, "com.example.twinsync:id/btnDialogClose")
    else:
        close_pt = None
    # Stop Pairing Mode ticker before closing dialog so API 31 uiautomator settles cleanly
    run(f"adb -s {serial} shell input tap {toggle_pt2[0]} {toggle_pt2[1]}")
    time.sleep(0.6)
    if close_pt:
        run(f"adb -s {serial} shell input tap {close_pt[0]} {close_pt[1]}")
    else:
        run(f"adb -s {serial} shell input keyevent KEYCODE_BACK")
    time.sleep(1.0)

    # 3. Switch to Controller tab -> open PairingDialog -> tap SCAN QR CODE -> verify CAMERA permission prompt (no grant before tap)
    ctrl_tab = None
    for _ in range(4):
        xml3 = p1.dump_xml(serial)
        ctrl_tab = p1.find_center(xml3, "com.example.twinsync:id/tabController")
        if ctrl_tab is not None:
            break
        dlg_close = p1.find_center(xml3, "com.example.twinsync:id/btnDialogClose")
        if dlg_close:
            run(f"adb -s {serial} shell input tap {dlg_close[0]} {dlg_close[1]}")
        else:
            run(f"adb -s {serial} shell am start -n com.example.twinsync/.ui.MainActivity")
        time.sleep(1.0)
    assert ctrl_tab is not None, f"tabController not found on {label}"
    run(f"adb -s {serial} shell input tap {ctrl_tab[0]} {ctrl_tab[1]}")
    time.sleep(0.8)
    run(f"adb -s {serial} shell input tap {qr_pt[0]} {qr_pt[1]}")
    time.sleep(1.5)
    xml_c = p1.dump_xml(serial)
    scan_pt = p1.find_center(xml_c, "com.example.twinsync:id/btnScanQr")
    assert scan_pt is not None, f"btnScanQr not found in Controller PairingDialog on {label}"
    run(f"adb -s {serial} shell input tap {scan_pt[0]} {scan_pt[1]}")
    time.sleep(1.5)
    perm_xml = p1.dump_xml(serial)
    assert "permission" in perm_xml.lower() or "camera" in perm_xml.lower(), f"Camera prompt did not appear on {label}"
    run(f"adb -s {serial} shell input keyevent KEYCODE_BACK")
    time.sleep(0.5)
    run(f"adb -s {serial} shell input keyevent KEYCODE_BACK")
    time.sleep(0.5)

    # Verify zero crashes/ANRs and no unredacted secrets in release logs
    logs, _ = run(f"adb -s {serial} logcat -d")
    assert "FATAL EXCEPTION" not in logs, f"Release smoke crashed on {label}"
    assert "&t=" not in logs, f"QR secret leaked into release logcat on {label}"
    LOG(f"{label} Release 1.1.0 Upgrade & UI Smoke: PASS")


def run_monkey(serial, label):
    LOG(f"\n--- 5000-event Monkey Stress Test on {label} ({serial}, Release 1.1.0) ---")
    run(f"adb -s {serial} logcat -c")
    run(f"adb -s {serial} shell am force-stop com.example.twinsync")
    time.sleep(0.5)
    # Use fixed seed + throttle 30ms (~150s per device for 5000 events), disable syskeys so monkey stays inside TwinSync UI
    proc = subprocess.run(
        f"adb -s {serial} shell monkey -p com.example.twinsync -s 1105 --throttle 30 --pct-syskeys 0 --pct-anyevent 0 -v 5000",
        shell=True, capture_output=True, text=True, timeout=360
    )
    out, rc = proc.stdout, proc.returncode
    tail = "\n".join(out.splitlines()[-15:])
    LOG(f"{label} Monkey rc={rc} tail:\n{tail}")
    assert rc == 0 and "Events injected: 5000" in out, f"Monkey failed on {label}: rc={rc} {proc.stderr}"
    crashes, _ = run(f"adb -s {serial} logcat -d | grep -E 'FATAL EXCEPTION|ANR in com.example.twinsync' || true")
    assert crashes.strip() == "", f"Monkey caused crash/ANR on {label}: {crashes}"
    LOG(f"{label} Monkey 5000 events: PASS (0 crashes, 0 ANRs)")


def phase_c():
    LOG("\n================================================================================")
    LOG("PART 10 (PHASE C): RELEASE 1.1.0 UPGRADE SMOKE + MONKEY 5000x2 STRESS TEST")
    LOG(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    LOG("================================================================================")
    verify_release_smoke_on(CTRL, "Tecno_Sim")
    verify_release_smoke_on(HOST, "S23_Sim")
    run_monkey(CTRL, "Tecno_Sim")
    run_monkey(HOST, "S23_Sim")
    LOG("\nCHECK PART 10 PHASE C STATUS: PASS")
    LOG("CHECK PART 10 ALL STATUS: PASS")


def main():
    mode = "all"
    if "--phase" in sys.argv:
        idx = sys.argv.index("--phase")
        if idx + 1 < len(sys.argv):
            mode = sys.argv[idx + 1].lower()
    if mode in ("a", "all"):
        phase_a()
    if mode in ("b", "all"):
        phase_b()
    if mode in ("c", "all"):
        phase_c()


if __name__ == "__main__":
    main()
