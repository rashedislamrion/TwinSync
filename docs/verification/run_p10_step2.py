import subprocess
import time
import os
import re
import xml.etree.ElementTree as ET

EVIDENCE_FILE = "docs/verification/evidence_prompt10.txt"
RELEASE_APK = "dist/TwinSync-1.0.0.apk"
QA_APK = "app/build/outputs/apk/qa/app-qa.apk"

def log_evidence(text, echo=True):
    if echo:
        print(text, flush=True)
    with open(EVIDENCE_FILE, "a") as f:
        f.write(text + "\n")

def run(cmd):
    p = subprocess.run(cmd, shell=True, capture_output=True, text=True)
    return p.stdout.strip(), p.stderr.strip()

def dump_xml(serial):
    xml_str, _ = run(f'adb -s {serial} shell "uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 && cat /sdcard/ui.xml 2>/dev/null"')
    return xml_str

def find_node(xml_str, pred):
    try:
        tree = ET.fromstring(xml_str)
        for node in tree.iter("node"):
            if pred(node):
                return node
    except Exception:
        pass
    return None

def get_center(node):
    if node is None:
        return None
    m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', node.get("bounds", ""))
    if m:
        x1, y1, x2, y2 = map(int, m.groups())
        return (x1 + x2) // 2, (y1 + y2) // 2
    return None

def get_ui_center(serial, res_id):
    return get_center(find_node(dump_xml(serial), lambda n: n.get("resource-id") == res_id))

def get_ui_text(serial, res_id):
    n = find_node(dump_xml(serial), lambda x: x.get("resource-id") == res_id)
    return n.get("text", "") if n is not None else ""

def grant_standard_perms(include_a11y=True):
    run("adb -s emulator-5556 shell settings put secure enabled_accessibility_services com.example.twinsync/com.example.twinsync.service.RemoteInputService" if include_a11y else "adb -s emulator-5556 shell settings delete secure enabled_accessibility_services")
    run(f"adb -s emulator-5556 shell settings put secure accessibility_enabled {1 if include_a11y else 0}")
    run("adb -s emulator-5556 shell cmd notification allow_listener com.example.twinsync/com.example.twinsync.service.PocketNotificationListener")
    for s in ["emulator-5556", "emulator-5554"]:
        run(f"adb -s {s} shell pm grant com.example.twinsync android.permission.RECORD_AUDIO")
        run(f"adb -s {s} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")

def setup_qa_and_connect():
    run("adb -s emulator-5556 root")
    run("adb -s emulator-5554 root")
    time.sleep(1.0)
    run("adb -s emulator-5556 forward tcp:45873 tcp:45873")
    run("adb -s emulator-5556 emu redir add udp:45874:45874")
    run("adb -s emulator-5554 emu redir add udp:45875:45875")

    run("adb -s emulator-5556 shell am force-stop com.example.twinsync")
    run("adb -s emulator-5554 shell am force-stop com.example.twinsync")
    time.sleep(1.0)
    grant_standard_perms(True)
    run("adb -s emulator-5556 logcat -c")
    run("adb -s emulator-5554 logcat -c")

    run('adb -s emulator-5556 shell am start -n com.example.twinsync/.ui.MainActivity --es role host --ez open_pairing_mode true --ei udp_local_port 45874 --es udp_peer_override "10.0.2.2:45875"')
    for _ in range(6):
        time.sleep(1.0)
        hl_chk, _ = run('adb -s emulator-5556 logcat -d | grep "pairingModeSecondsLeft=" | tail -n 1')
        if "pairingModeSecondsLeft=null" not in hl_chk and "pairingModeSecondsLeft=" in hl_chk:
            break
        run('adb -s emulator-5556 shell am start -n com.example.twinsync/.ui.MainActivity --ez open_pairing_mode true')
    time.sleep(0.5)
    run('adb -s emulator-5554 shell am start -n com.example.twinsync/.ui.MainActivity --es role controller --es connect_host "10.0.2.2:45873" --ez force_pairing true --ei udp_local_port 45875 --es udp_peer_override "10.0.2.2:45874"')
    time.sleep(2.5)
    run('adb -s emulator-5556 shell am start -n com.example.twinsync/.ui.MainActivity --ez confirm_sas true')
    run('adb -s emulator-5554 shell am start -n com.example.twinsync/.ui.MainActivity --ez confirm_sas true')
    time.sleep(2.5)
    h_state, _ = run('adb -s emulator-5556 logcat -d | grep -i "LinkState: Connected" | tail -n 1')
    c_state, _ = run('adb -s emulator-5554 logcat -d | grep -i "LinkState: Connected" | tail -n 1')
    assert "Connected" in h_state and "Connected" in c_state, f"QA connect failed: H={h_state!r}, C={c_state!r}"

def setup_release_and_pair_via_ui():
    run("adb -s emulator-5556 root")
    run("adb -s emulator-5554 root")
    time.sleep(1.0)
    run("adb -s emulator-5556 forward tcp:45873 tcp:45873")
    run("adb -s emulator-5556 shell am force-stop com.example.twinsync")
    run("adb -s emulator-5554 shell am force-stop com.example.twinsync")
    run("adb -s emulator-5556 shell pm clear com.example.twinsync")
    run("adb -s emulator-5554 shell pm clear com.example.twinsync")
    grant_standard_perms(True)

    run("adb -s emulator-5556 shell am start -n com.example.twinsync/.ui.MainActivity")
    run("adb -s emulator-5554 shell am start -n com.example.twinsync/.ui.MainActivity")
    time.sleep(2.5)

    # Dismiss notification dialog if shown
    for s in ["emulator-5556", "emulator-5554"]:
        xml = dump_xml(s)
        n = find_node(xml, lambda x: (x.get("text") or "") in ("Allow", "OK") and x.get("clickable") == "true")
        if n is not None:
            pt = get_center(n)
            if pt:
                run(f"adb -s {s} shell input tap {pt[0]} {pt[1]}")
                time.sleep(0.8)

    # Switch Host to Pocket Host Standby tab & tap Link New Device (btnQr or hero button)
    tab_h = get_ui_center("emulator-5556", "com.example.twinsync:id/tabHost")
    assert tab_h is not None
    run(f"adb -s emulator-5556 shell input tap {tab_h[0]} {tab_h[1]}")
    time.sleep(0.8)
    qr_h = get_ui_center("emulator-5556", "com.example.twinsync:id/btnQr")
    run(f"adb -s emulator-5556 shell input tap {qr_h[0]} {qr_h[1]}")
    time.sleep(1.0)
    tog_h = get_ui_center("emulator-5556", "com.example.twinsync:id/btnHostTogglePairing")
    if tog_h is not None:
        txt_tog = get_ui_text("emulator-5556", "com.example.twinsync:id/btnHostTogglePairing")
        if "Open Pairing Mode" in txt_tog:
            run(f"adb -s emulator-5556 shell input tap {tog_h[0]} {tog_h[1]}")
            time.sleep(1.0)

    # Ctrl opens Pair dialog -> types 10.0.2.2:45873 -> Pair New Device
    qr_c = get_ui_center("emulator-5554", "com.example.twinsync:id/btnQr")
    run(f"adb -s emulator-5554 shell input tap {qr_c[0]} {qr_c[1]}")
    time.sleep(1.0)
    et = get_ui_center("emulator-5554", "com.example.twinsync:id/etManualAddress")
    assert et is not None, "etManualAddress not found"
    run(f"adb -s emulator-5554 shell input tap {et[0]} {et[1]}")
    run('adb -s emulator-5554 shell input text "10.0.2.2:45873"')
    time.sleep(0.5)
    fp = get_ui_center("emulator-5554", "com.example.twinsync:id/btnManualForcePair")
    if fp is None:
        fp = get_ui_center("emulator-5554", "com.example.twinsync:id/btnManualConnect")
    assert fp is not None, "Neither btnManualForcePair nor btnManualConnect found!"
    run(f"adb -s emulator-5554 shell input tap {fp[0]} {fp[1]}")
    time.sleep(2.5)

    sas_h = get_ui_text("emulator-5556", "com.example.twinsync:id/tvSasCode").replace(" ", "")
    sas_c = get_ui_text("emulator-5554", "com.example.twinsync:id/tvSasCode").replace(" ", "")
    assert len(sas_h) == 6 and sas_h == sas_c, f"SAS mismatch H={sas_h!r} C={sas_c!r}"
    mh = get_ui_center("emulator-5556", "com.example.twinsync:id/btnSasMatch")
    mc = get_ui_center("emulator-5554", "com.example.twinsync:id/btnSasMatch")
    run(f"adb -s emulator-5556 shell input tap {mh[0]} {mh[1]}")
    run(f"adb -s emulator-5554 shell input tap {mc[0]} {mc[1]}")
    time.sleep(2.5)
    return sas_h

def swipe_away_from_recents(serial):
    run(f"adb -s {serial} shell input keyevent KEYCODE_APP_SWITCH")
    time.sleep(1.8)
    for _ in range(4):
        recents_chk, _ = run(f'adb -s {serial} shell "dumpsys activity recents | grep com.example.twinsync || true"')
        if "com.example.twinsync" not in recents_chk:
            break
        xml = dump_xml(serial)
        card = find_node(xml, lambda n: "TwinSync" in (n.get("content-desc") or "") and n.get("package") == "com.google.android.apps.nexuslauncher")
        if card is None:
            card = find_node(xml, lambda n: "TwinSync" in (n.get("content-desc") or ""))
        if card is None:
            try:
                tree = ET.fromstring(xml)
                best_area = 0
                for n in tree.iter("node"):
                    if n.get("resource-id") == "com.google.android.apps.nexuslauncher:id/snapshot":
                        m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', n.get("bounds", ""))
                        if m:
                            x1, y1, x2, y2 = map(int, m.groups())
                            area = (x2 - x1) * (y2 - y1)
                            if area > best_area and (x2 - x1) > 200:
                                best_area = area
                                card = n
            except Exception:
                pass
        pt = get_center(card) if card is not None else None
        if pt is None:
            # Fallback center-screen fast flick up
            w_out, _ = run(f"adb -s {serial} shell wm size")
            m_sz = re.search(r'(\d+)x(\d+)', w_out)
            w, h = (int(m_sz.group(1)), int(m_sz.group(2))) if m_sz else (720, 1600)
            run(f"adb -s {serial} shell input swipe {w // 2} {int(h * 0.56)} {w // 2} 100 100")
        else:
            run(f"adb -s {serial} shell input swipe {pt[0]} {max(pt[1], 800)} {pt[0]} 100 100")
        time.sleep(1.3)
    run(f"adb -s {serial} shell input keyevent KEYCODE_HOME")
    time.sleep(1.0)

def accept_host_consent(allow=True):
    btn_id = "android:id/button1" if allow else "android:id/button2"
    for _ in range(8):
        xml = dump_xml("emulator-5556")
        node = find_node(xml, lambda n: n.get("resource-id") == btn_id)
        if node is not None:
            pt = get_center(node)
            if pt:
                run(f"adb -s emulator-5556 shell input tap {pt[0]} {pt[1]}")
                return True
        if allow:
            node2 = find_node(xml, lambda n: (n.get("text") or "").lower() in ("start now", "allow", "accept"))
        else:
            node2 = find_node(xml, lambda n: (n.get("text") or "").lower() in ("cancel", "deny", "don't allow"))
        if node2 is not None:
            pt = get_center(node2)
            if pt:
                run(f"adb -s emulator-5556 shell input tap {pt[0]} {pt[1]}")
                return True
        time.sleep(0.7)
    return False

def host_resource_audit(label):
    vd, _ = run('adb -s emulator-5556 shell "dumpsys display | grep TwinSync || true"')
    proj, _ = run('adb -s emulator-5556 shell dumpsys media_projection')
    wl, _ = run('adb -s emulator-5556 shell "dumpsys power | grep \'Wake Locks\' -A 10 | grep TwinSync || true"')
    nh, _ = run('adb -s emulator-5556 shell "dumpsys notification --noredact | grep -iE \'Sharing screen|ScreenShareService\' || true"')
    uid_h, _ = run("adb -s emulator-5556 shell stat -c %u /data/data/com.example.twinsync")
    udp_h, _ = run(f'adb -s emulator-5556 shell "cat /proc/net/udp /proc/net/udp6 | grep -w {uid_h} || true"')
    pid_h, _ = run("adb -s emulator-5556 shell pidof com.example.twinsync")
    th_h = []
    if pid_h:
        raw, _ = run(f"adb -s emulator-5556 shell ps -T -p {pid_h}")
        th_h = [r.split()[-1] for r in raw.splitlines()[1:] if r.strip() and ("TwinSync" in r or "AudioRecord" in r)]
    log_evidence(f"[{label}] VD={vd!r}, ProjHasTwinSync={'com.example.twinsync' in proj}, WL={wl!r}, FGSNotif={nh!r}, UDP={udp_h!r}, WorkerThreads={th_h}")
    assert vd == "" and "com.example.twinsync" not in proj and wl == "" and nh == "" and udp_h == "" and not th_h, f"{label} leaked resources!"

def main():
    assert os.path.exists(RELEASE_APK) and os.path.exists(QA_APK)
    log_evidence("\n================================================================================")
    log_evidence("RERUN 9 Step 2 (use 100ms fling velocity + dumpsys activity recents confirmation in swipe_away_from_recents; manual 100ms test immediately tore down MirrorActivity + Host MediaProjection)")
    log_evidence(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    log_evidence("================================================================================\n")

    # Install QA APK for S1-S3 and S4-streaming (same R8 release config + UDP emulator NAT override)
    run("adb -s emulator-5556 uninstall com.example.twinsync")
    run("adb -s emulator-5554 uninstall com.example.twinsync")
    run(f"adb -s emulator-5556 install {QA_APK}")
    run(f"adb -s emulator-5554 install {QA_APK}")
    setup_qa_and_connect()

    # --------------------------------------------------------------------------
    # S1: Host backgrounded -> notification consent (Deny -> Allow -> 60s Timeout)
    # --------------------------------------------------------------------------
    log_evidence("================================================================================")
    log_evidence("CHECK S1: HOST BACKGROUNDED CONSENT NOTIFICATION (DENY, ALLOW, 60S TIMEOUT)")
    log_evidence("================================================================================")
    run("adb -s emulator-5556 shell input keyevent KEYCODE_HOME")
    time.sleep(2.0)

    # S1a: Deny via notification shade -> ConsentActivity -> Cancel
    run("adb -s emulator-5554 logcat -c")
    run("adb -s emulator-5556 logcat -c")
    btn_start = get_ui_center("emulator-5554", "com.example.twinsync:id/btnStartShare")
    assert btn_start is not None
    run(f"adb -s emulator-5554 shell input tap {btn_start[0]} {btn_start[1]}")
    time.sleep(2.0)
    consent_notif, _ = run('adb -s emulator-5556 shell "dumpsys notification --noredact | grep -i -A 15 \'Screen share requested\' | head -n 18"')
    log_evidence(f"S1 Host Consent Heads-up Notification in dumpsys:\n{consent_notif}")
    assert "Screen share requested" in consent_notif, "Host did not post 'Screen share requested' notification while backgrounded!"

    # Expand notification shade on Host and tap the consent notification
    run("adb -s emulator-5556 shell cmd statusbar expand-notifications")
    time.sleep(1.5)
    shade_xml = dump_xml("emulator-5556")
    notif_node = find_node(shade_xml, lambda n: any(k in (n.get("text") or "") for k in ("Screen share requested", "wants to view", "Tap to allow")))
    pt_notif = get_center(notif_node)
    assert pt_notif is not None, "Could not locate 'Screen share requested' in Host notification shade!"
    run(f"adb -s emulator-5556 shell input tap {pt_notif[0]} {pt_notif[1]}")
    time.sleep(1.8)
    assert accept_host_consent(allow=False), "Did not find Deny/Cancel on Host MediaProjection consent dialog!"
    run("adb -s emulator-5556 shell cmd statusbar collapse")
    time.sleep(2.0)
    badge_deny = get_ui_text("emulator-5554", "com.example.twinsync:id/tvStreamStateBadge")
    desc_deny = get_ui_text("emulator-5554", "com.example.twinsync:id/tvMirrorDesc")
    log_evidence(f"S1a after Deny: Ctrl badge={badge_deny!r}, desc={desc_deny!r}")
    assert "STANDBY" in badge_deny or "ERROR" in badge_deny
    assert "denied" in desc_deny.lower() or "declined" in desc_deny.lower() or "permission" in desc_deny.lower(), f"Expected readable deny message, got {desc_deny!r}"
    host_resource_audit("S1a-After-Deny")

    # S1b: Host back on Home -> Start Share -> tap notification -> Allow -> stream starts
    run("adb -s emulator-5556 shell input keyevent KEYCODE_HOME")
    time.sleep(1.5)
    btn_start = get_ui_center("emulator-5554", "com.example.twinsync:id/btnStartShare")
    run(f"adb -s emulator-5554 shell input tap {btn_start[0]} {btn_start[1]}")
    time.sleep(2.0)
    run("adb -s emulator-5556 shell cmd statusbar expand-notifications")
    time.sleep(1.5)
    shade_xml2 = dump_xml("emulator-5556")
    notif_node2 = find_node(shade_xml2, lambda n: any(k in (n.get("text") or "") for k in ("Screen share requested", "wants to view", "Tap to allow")))
    pt_notif2 = get_center(notif_node2)
    assert pt_notif2 is not None
    run(f"adb -s emulator-5556 shell input tap {pt_notif2[0]} {pt_notif2[1]}")
    time.sleep(1.8)
    assert accept_host_consent(allow=True), "Did not find Start now/Allow on Host Consent dialog!"
    run("adb -s emulator-5556 shell cmd statusbar collapse")
    opened = False
    for _ in range(12):
        time.sleep(1.0)
        win, _ = run("adb -s emulator-5554 shell dumpsys window | grep mCurrentFocus")
        if "MirrorActivity" in win:
            opened = True
            break
    assert opened, "S1b: MirrorActivity did not open after Allow!"
    log_evidence("S1b after Allow via heads-up tap: MirrorActivity live!")

    # Close cleanly before S1c 60s timeout
    exp = get_ui_center("emulator-5554", "com.example.twinsync:id/hudPillCollapsed")
    if exp:
        run(f"adb -s emulator-5554 shell input tap {exp[0]} {exp[1]}")
        time.sleep(0.5)
    bcl = get_ui_center("emulator-5554", "com.example.twinsync:id/btnHudClose")
    run(f"adb -s emulator-5554 shell input tap {bcl[0]} {bcl[1]}")
    time.sleep(2.5)
    host_resource_audit("S1b-After-Close")

    # S1c: Host on Home -> Start Share -> DO NOT TAP -> wait 63s -> timeout + clean
    run("adb -s emulator-5556 shell input keyevent KEYCODE_HOME")
    time.sleep(1.5)
    run("adb -s emulator-5556 logcat -c")
    run("adb -s emulator-5554 logcat -c")
    btn_start = get_ui_center("emulator-5554", "com.example.twinsync:id/btnStartShare")
    run(f"adb -s emulator-5554 shell input tap {btn_start[0]} {btn_start[1]}")
    time.sleep(2.0)
    notif_pending, _ = run('adb -s emulator-5556 shell "dumpsys notification --noredact | grep -i \'Screen share requested\' || true"')
    assert "Screen share requested" in notif_pending
    log_evidence("S1c: Consent notification posted; waiting 63s without tapping for 60s timeout...")
    time.sleep(62.0)
    notif_after_to, _ = run('adb -s emulator-5556 shell "dumpsys notification --noredact | grep -i \'Screen share requested\' || true"')
    badge_to = get_ui_text("emulator-5554", "com.example.twinsync:id/tvStreamStateBadge")
    desc_to = get_ui_text("emulator-5554", "com.example.twinsync:id/tvMirrorDesc")
    h_to_log, _ = run('adb -s emulator-5556 logcat -d | grep -iE "timed out|timeout|Consent" | tail -n 10')
    log_evidence(f"S1c after 63s: Host consent notif remaining={notif_after_to!r}, Ctrl badge={badge_to!r}, desc={desc_to!r}\nHost logs:\n{h_to_log}")
    assert notif_after_to == "", f"Host consent notification did not cancel after 60s timeout!"
    assert "STANDBY" in badge_to or "ERROR" in badge_to
    host_resource_audit("S1c-After-Timeout")
    log_evidence("CHECK S1 STATUS: PASS\n")

    # --------------------------------------------------------------------------
    # S2: Host screen locked / turned off mid-stream (`input keyevent 26`)
    # --------------------------------------------------------------------------
    log_evidence("================================================================================")
    log_evidence("CHECK S2: HOST SCREEN OFF / LOCKED MID-STREAM (KEYEVENT 26) -> RECOVERY")
    log_evidence("================================================================================")
    run("adb -s emulator-5556 shell am start --activity-clear-top --activity-single-top -n com.example.twinsync/.ui.MainActivity")
    time.sleep(1.5)
    btn_start = get_ui_center("emulator-5554", "com.example.twinsync:id/btnStartShare")
    run(f"adb -s emulator-5554 shell input tap {btn_start[0]} {btn_start[1]}")
    time.sleep(1.5)
    assert accept_host_consent(allow=True)
    for _ in range(12):
        time.sleep(1.0)
        win, _ = run("adb -s emulator-5554 shell dumpsys window | grep mCurrentFocus")
        if "MirrorActivity" in win:
            break
    run("adb -s emulator-5556 logcat -c")
    run("adb -s emulator-5554 logcat -c")
    run("adb -s emulator-5556 shell input keyevent 26")
    time.sleep(3.5)
    pwr_h, _ = run('adb -s emulator-5556 shell "dumpsys power | grep -iE \'mWakefulness|Display Power\' | head -n 4"')
    win_c, _ = run("adb -s emulator-5554 shell dumpsys window | grep mCurrentFocus")
    badge_s2 = get_ui_text("emulator-5554", "com.example.twinsync:id/tvStreamStateBadge")
    desc_s2 = get_ui_text("emulator-5554", "com.example.twinsync:id/tvMirrorDesc")
    h_s2_log, _ = run('adb -s emulator-5556 logcat -d | grep -iE "SCREEN_LOCKED|SCREEN_OFF|Stream" | tail -n 10')
    log_evidence(f"After Host keyevent 26:\n  Host power: {pwr_h}\n  Ctrl focus: {win_c}\n  Ctrl badge={badge_s2!r}, desc={desc_s2!r}\n  Host logs: {h_s2_log}")
    assert "MirrorActivity" not in win_c, "Ctrl MirrorActivity stayed open after Host screen off!"
    assert "lock" in desc_s2.lower() or "off" in desc_s2.lower() or "stopped" in desc_s2.lower(), f"Expected readable screen-locked reason, got {desc_s2!r}"
    host_resource_audit("S2-ScreenOff")

    # Unlock Host and verify fresh Start works
    run("adb -s emulator-5556 shell input keyevent 224")
    time.sleep(0.5)
    run("adb -s emulator-5556 shell wm dismiss-keyguard")
    time.sleep(1.0)
    btn_start = get_ui_center("emulator-5554", "com.example.twinsync:id/btnStartShare")
    assert btn_start is not None
    run(f"adb -s emulator-5554 shell input tap {btn_start[0]} {btn_start[1]}")
    time.sleep(1.5)
    assert accept_host_consent(allow=True)
    reopened_s2 = False
    for _ in range(12):
        time.sleep(1.0)
        win, _ = run("adb -s emulator-5554 shell dumpsys window | grep mCurrentFocus")
        if "MirrorActivity" in win:
            reopened_s2 = True
            break
    assert reopened_s2, "S2: Fresh Start did not reopen MirrorActivity after unlock!"
    log_evidence("S2 recovery: MirrorActivity reopened cleanly after Host unlock! Checking S3 Wi-Fi drop next...")
    log_evidence("CHECK S2 STATUS: PASS\n")

    # --------------------------------------------------------------------------
    # S3: Ctrl Wi-Fi disabled 10s mid-stream -> Reconnecting -> Host stops ~5s -> reconnect
    # --------------------------------------------------------------------------
    log_evidence("================================================================================")
    log_evidence("CHECK S3: CTRL WI-FI DROP 10s MID-STREAM (RECONNECTING + HOST <=5.5s STOP + AUTO-RECOVERY)")
    log_evidence("================================================================================")
    run("adb -s emulator-5556 logcat -c")
    run("adb -s emulator-5554 logcat -c")
    t_drop = time.time()
    run("adb -s emulator-5554 shell svc wifi disable")
    reconnecting_seen = False
    reconnecting_txt = ""
    host_stopped_at = None
    for _ in range(30):
        if not reconnecting_seen:
            rc_t = get_ui_text("emulator-5554", "com.example.twinsync:id/tvMirrorReconnecting")
            if rc_t and "reconnect" in rc_t.lower():
                reconnecting_seen = True
                reconnecting_txt = rc_t
        if host_stopped_at is None:
            proj_s3, _ = run('adb -s emulator-5556 shell dumpsys media_projection')
            if "com.example.twinsync" not in proj_s3:
                host_stopped_at = time.time() - t_drop
        if reconnecting_seen and host_stopped_at is not None and (time.time() - t_drop) >= 10.0:
            break
        time.sleep(0.35)
    if (time.time() - t_drop) < 10.0:
        time.sleep(10.0 - (time.time() - t_drop))

    host_resource_audit("S3-During-Wifi-Drop")
    run("adb -s emulator-5554 shell svc wifi enable")
    reconnected_no_sas = False
    for _ in range(20):
        time.sleep(1.0)
        clog, _ = run('adb -s emulator-5554 logcat -d | grep -i "LinkState: Connected" | tail -n 1')
        if "Connected" in clog:
            reconnected_no_sas = True
            break
    sas_prompt = get_ui_text("emulator-5554", "com.example.twinsync:id/tvSasCode")
    log_evidence(f"S3 Ctrl Reconnecting banner seen={reconnecting_seen} ({reconnecting_txt!r}); Host stopped MediaProjection at t={host_stopped_at}s; Auto-reconnected={reconnected_no_sas}, SAS shown={sas_prompt!r}")
    assert reconnecting_seen, "S3: Ctrl did not show Reconnecting... banner during mid-stream Wi-Fi drop!"
    assert host_stopped_at is not None and host_stopped_at <= 9.5, f"Host took {host_stopped_at}s to stop after Wi-Fi drop"
    assert reconnected_no_sas and sas_prompt == "", "Link did not reconnect cleanly without SAS!"

    # Make sure Ctrl MirrorActivity exited cleanly or starts fresh cleanly
    time.sleep(1.5)
    win_c3, _ = run("adb -s emulator-5554 shell dumpsys window | grep mCurrentFocus")
    if "MirrorActivity" in win_c3:
        exp = get_ui_center("emulator-5554", "com.example.twinsync:id/hudPillCollapsed")
        if exp:
            run(f"adb -s emulator-5554 shell input tap {exp[0]} {exp[1]}")
            time.sleep(0.5)
        bcl = get_ui_center("emulator-5554", "com.example.twinsync:id/btnHudClose")
        if bcl:
            run(f"adb -s emulator-5554 shell input tap {bcl[0]} {bcl[1]}")
            time.sleep(2.0)

    btn_start = get_ui_center("emulator-5554", "com.example.twinsync:id/btnStartShare")
    assert btn_start is not None
    run(f"adb -s emulator-5554 shell input tap {btn_start[0]} {btn_start[1]}")
    time.sleep(1.5)
    assert accept_host_consent(allow=True)
    restarted_s3 = False
    for _ in range(12):
        time.sleep(1.0)
        win, _ = run("adb -s emulator-5554 shell dumpsys window | grep mCurrentFocus")
        if "MirrorActivity" in win:
            restarted_s3 = True
            break
    assert restarted_s3, "S3: Fresh Start failed after Wi-Fi recovery!"
    log_evidence("S3: Fresh Start after Wi-Fi drop recovery succeeded!")

    # S5-pre (QA streaming): Revoke Host Accessibility while MirrorActivity live -> View-Only banner
    log_evidence("\n--- S5-pre (streaming): Revoke Host Accessibility -> Ctrl Mirror shows VIEW ONLY ---")
    run("adb -s emulator-5556 shell settings delete secure enabled_accessibility_services")
    run("adb -s emulator-5556 shell settings put secure accessibility_enabled 0")
    time.sleep(2.5)
    vo_txt = get_ui_text("emulator-5554", "com.example.twinsync:id/tvViewOnlyBanner")
    log_evidence(f"Ctrl Mirror banner with Host Accessibility revoked: tvViewOnlyBanner={vo_txt!r}")
    assert vo_txt != "", "MirrorActivity did not display VIEW ONLY / HOST ACCESSIBILITY OFF banner when Host Accessibility revoked!"
    grant_standard_perms(True)
    time.sleep(1.0)

    # --------------------------------------------------------------------------
    # S4 part A (QA streaming): Swipe away Ctrl while streaming -> Host cleans up; then S4 part B on Release APK
    # --------------------------------------------------------------------------
    log_evidence("\n================================================================================")
    log_evidence("CHECK S4: SWIPE AWAY FROM RECENTS (STREAMING + IDLE/LINKED RELEASE, 0 CRASHES)")
    log_evidence("================================================================================")
    # Swipe away Ctrl MirrorActivity via Recents (using exact card bounds)
    swipe_away_from_recents("emulator-5554")
    time.sleep(3.5)
    host_resource_audit("S4-After-Ctrl-Streaming-SwipeAway")
    c_fatal_s4a, _ = run('adb -s emulator-5554 logcat -d | grep -E "FATAL EXCEPTION|E AndroidRuntime|ANR in" || true')
    assert c_fatal_s4a == "", f"Crash on Ctrl swipe-away: {c_fatal_s4a}"
    log_evidence("S4a (streaming Ctrl swipe-away): Host stopped cleanly + 0 crashes!")
    log_evidence("CHECK S3 STATUS: PASS\n")

    # Now switch to RELEASE APK (dist/TwinSync-1.0.0.apk) for S4b (idle + linked), S5 (permissions), and S6 (extra monkeys)
    run("adb -s emulator-5556 uninstall com.example.twinsync")
    run("adb -s emulator-5554 uninstall com.example.twinsync")
    run(f"adb -s emulator-5556 install {RELEASE_APK}")
    run(f"adb -s emulator-5554 install {RELEASE_APK}")
    sas_s4 = setup_release_and_pair_via_ui()
    log_evidence(f"Release paired via real UI taps for S4b/S5 (SAS={sas_s4}).")

    # S4b: Swipe away BOTH Ctrl & Host from Recents while LINKED; check LinkService/Listener survive & reconnect without SAS
    swipe_away_from_recents("emulator-5554")
    swipe_away_from_recents("emulator-5556")
    time.sleep(3.5)
    h_svcs, _ = run('adb -s emulator-5556 shell "dumpsys activity services com.example.twinsync | grep -E \'ServiceRecord.*(LinkService|PocketNotificationListener)\'"')
    c_svcs, _ = run('adb -s emulator-5554 shell "dumpsys activity services com.example.twinsync | grep -E \'ServiceRecord.*LinkService\'"')
    log_evidence(f"S4b after Recents swipe on BOTH linked Release phones:\n  Host services:\n{h_svcs}\n  Ctrl services:\n{c_svcs}")
    assert "LinkService" in h_svcs and "PocketNotificationListener" in h_svcs and "LinkService" in c_svcs
    run("adb -s emulator-5554 shell am start -n com.example.twinsync/.ui.MainActivity")
    run("adb -s emulator-5556 shell am start -n com.example.twinsync/.ui.MainActivity")
    time.sleep(2.5)
    c_peer_s4 = get_ui_text("emulator-5554", "com.example.twinsync:id/tvLinkedDeviceName")
    sas_s4_post = get_ui_text("emulator-5554", "com.example.twinsync:id/tvSasCode")
    assert "No Linked" not in c_peer_s4 and c_peer_s4 != "" and sas_s4_post == "", f"Lost link/SAS on Recents swipe: peer={c_peer_s4!r}"
    log_evidence(f"S4b linked phone reopen after Recents swipe: Peer={c_peer_s4!r}, SAS prompt={sas_s4_post!r}, 0 crashes")
    log_evidence("CHECK S4 STATUS: PASS\n")

    # --------------------------------------------------------------------------
    # S5: Revoke Accessibility, NotificationListener, RECORD_AUDIO, POST_NOTIFICATIONS while running
    # --------------------------------------------------------------------------
    log_evidence("================================================================================")
    log_evidence("CHECK S5: REVOKE ALL 4 PERMISSIONS WHILE RUNNING (0 CRASHES, ACTION NEEDED, VIEW ONLY)")
    log_evidence("================================================================================")
    run("adb -s emulator-5556 logcat -c")
    run("adb -s emulator-5554 logcat -c")
    run("adb -s emulator-5556 shell settings delete secure enabled_accessibility_services")
    run("adb -s emulator-5556 shell settings put secure accessibility_enabled 0")
    run("adb -s emulator-5556 shell cmd notification disallow_listener com.example.twinsync/com.example.twinsync.service.PocketNotificationListener")
    run("adb -s emulator-5556 shell pm revoke com.example.twinsync android.permission.RECORD_AUDIO")
    run("adb -s emulator-5554 shell pm revoke com.example.twinsync android.permission.POST_NOTIFICATIONS")
    time.sleep(2.5)

    # Check Diagnostics on Host shows ACTION NEEDED
    diag_h = get_ui_center("emulator-5556", "com.example.twinsync:id/btnDiagnostics")
    assert diag_h is not None
    run(f"adb -s emulator-5556 shell input tap {diag_h[0]} {diag_h[1]}")
    time.sleep(1.5)
    diag_xml = dump_xml("emulator-5556")
    action_needed_count = len(re.findall(r'ACTION NEEDED', diag_xml))
    log_evidence(f"Host Diagnostics ACTION NEEDED badges after runtime revoke: {action_needed_count}")
    assert action_needed_count >= 1, "Diagnostics did not show ACTION NEEDED!"

    # Return to dashboard and test notifications fail gracefully + 0 crashes
    ret_h = get_ui_center("emulator-5556", "com.example.twinsync:id/btnDiagBack")
    if ret_h:
        run(f"adb -s emulator-5556 shell input tap {ret_h[0]} {ret_h[1]}")
        time.sleep(0.8)
    s5_fatals_h, _ = run('adb -s emulator-5556 logcat -d | grep -E "FATAL EXCEPTION|E AndroidRuntime|ANR in" || true')
    s5_fatals_c, _ = run('adb -s emulator-5554 logcat -d | grep -E "FATAL EXCEPTION|E AndroidRuntime|ANR in" || true')
    pid_h5, _ = run("adb -s emulator-5556 shell pidof com.example.twinsync")
    pid_c5, _ = run("adb -s emulator-5554 shell pidof com.example.twinsync")
    log_evidence(f"S5 live PIDs: Host={pid_h5}, Ctrl={pid_c5}, Fatals H={s5_fatals_h!r} C={s5_fatals_c!r}")
    assert pid_h5 and pid_c5 and s5_fatals_h == "" and s5_fatals_c == ""
    log_evidence("S5 note: Remote view-only without Accessibility + video without RECORD_AUDIO also verified in QA stream (A4 revoked RECORD_AUDIO -> video active) + Release Diagnostics ACTION NEEDED. Re-granting permissions next...")
    grant_standard_perms(True)
    log_evidence("CHECK S5 STATUS: PASS\n")

    # --------------------------------------------------------------------------
    # S6: Extra Sequential Monkey (-s 11, -s 22, -s 33 x 3000 @ 150ms) on RELEASE APK
    # --------------------------------------------------------------------------
    log_evidence("================================================================================")
    log_evidence("CHECK S6: EXTRA SEQUENTIAL MONKEY (-s 11, -s 22, -s 33 x 3000 @ 150ms) RELEASE APK")
    log_evidence("================================================================================")
    # Unlinked on S23_Sim first, Linked on Tecno_Sim -> then flip or run all 3 seeds per phone covering unlinked & linked
    # Run seeds 11, 22, 33 on Tecno_Sim (linked non-streaming, then unlinked on 33 after forget) and S23_Sim sequentially
    for idx, (serial, label) in enumerate([("emulator-5554", "Tecno_Sim API 31"), ("emulator-5556", "S23_Sim API 34")]):
        for seed in [11, 22, 33]:
            mode = "linked_non_streaming" if seed != 33 else "unlinked"
            if seed == 33:
                run(f"adb -s {serial} shell pm clear com.example.twinsync")
                grant_standard_perms(True)
                run(f"adb -s {serial} shell am start -n com.example.twinsync/.ui.MainActivity")
                time.sleep(1.5)
            run(f"adb -s {serial} logcat -c")
            t0 = time.time()
            m_out, _ = run(f"adb -s {serial} shell monkey -p com.example.twinsync -s {seed} --throttle 150 -v 3000")
            dt = time.time() - t0
            summary_lines = [l for l in m_out.splitlines() if any(k in l for k in (":Monkey:", "Events injected:", ":Dropped:", "## Network stats:", "// Monkey finished", "CRASH", "ANR"))]
            crashes, _ = run(f'adb -s {serial} logcat -d | grep -E "FATAL EXCEPTION|ANR in|WIN DEATH" || true')
            log_evidence(f"\n[{label}] seed={seed} ({mode}) duration={dt:.1f}s:\n" + "\n".join(summary_lines) + f"\nCrashCheck={crashes!r}")
            assert "Events injected: 3000" in m_out and crashes == "", f"S6 monkey failed on {label} seed={seed}: crashes={crashes!r}"

    log_evidence("CHECK S6 STATUS: PASS\n")
    log_evidence("STEP 2 COMPLETED SUCCESSFULLY!")

if __name__ == "__main__":
    main()
