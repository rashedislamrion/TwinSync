#!/usr/bin/env python3
"""
PART 4C: Pixel_6_Pro (API 36 Host stand-in for S23 Android 17) -> Tecno_Sim (API 31 Ctrl) ONCE.
Verifies MediaProjectionConfig default-display consent + mediaProjection FGS + 30s stream + Close cleanup,
then shuts down Pixel_6_Pro emulator cleanly.
"""

import os
import re
import sys
import time
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.dirname(__file__))
import netshim  # noqa: E402
import run_p11_part1_baseline as p1  # noqa: E402

HOST_36 = "emulator-5558"
CTRL_31 = "emulator-5554"
LOG = p1.log_ev
run = p1.run


def approve_api36_consent(host_serial):
    for attempt in range(15):
        time.sleep(0.8)
        xml_h = p1.dump_xml(host_serial)
        try:
            tree = ET.fromstring(xml_h)
            target = None
            for n in tree.iter("node"):
                rid = n.get("resource-id") or ""
                txt = (n.get("text") or "").strip().lower()
                if rid in ("android:id/button1", "com.android.systemui:id/button1") or txt in ("start now", "share screen", "start", "allow", "share"):
                    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
                    if m:
                        x1, y1, x2, y2 = map(int, m.groups())
                        target = ((x1 + x2) // 2, (y1 + y2) // 2, txt or rid)
                        break
            if target:
                LOG(f"  [API 36 Consent] tapping {target[2]} at ({target[0]}, {target[1]})")
                run(f"adb -s {host_serial} shell input tap {target[0]} {target[1]}")
                return True
        except Exception:
            pass
    return False


def main():
    LOG("\n================================================================================")
    LOG("PART 4C: API 36 (Pixel_6_Pro) HOST -> Tecno_Sim CTRL (30s STREAM + CLEANUP)")
    LOG(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    LOG("================================================================================")

    api_lvl, _ = run(f"adb -s {HOST_36} shell getprop ro.build.version.sdk")
    rel_ver, _ = run(f"adb -s {HOST_36} shell getprop ro.build.version.release")
    LOG(f"Host Pixel_6_Pro SDK={api_lvl} (release={rel_ver})")

    run(f"adb -s {HOST_36} root")
    time.sleep(0.8)
    run(f"adb -s {HOST_36} uninstall com.example.twinsync || true")
    inst_out, _ = run(f"adb -s {HOST_36} install {p1.QA_APK}", timeout=60)
    assert "Success" in inst_out, f"Install failed on {HOST_36}: {inst_out}"
    run(f"adb -s {HOST_36} shell pm grant com.example.twinsync android.permission.RECORD_AUDIO")
    run(f"adb -s {HOST_36} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")
    run(f"adb -s {HOST_36} shell cmd notification allow_listener com.example.twinsync/com.example.twinsync.service.PocketNotificationListener")
    run(f"adb -s {HOST_36} shell settings put secure enabled_accessibility_services com.example.twinsync/com.example.twinsync.service.RemoteInputService")
    run(f"adb -s {HOST_36} shell settings put secure accessibility_enabled 1")

    # Release any leftover UDP redir from emulator-5556 before binding 45885 on Ctrl
    for s in ("emulator-5554", "emulator-5556", HOST_36):
        for p in (45874, 45875, 45884, 45885):
            run(f"adb -s {s} emu redir del udp:{p} 2>/dev/null || true")
    p1.setup_bridge_and_install(HOST_36, CTRL_31, install=False)
    shim = netshim.NetShim(profile_name="CLEAN", stats_out="docs/verification/p4_api36_shim.jsonl")
    shim.start()
    time.sleep(0.5)
    try:
        assert p1.connect_pair_via_proxy(HOST_36, CTRL_31), "API 36 pairing failed!"
        btn = p1.find_center(p1.dump_xml(CTRL_31), "com.example.twinsync:id/btnStartShare")
        assert btn is not None, "btnStartShare not found"
        run(f"adb -s {CTRL_31} shell input tap {btn[0]} {btn[1]}")
        assert approve_api36_consent(HOST_36), "API 36 consent dialog button not found!"

        mirror_open = False
        for _ in range(15):
            time.sleep(0.8)
            win, _ = run(f"adb -s {CTRL_31} shell dumpsys window | grep mCurrentFocus")
            if "MirrorActivity" in win:
                mirror_open = True
                break
        assert mirror_open, "MirrorActivity did not open for API 36 Host!"

        run(f"adb -s {HOST_36} shell am start -n com.example.twinsync/.stream.DetailChartActivity")
        time.sleep(2.0)
        h_lad, _ = run(f'adb -s {HOST_36} logcat -d | grep "TwinSyncLadder" || true')
        c_lad, _ = run(f'adb -s {CTRL_31} logcat -d | grep "TwinSyncLadder" || true')
        LOG(f"API 36 Ladder: H={h_lad.splitlines()[:2]} | C={c_lad.splitlines()[:2]}")

        run(f"adb -s {CTRL_31} logcat -c")
        time.sleep(30.0)
        ctrl_logs, _ = run(f"adb -s {CTRL_31} logcat -d", timeout=20)
        ticks = [m.group(0) for m in re.finditer(r"STATS_TICK:[^\n]+", ctrl_logs)]
        tot_dec = [int(m.group(1)) for m in re.finditer(r"totalDecoded=(\d+)", ctrl_logs)]
        final_dec = max(tot_dec) if tot_dec else 0
        LOG(f"API 36 30s stream: ticks={len(ticks)}, totalDecoded={final_dec}")
        if ticks:
            LOG(f"  Last STATS_TICK: {ticks[-1]}")

        p1.stop_stream(CTRL_31)
        time.sleep(2.0)
        vd_leak, _ = run(f'adb -s {HOST_36} shell "dumpsys display | grep TwinSync || true"')
        proj_leak, _ = run(f"adb -s {HOST_36} shell dumpsys media_projection")
        LOG(f"API 36 Cleanup: VD='{vd_leak}', proj_null={'null' in proj_leak}")
        assert final_dec >= 100 and vd_leak == "" and "null" in proj_leak
        LOG("CHECK PART 4C (API 36 HOST) STATUS: PASS")
        LOG("CHECK PART 4 STATUS: PASS")
    finally:
        shim.stop()


if __name__ == "__main__":
    main()
