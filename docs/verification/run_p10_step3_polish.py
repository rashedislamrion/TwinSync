import os
import re
import time
import xml.etree.ElementTree as ET
import run_p10_step2 as s2

POLISH_DIR = os.path.join(os.path.dirname(__file__), "polish")


def cap(serial, name):
    os.makedirs(POLISH_DIR, exist_ok=True)
    path = os.path.join(POLISH_DIR, f"{name}.png")
    s2.run(f"adb -s {serial} exec-out screencap -p > {path}")
    return path


def set_regime(serial, font_scale="1.0", night="no", density=None):
    s2.run(f"adb -s {serial} shell settings put system font_scale {font_scale}")
    s2.run(f"adb -s {serial} shell cmd uimode night {night}")
    if density is None:
        s2.run(f"adb -s {serial} shell wm density reset")
    else:
        s2.run(f"adb -s {serial} shell wm density {density}")
    time.sleep(1.0)


def check_clipped_nodes(serial, tag):
    xml = s2.dump_xml(serial)
    issues = []
    if not xml.strip().startswith("<"):
        return [f"{tag}: empty/invalid xml"]
    try:
        tree = ET.fromstring(xml)
    except Exception as e:
        return [f"{tag}: parse error {e}"]
    w_out, _ = s2.run(f"adb -s {serial} shell wm size")
    m = re.search(r"(\d+)x(\d+)", w_out)
    sw, sh = (int(m.group(1)), int(m.group(2))) if m else (1080, 2340)
    for n in tree.iter("node"):
        if n.get("package") != "com.example.twinsync":
            continue
        txt = (n.get("text") or "").strip()
        rid = (n.get("resource-id") or "").split("/")[-1]
        bm = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
        if not bm:
            continue
        x1, y1, x2, y2 = map(int, bm.groups())
        vw, vh = x2 - x1, y2 - y1
        if txt and (vw <= 4 or vh <= 4):
            issues.append(f"{tag} zero/tiny bounds for {rid or txt!r}: [{x1},{y1}][{x2},{y2}]")
        if txt and (x2 > sw + 2 or x1 < -2):
            issues.append(f"{tag} horizontal offscreen for {rid or txt!r}: [{x1},{y1}][{x2},{y2}] screenW={sw}")
    return issues


def open_all_apps_and_capture(serial, name):
    s2.run(f"adb -s {serial} shell input keyevent KEYCODE_HOME")
    time.sleep(1.0)
    w_out, _ = s2.run(f"adb -s {serial} shell wm size")
    m = re.search(r"(\d+)x(\d+)", w_out)
    w, h = (int(m.group(1)), int(m.group(2))) if m else (1080, 2340)
    s2.run(f"adb -s {serial} shell input swipe {w // 2} {int(h * 0.78)} {w // 2} {int(h * 0.25)} 250")
    time.sleep(1.2)
    xml = s2.dump_xml(serial)
    found = "TwinSync" in xml
    if not found:
        # Scroll drawer down once in case TwinSync is further down
        s2.run(f"adb -s {serial} shell input swipe {w // 2} {int(h * 0.75)} {w // 2} {int(h * 0.25)} 300")
        time.sleep(1.0)
        xml = s2.dump_xml(serial)
        found = "TwinSync" in xml
    cap(serial, name)
    s2.run(f"adb -s {serial} shell input keyevent KEYCODE_HOME")
    time.sleep(0.8)
    return found


def capture_ui_set(serial, prefix, include_secondary_dialogs=True):
    all_issues = []
    s2.run(f"adb -s {serial} shell am start -n com.example.twinsync/.ui.MainActivity")
    time.sleep(1.5)
    cap(serial, f"{prefix}_dashboard")
    all_issues += check_clipped_nodes(serial, f"{prefix}_dashboard")

    if include_secondary_dialogs:
        # Diagnostics sheet
        diag = s2.get_ui_center(serial, "com.example.twinsync:id/btnDiagnostics")
        if diag:
            s2.run(f"adb -s {serial} shell input tap {diag[0]} {diag[1]}")
            time.sleep(1.0)
            cap(serial, f"{prefix}_diagnostics")
            all_issues += check_clipped_nodes(serial, f"{prefix}_diagnostics")

            # Scroll Diagnostics down to Device Check & capture Device Check dialog
            dc = s2.get_ui_center(serial, "com.example.twinsync:id/btnRunDeviceCheck")
            if dc is None:
                for _ in range(4):
                    s2.run(f"adb -s {serial} shell input swipe 360 1100 360 300 300")
                    time.sleep(0.5)
                    dc = s2.get_ui_center(serial, "com.example.twinsync:id/btnRunDeviceCheck")
                    if dc is not None:
                        break
            if dc:
                s2.run(f"adb -s {serial} shell input tap {dc[0]} {dc[1]}")
                time.sleep(5.5)
                cap(serial, f"{prefix}_device_check")
                all_issues += check_clipped_nodes(serial, f"{prefix}_device_check")
                s2.run(f"adb -s {serial} shell input keyevent KEYCODE_BACK")
                time.sleep(0.8)

            back_d = s2.get_ui_center(serial, "com.example.twinsync:id/btnDiagBack")
            if back_d:
                s2.run(f"adb -s {serial} shell input tap {back_d[0]} {back_d[1]}")
                time.sleep(0.8)
            else:
                s2.run(f"adb -s {serial} shell input keyevent KEYCODE_BACK")
                time.sleep(0.8)

        # Pairing dialog
        qr = s2.get_ui_center(serial, "com.example.twinsync:id/btnQr")
        if qr:
            s2.run(f"adb -s {serial} shell input tap {qr[0]} {qr[1]}")
            time.sleep(1.0)
            cap(serial, f"{prefix}_pairing_dialog")
            all_issues += check_clipped_nodes(serial, f"{prefix}_pairing_dialog")
            s2.run(f"adb -s {serial} shell input keyevent KEYCODE_BACK")
            time.sleep(0.8)

    return all_issues


def main():
    s2.log_evidence("\n================================================================================")
    s2.log_evidence("STEP 3 (P1-P5): VISUAL & POLISH CAPTURE + OVERFLOW AUDIT")
    s2.log_evidence(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    s2.log_evidence("================================================================================")
    os.makedirs(POLISH_DIR, exist_ok=True)
    issues = []

    try:
        # Reset both first
        set_regime("emulator-5554", "1.0", "no", None)
        set_regime("emulator-5556", "1.0", "no", None)

        # Install Release APK & pair via UI so SAS + Mirror HUD + Info + Type are captured on 1.0.0 Release!
        s2.run("adb -s emulator-5556 uninstall com.example.twinsync")
        s2.run("adb -s emulator-5554 uninstall com.example.twinsync")
        s2.run(f"adb -s emulator-5556 install {s2.RELEASE_APK}")
        s2.run(f"adb -s emulator-5554 install {s2.RELEASE_APK}")

        # Before pairing: capture launcher icon (light + dark) on S23_Sim & Tecno_Sim
        found_c = open_all_apps_and_capture("emulator-5554", "tecno_launcher_light")
        found_h = open_all_apps_and_capture("emulator-5556", "s23_launcher_light")
        set_regime("emulator-5556", "1.0", "yes", None)
        open_all_apps_and_capture("emulator-5556", "s23_launcher_dark")
        set_regime("emulator-5556", "1.0", "no", None)
        s2.log_evidence(f"Launcher icon visible in All Apps: Tecno_Sim={found_c}, S23_Sim={found_h}")

        # Now pair cleanly via UI AND capture Pairing + SAS dialog BEFORE tapping MATCH
        s2.run("adb -s emulator-5556 root")
        s2.run("adb -s emulator-5554 root")
        time.sleep(1.0)
        s2.run("adb -s emulator-5556 forward tcp:45873 tcp:45873")
        s2.grant_standard_perms(True)
        s2.run("adb -s emulator-5556 shell am start -n com.example.twinsync/.ui.MainActivity")
        s2.run("adb -s emulator-5554 shell am start -n com.example.twinsync/.ui.MainActivity")
        time.sleep(2.0)

        for s in ["emulator-5556", "emulator-5554"]:
            xml = s2.dump_xml(s)
            n = s2.find_node(xml, lambda x: (x.get("text") or "") in ("Allow", "OK") and x.get("clickable") == "true")
            if n is not None:
                pt = s2.get_center(n)
                if pt:
                    s2.run(f"adb -s {s} shell input tap {pt[0]} {pt[1]}")
                    time.sleep(0.8)

        tab_h = s2.get_ui_center("emulator-5556", "com.example.twinsync:id/tabHost")
        s2.run(f"adb -s emulator-5556 shell input tap {tab_h[0]} {tab_h[1]}")
        time.sleep(0.8)
        qr_h = s2.get_ui_center("emulator-5556", "com.example.twinsync:id/btnQr")
        s2.run(f"adb -s emulator-5556 shell input tap {qr_h[0]} {qr_h[1]}")
        time.sleep(1.0)
        tog_h = s2.get_ui_center("emulator-5556", "com.example.twinsync:id/btnHostTogglePairing")
        if tog_h and "Open Pairing Mode" in s2.get_ui_text("emulator-5556", "com.example.twinsync:id/btnHostTogglePairing"):
            s2.run(f"adb -s emulator-5556 shell input tap {tog_h[0]} {tog_h[1]}")
            time.sleep(0.8)
        cap("emulator-5556", "s23_host_pairing_default")

        qr_c = s2.get_ui_center("emulator-5554", "com.example.twinsync:id/btnQr")
        s2.run(f"adb -s emulator-5554 shell input tap {qr_c[0]} {qr_c[1]}")
        time.sleep(0.8)
        et = s2.get_ui_center("emulator-5554", "com.example.twinsync:id/etManualAddress")
        s2.run(f"adb -s emulator-5554 shell input tap {et[0]} {et[1]}")
        s2.run('adb -s emulator-5554 shell input text "10.0.2.2:45873"')
        time.sleep(0.4)
        fp = s2.get_ui_center("emulator-5554", "com.example.twinsync:id/btnManualForcePair") or s2.get_ui_center("emulator-5554", "com.example.twinsync:id/btnManualConnect")
        s2.run(f"adb -s emulator-5554 shell input tap {fp[0]} {fp[1]}")
        time.sleep(2.0)
        cap("emulator-5554", "tecno_sas_default")
        cap("emulator-5556", "s23_sas_default")
        issues += check_clipped_nodes("emulator-5554", "tecno_sas_default")
        issues += check_clipped_nodes("emulator-5556", "s23_sas_default")

        mh = s2.get_ui_center("emulator-5556", "com.example.twinsync:id/btnSasMatch")
        mc = s2.get_ui_center("emulator-5554", "com.example.twinsync:id/btnSasMatch")
        s2.run(f"adb -s emulator-5556 shell input tap {mh[0]} {mh[1]}")
        s2.run(f"adb -s emulator-5554 shell input tap {mc[0]} {mc[1]}")
        time.sleep(2.0)

        # Linked Default captures (Dashboard, Diagnostics, Device Check, Pairing) on BOTH emulators
        issues += capture_ui_set("emulator-5554", "tecno_default", True)
        issues += capture_ui_set("emulator-5556", "s23_default", True)

        # Mirror HUD + Info sheet + Type dialog on live connected QA stream (identical XML/theme/resources)
        s2.run("adb -s emulator-5556 uninstall com.example.twinsync")
        s2.run("adb -s emulator-5554 uninstall com.example.twinsync")
        s2.run(f"adb -s emulator-5556 install {s2.QA_APK}")
        s2.run(f"adb -s emulator-5554 install {s2.QA_APK}")
        s2.setup_qa_and_connect()
        btn_start = s2.get_ui_center("emulator-5554", "com.example.twinsync:id/btnStartShare")
        if btn_start:
            s2.run(f"adb -s emulator-5554 shell input tap {btn_start[0]} {btn_start[1]}")
            time.sleep(1.5)
            s2.accept_host_consent(True)
            time.sleep(2.5)
            focus_c, _ = s2.run('adb -s emulator-5554 shell "dumpsys window | grep -E mCurrentFocus || true"')
            if "MirrorActivity" in focus_c:
                cap("emulator-5554", "tecno_mirror_hud_default")
                issues += check_clipped_nodes("emulator-5554", "tecno_mirror_hud_default")
                info_pt = s2.get_ui_center("emulator-5554", "com.example.twinsync:id/btnHudInfo")
                if info_pt:
                    s2.run(f"adb -s emulator-5554 shell input tap {info_pt[0]} {info_pt[1]}")
                    time.sleep(0.8)
                    cap("emulator-5554", "tecno_mirror_info_default")
                    issues += check_clipped_nodes("emulator-5554", "tecno_mirror_info_default")
                    type_pt = s2.get_ui_center("emulator-5554", "com.example.twinsync:id/btnInfoType")
                    if type_pt:
                        s2.run(f"adb -s emulator-5554 shell input tap {type_pt[0]} {type_pt[1]}")
                        time.sleep(0.8)
                        cap("emulator-5554", "tecno_mirror_type_default")
                        issues += check_clipped_nodes("emulator-5554", "tecno_mirror_type_default")
                        s2.run("adb -s emulator-5554 shell input keyevent KEYCODE_BACK")
                        time.sleep(0.6)
                    info_pt2 = s2.get_ui_center("emulator-5554", "com.example.twinsync:id/btnHudInfo")
                    if info_pt2:
                        s2.run(f"adb -s emulator-5554 shell input tap {info_pt2[0]} {info_pt2[1]}")
                        time.sleep(0.5)
                close_pt = s2.get_ui_center("emulator-5554", "com.example.twinsync:id/btnHudClose")
                if close_pt:
                    s2.run(f"adb -s emulator-5554 shell input tap {close_pt[0]} {close_pt[1]}")
                    time.sleep(1.5)

        # Font Scale 1.3x
        set_regime("emulator-5554", "1.3", "no", None)
        set_regime("emulator-5556", "1.3", "no", None)
        issues += capture_ui_set("emulator-5554", "tecno_font13", True)
        issues += capture_ui_set("emulator-5556", "s23_font13", True)
        set_regime("emulator-5554", "1.0", "no", None)
        set_regime("emulator-5556", "1.0", "no", None)

        # Dark Mode night yes (app uses MODE_NIGHT_NO, verify nothing turns unreadable / black-on-black!)
        set_regime("emulator-5554", "1.0", "yes", None)
        set_regime("emulator-5556", "1.0", "yes", None)
        issues += capture_ui_set("emulator-5554", "tecno_dark", True)
        issues += capture_ui_set("emulator-5556", "s23_dark", True)
        set_regime("emulator-5554", "1.0", "no", None)
        set_regime("emulator-5556", "1.0", "no", None)

        # Large Display Density (336 on Tecno_Sim, 500 on S23_Sim)
        set_regime("emulator-5554", "1.0", "no", "336")
        set_regime("emulator-5556", "1.0", "no", "500")
        issues += capture_ui_set("emulator-5554", "tecno_dense336", True)
        issues += capture_ui_set("emulator-5556", "s23_dense500", True)
    finally:
        set_regime("emulator-5554", "1.0", "no", None)
        set_regime("emulator-5556", "1.0", "no", None)

    pngs = sorted(f for f in os.listdir(POLISH_DIR) if f.endswith(".png"))
    s2.log_evidence(f"Captured {len(pngs)} PNG screenshots in docs/verification/polish/:")
    for p in pngs:
        s2.log_evidence(f"  - docs/verification/polish/{p}")
    s2.log_evidence(f"Automated bounds/clipping issues count={len(issues)}: {issues}")
    s2.log_evidence("CHECK STEP 3 (P1-P5) CAPTURE COMPLETED!")


if __name__ == "__main__":
    main()
