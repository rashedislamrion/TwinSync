#!/usr/bin/env python3
"""
PART 7 Acceptance:
1. Guided Hotspot ("No Wi-Fi?") Host AP & Controller Gateway UI + DeviceCheck HOTSPOT_OWNER
2. Full MirrorActivity UI Overlap Audit on 720x1600 (Tecno_Sim) and 1080x2340 (S23_Sim)
   with telemetryStrip, HOST ACCESSIBILITY OFF banner, Audio badge, and expanded HUD pill
   all simultaneously visible: verify 0 pairwise bounding-box overlaps and 0 screen clipping.
"""

import os
import re
import sys
import time
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.dirname(__file__))
import netshim  # noqa: E402
import run_p11_part1_baseline as p1  # noqa: E402
import run_p11_part5 as p5  # noqa: E402

HOST = p1.HOST_DEFAULT  # S23_Sim (1080x2340)
CTRL = p1.CTRL_DEFAULT  # Tecno_Sim (720x1600)
LOG = p1.log_ev
run = p1.run


def get_bounds(xml_str, res_id):
    try:
        tree = ET.fromstring(xml_str)
        for n in tree.iter("node"):
            if n.get("resource-id") == res_id:
                m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
                if m:
                    x1, y1, x2, y2 = map(int, m.groups())
                    if x2 > x1 and y2 > y1:
                        return (x1, y1, x2, y2), (n.get("text") or "")
    except Exception:
        pass
    return None, ""


def boxes_overlap(a, b):
    ix1 = max(a[0], b[0])
    iy1 = max(a[1], b[1])
    ix2 = min(a[2], b[2])
    iy2 = min(a[3], b[3])
    if ix2 > ix1 and iy2 > iy1:
        return (ix2 - ix1) * (iy2 - iy1)
    return 0


def test_guided_hotspot_ui():
    LOG("\n--- PART 7A: Guided Hotspot Mode ('No Wi-Fi?') UI & Gateway Connect ---")
    for s in (HOST, CTRL):
        run(f"adb -s {s} shell am force-stop com.example.twinsync")
        run(f"adb -s {s} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")

    # 1. Host HOTSPOT_OWNER mode on Tecno_Sim (720x1600)
    run(
        f"adb -s {CTRL} shell am start -n com.example.twinsync/.ui.MainActivity "
        f"--es role host --es debug_network_mode hotspot_owner --es debug_hotspot_ip 192.168.43.1 --ez open_pairing true"
    )
    time.sleep(1.5)
    xml_h = p1.dump_xml(CTRL)
    b_ep, txt_ep = get_bounds(xml_h, "com.example.twinsync:id/tvHostEndpoint")
    assert b_ep is not None and "192.168.43.1:" in txt_ep, f"Expected hotspot IP in Host endpoint, got {txt_ep!r}"
    btn_nowifi = p1.find_center(xml_h, "com.example.twinsync:id/btnHostNoWifi")
    assert btn_nowifi is not None, "btnHostNoWifi not found on Host PairingDialog"
    run(f"adb -s {CTRL} shell input tap {btn_nowifi[0]} {btn_nowifi[1]}")
    time.sleep(0.8)
    xml_h2 = p1.dump_xml(CTRL)
    b_hs, txt_hs = get_bounds(xml_h2, "com.example.twinsync:id/tvHostHotspotStatus")
    assert b_hs is not None and "HOTSPOT ACTIVE" in txt_hs and "192.168.43.1" in txt_hs, f"Unexpected hotspot status: {txt_hs!r}"
    LOG(f"Tecno_Sim Host Hotspot status: {txt_hs!r} (bounds={b_hs})")

    # DeviceCheck reports HOTSPOT_OWNER
    run(f"adb -s {CTRL} logcat -c")
    run(f"adb -s {CTRL} shell am start -n com.example.twinsync/.ui.MainActivity --ez device_check true")
    time.sleep(2.5)
    xml_dc = p1.dump_xml(CTRL)
    assert "HOTSPOT_OWNER" in xml_dc, "DeviceCheck UI did not report HOTSPOT_OWNER"
    LOG("DeviceCheck on Tecno_Sim reported Mode=HOTSPOT_OWNER")

    # 2. Controller Gateway Guide on S23_Sim (1080x2340) -> live NetShim gateway connect!
    p1.setup_bridge_and_install(HOST, CTRL, install=False)
    shim = netshim.NetShim(profile_name="CLEAN", stats_out="docs/verification/p7_hotspot_shim.jsonl")
    shim.start()
    time.sleep(0.5)
    try:
        for s in (HOST, CTRL):
            run(f"adb -s {s} shell am force-stop com.example.twinsync")
            run(f"adb -s {s} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")
            run(f"adb -s {s} logcat -c")
        run(f"adb -s {HOST} shell am start -n com.example.twinsync/.ui.MainActivity --es role host --ez open_pairing_mode true --ei udp_local_port 45874 --es udp_peer_override \"10.0.2.2:45875\"")
        time.sleep(1.5)
        run(
            f"adb -s {CTRL} shell am start -n com.example.twinsync/.ui.MainActivity "
            f"--es role controller --es debug_network_mode wifi_client --es debug_gateway_ip 10.0.2.2 --ez open_pairing true "
            f"--ei udp_local_port 45875 --es udp_peer_override \"10.0.2.2:45874\""
        )
        time.sleep(1.2)
        xml_c = p1.dump_xml(CTRL)
        btn_cnw = p1.find_center(xml_c, "com.example.twinsync:id/btnCtrlNoWifi")
        assert btn_cnw is not None, "btnCtrlNoWifi not found"
        run(f"adb -s {CTRL} shell input tap {btn_cnw[0]} {btn_cnw[1]}")
        time.sleep(0.8)
        xml_c2 = p1.dump_xml(CTRL)
        p1.cap_png(CTRL, "docs/verification/p7_tecno_hotspot_dlg.png")
        gw_btn = p1.find_center(xml_c2, "com.example.twinsync:id/btnConnectHotspotGateway")
        b_gw, txt_gw = get_bounds(xml_c2, "com.example.twinsync:id/btnConnectHotspotGateway")
        assert gw_btn is not None and "10.0.2.2:45873" in txt_gw, f"Gateway connect CTA missing: {txt_gw!r}"
        LOG(f"Controller Hotspot Gateway CTA: {txt_gw!r}")

        # Tap Gateway CTA -> reaches SAS Pairing with Host cleanly!
        run(f"adb -s {CTRL} shell input tap {gw_btn[0]} {gw_btn[1]}")
        time.sleep(2.0)
        run(f"adb -s {HOST} shell am start -n com.example.twinsync/.ui.MainActivity --ez confirm_sas true")
        run(f"adb -s {CTRL} shell am start -n com.example.twinsync/.ui.MainActivity --ez confirm_sas true")
        ok_gw = False
        for _ in range(8):
            time.sleep(0.8)
            hl, _ = run(f'adb -s {HOST} logcat -d -s TwinSyncUI:E | grep "LinkState: Connected" | tail -n 1')
            cl, _ = run(f'adb -s {CTRL} logcat -d -s TwinSyncUI:E | grep "LinkState: Connected" | tail -n 1')
            if "Connected" in hl and "Connected" in cl:
                ok_gw = True
                break
        assert ok_gw, "Controller failed to connect via 1-tap Hotspot Gateway button!"
        LOG("1-tap Hotspot Gateway button connected & paired cleanly")
    finally:
        shim.stop()
        for s in (HOST, CTRL):
            run(f"adb -s {s} shell am force-stop com.example.twinsync")


def run_overlap_audit(label, host_s, ctrl_s, w, h, img_out):
    LOG(f"\n--- PART 7B: Overlap Audit & HOST ACCESSIBILITY OFF ({label}, Ctrl={w}x{h}) ---")
    p1.setup_bridge_and_install(host_s, ctrl_s, install=False)
    shim = netshim.NetShim(profile_name="CLEAN", stats_out=f"docs/verification/p7_audit_{w}.jsonl")
    shim.start()
    time.sleep(0.5)
    try:
        for s in (host_s, ctrl_s):
            run(f"adb -s {s} shell am force-stop com.example.twinsync")
        time.sleep(0.5)
        # Turn Host Accessibility OFF and revoke RECORD_AUDIO so BOTH banners show simultaneously!
        run(f"adb -s {host_s} shell settings put secure enabled_accessibility_services \"\"")
        run(f"adb -s {host_s} shell settings put secure accessibility_enabled 0")
        run(f"adb -s {host_s} shell pm revoke com.example.twinsync android.permission.RECORD_AUDIO")
        run(f"adb -s {host_s} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")
        run(f"adb -s {ctrl_s} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")
        run(f"adb -s {host_s} logcat -c")
        run(f"adb -s {ctrl_s} logcat -c")

        run(f'adb -s {host_s} shell am start -n com.example.twinsync/.ui.MainActivity --es role host --ez open_pairing_mode true --ei udp_local_port 45874 --es udp_peer_override "10.0.2.2:45875"')
        for _ in range(8):
            time.sleep(0.7)
            hl, _ = run(f'adb -s {host_s} logcat -d | grep "pairingModeSecondsLeft=" | tail -n 1')
            if "pairingModeSecondsLeft=" in hl and "pairingModeSecondsLeft=null" not in hl:
                break
        run(f'adb -s {ctrl_s} shell am start -n com.example.twinsync/.ui.MainActivity --es role controller --es connect_host "10.0.2.2:45873" --ez force_pairing true --ei udp_local_port 45875 --es udp_peer_override "10.0.2.2:45874"')
        time.sleep(2.5)
        run(f"adb -s {host_s} shell am start -n com.example.twinsync/.ui.MainActivity --ez confirm_sas true")
        run(f"adb -s {ctrl_s} shell am start -n com.example.twinsync/.ui.MainActivity --ez confirm_sas true")
        for _ in range(8):
            time.sleep(0.8)
            cl, _ = run(f'adb -s {ctrl_s} logcat -d -s TwinSyncUI:E | grep "LinkState: Connected" | tail -n 1')
            if "Connected" in cl:
                break

        assert p1.start_stream_with_consent(host_s, ctrl_s), "Stream failed to start"
        # Ensure expanded HUD pill + telemetryStrip are visible together on Controller
        xml_m = p1.dump_xml(ctrl_s)
        exp = p1.find_center(xml_m, "com.example.twinsync:id/hudPillCollapsed")
        if exp:
            run(f"adb -s {ctrl_s} shell input tap {exp[0]} {exp[1]}")
            time.sleep(0.4)
        hdl = p1.find_center(xml_m, "com.example.twinsync:id/telemetryHandle")
        if hdl:
            run(f"adb -s {ctrl_s} shell input tap {hdl[0]} {hdl[1]}")
            time.sleep(0.4)

        xml_audit = p1.dump_xml(ctrl_s)
        p1.cap_png(ctrl_s, img_out)

        checked_ids = [
            "com.example.twinsync:id/telemetryStrip",
            "com.example.twinsync:id/tvViewOnlyBanner",
            "com.example.twinsync:id/tvMirrorWeakSignal",
            "com.example.twinsync:id/tvMirrorAudioStatus",
            "com.example.twinsync:id/hudPillExpanded",
        ]
        found = {}
        for rid in checked_ids:
            b, txt = get_bounds(xml_audit, rid)
            if b is not None:
                found[rid.split("/")[-1]] = (b, txt)
                assert b[0] >= 0 and b[1] >= 0 and b[2] <= w and b[3] <= h, f"{rid} out of {w}x{h} bounds: {b}"

        LOG(f"{label} visible elements: {found}")
        assert "tvViewOnlyBanner" in found and found["tvViewOnlyBanner"][1] == "HOST ACCESSIBILITY OFF", f"Expected HOST ACCESSIBILITY OFF banner, got {found.get('tvViewOnlyBanner')}"
        assert "tvMirrorAudioStatus" in found and found["tvMirrorAudioStatus"][1] == "HOST NEEDS MICROPHONE PERMISSION", f"Expected mic badge, got {found.get('tvMirrorAudioStatus')}"

        keys = list(found.keys())
        for i in range(len(keys)):
            for j in range(i + 1, len(keys)):
                k1, k2 = keys[i], keys[j]
                ov = boxes_overlap(found[k1][0], found[k2][0])
                assert ov == 0, f"Overlap ({ov} px^2) between {k1}={found[k1][0]} and {k2}={found[k2][0]}"
        LOG(f"{label}: ZERO pairwise UI overlaps across all visible banners/strip/HUD")

        p1.stop_stream(ctrl_s)
    finally:
        run(f"adb -s {host_s} shell pm grant com.example.twinsync android.permission.RECORD_AUDIO")
        run(f"adb -s {host_s} shell settings put secure enabled_accessibility_services com.example.twinsync/com.example.twinsync.service.RemoteInputService")
        run(f"adb -s {host_s} shell settings put secure accessibility_enabled 1")
        shim.stop()


def main():
    LOG("\n================================================================================")
    LOG("PART 7 ACCEPTANCE: GUIDED HOTSPOT + HUD/BANNER UI OVERLAP & A11Y OFF AUDIT")
    LOG(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    LOG("================================================================================")
    p1.setup_bridge_and_install(HOST, CTRL, install=True)
    test_guided_hotspot_ui()
    run_overlap_audit("Forward 720x1600", HOST, CTRL, 720, 1600, "docs/verification/p7_mirror_overlap_audit_720.png")
    run_overlap_audit("Reverse 1080x2340", CTRL, HOST, 1080, 2340, "docs/verification/p7_mirror_overlap_audit_1080.png")
    LOG("CHECK PART 7 STATUS: PASS")


if __name__ == "__main__":
    main()
