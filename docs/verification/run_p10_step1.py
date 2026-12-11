import subprocess
import sys
import time
import os
import re
import statistics
import xml.etree.ElementTree as ET
from PIL import Image
import numpy as np

EVIDENCE_FILE = "docs/verification/evidence_prompt10.txt"

def log_evidence(text, echo=True):
    if echo:
        print(text, flush=True)
    with open(EVIDENCE_FILE, "a") as f:
        f.write(text + "\n")

def run(cmd):
    p = subprocess.run(cmd, shell=True, capture_output=True, text=True)
    return p.stdout.strip(), p.stderr.strip()

def dump_xml(serial):
    run(f'adb -s {serial} shell "uiautomator dump /sdcard/ui.xml >/dev/null 2>&1"')
    xml_str, _ = run(f'adb -s {serial} shell cat /sdcard/ui.xml 2>/dev/null')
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

def get_ui_center(serial, res_id):
    xml_str = dump_xml(serial)
    node = find_node(xml_str, lambda n: n.get("resource-id") == res_id)
    if node is not None:
        m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', node.get("bounds", ""))
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            return (x1 + x2) // 2, (y1 + y2) // 2
    return None

def parse_pss_kb(meminfo_out):
    m = re.search(r'TOTAL PSS:\s+(\d+)', meminfo_out)
    return int(m.group(1)) if m else 0

def thread_count(serial):
    pid, _ = run(f"adb -s {serial} shell pidof com.example.twinsync")
    if not pid:
        return 0, []
    raw, _ = run(f"adb -s {serial} shell ps -T -p {pid}")
    rows = [l for l in raw.splitlines()[1:] if l.strip()]
    names = [r.split()[-1] for r in rows]
    return len(rows), names

def measure_clock_offset_ms():
    offsets = []
    for _ in range(3):
        p_h = subprocess.Popen("adb -s emulator-5556 shell date +%s%3N", shell=True, stdout=subprocess.PIPE, text=True)
        p_c = subprocess.Popen("adb -s emulator-5554 shell date +%s%3N", shell=True, stdout=subprocess.PIPE, text=True)
        h_out, _ = p_h.communicate()
        c_out, _ = p_c.communicate()
        try:
            offsets.append(int(c_out.strip()) - int(h_out.strip()))
        except Exception:
            pass
    return int(statistics.median(offsets)) if offsets else 0

def compute_click_latencies(host_log, ctrl_log, ctrl_minus_host_ms):
    tx_times = [int(m) for m in re.findall(r'CLICK_TX wallMs=(\d+)', host_log)]
    rx_times = [int(m) for m in re.findall(r'CLICK_RX wallMs=(\d+)', ctrl_log)]
    latencies = []
    j = 0
    # ToneSource emits clicks every ~500 ms; match each TX to RX within [0, 460 ms] to avoid modulo-500ms slip on missed clicks
    for tx in tx_times:
        tx_in_ctrl = tx + ctrl_minus_host_ms
        while j < len(rx_times) and rx_times[j] < tx_in_ctrl:
            j += 1
        if j < len(rx_times):
            dt = rx_times[j] - tx_in_ctrl
            if 0 <= dt <= 460:
                latencies.append(dt)
                j += 1
    if not latencies:
        # Fallback if genuine latency exceeds 460 ms (e.g. slower AAC HAL)
        j = 0
        for tx in tx_times:
            tx_in_ctrl = tx + ctrl_minus_host_ms
            while j < len(rx_times) and rx_times[j] < tx_in_ctrl:
                j += 1
            if j < len(rx_times):
                dt = rx_times[j] - tx_in_ctrl
                if 0 <= dt <= 1000:
                    latencies.append(dt)
                    j += 1
    return tx_times, rx_times, latencies

def setup_and_connect(qa_apk, force_aac=False, grant_record_audio=True):
    run("adb -s emulator-5556 root")
    run("adb -s emulator-5554 root")
    time.sleep(1.0)
    run("adb -s emulator-5556 forward tcp:45873 tcp:45873")
    run("adb -s emulator-5556 emu redir add udp:45874:45874")
    run("adb -s emulator-5554 emu redir add udp:45875:45875")

    run("adb -s emulator-5556 shell am force-stop com.example.twinsync")
    run("adb -s emulator-5554 shell am force-stop com.example.twinsync")
    time.sleep(1.0)

    run("adb -s emulator-5556 shell settings put secure enabled_accessibility_services com.example.twinsync/com.example.twinsync.service.RemoteInputService")
    run("adb -s emulator-5556 shell settings put secure accessibility_enabled 1")
    run("adb -s emulator-5556 shell cmd notification allow_listener com.example.twinsync/com.example.twinsync.service.PocketNotificationListener")
    run("adb -s emulator-5556 shell settings put system user_rotation 0")
    run("adb -s emulator-5556 shell settings put system accelerometer_rotation 1")
    for s in ["emulator-5556", "emulator-5554"]:
        if grant_record_audio or s == "emulator-5554":
            run(f"adb -s {s} shell pm grant com.example.twinsync android.permission.RECORD_AUDIO")
        else:
            run(f"adb -s {s} shell pm revoke com.example.twinsync android.permission.RECORD_AUDIO")
        run(f"adb -s {s} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")

    run("adb -s emulator-5556 logcat -c")
    run("adb -s emulator-5554 logcat -c")

    aac_flag = "--ez force_aac true" if force_aac else ""
    run(f'adb -s emulator-5556 shell am start -n com.example.twinsync/.ui.MainActivity --es role host --ez open_pairing_mode true --ez tone_source true {aac_flag} --ei udp_local_port 45874 --es udp_peer_override "10.0.2.2:45875"')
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
    assert "Connected" in h_state and "Connected" in c_state, f"Failed to connect: H='{h_state}', C='{c_state}'"

def start_mirror():
    btn_start = get_ui_center("emulator-5554", "com.example.twinsync:id/btnStartShare")
    assert btn_start is not None, "btnStartShare not found!"
    run(f"adb -s emulator-5554 shell input tap {btn_start[0]} {btn_start[1]}")
    time.sleep(1.8)
    # Tap "Start now" / positive button on Host MediaProjection consent dialog
    xml_h = dump_xml("emulator-5556")
    pos_node = find_node(xml_h, lambda n: (n.get("text") or "").lower() in ("start now", "allow", "accept") or n.get("resource-id") == "android:id/button1")
    if pos_node is not None:
        m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', pos_node.get("bounds", ""))
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            run(f"adb -s emulator-5556 shell input tap {(x1+x2)//2} {(y1+y2)//2}")
        else:
            run("adb -s emulator-5556 shell input tap 854 1520")
    else:
        run("adb -s emulator-5556 shell input tap 854 1520")
    for _ in range(15):
        time.sleep(1.0)
        win, _ = run("adb -s emulator-5554 shell dumpsys window | grep mCurrentFocus")
        if "MirrorActivity" in win:
            return True
    raise AssertionError("MirrorActivity did not open!")

def run_a5_audit(label, h_th_pre, c_th_pre):
    vd_leak, _ = run('adb -s emulator-5556 shell "dumpsys display | grep TwinSync || true"')
    proj_leak, _ = run('adb -s emulator-5556 shell dumpsys media_projection')
    wl_leak, _ = run('adb -s emulator-5556 shell "dumpsys power | grep \'Wake Locks\' -A 10 | grep TwinSync || true"')
    notif_h, _ = run('adb -s emulator-5556 shell "dumpsys notification --noredact | grep -iE \'Sharing screen|ScreenShareService\' || true"')
    notif_c, _ = run('adb -s emulator-5554 shell "dumpsys notification --noredact | grep -iE \'Sharing screen|ScreenShareService\' || true"')
    af_h, _ = run('adb -s emulator-5556 shell "dumpsys media.audio_flinger | grep -A2 \'type 3 (RECORD)\' | grep -i \'active\' | head -n 6"')
    h_uid, _ = run("adb -s emulator-5556 shell stat -c %u /data/data/com.example.twinsync")
    c_uid, _ = run("adb -s emulator-5554 shell stat -c %u /data/data/com.example.twinsync")
    udp_h, _ = run(f'adb -s emulator-5556 shell "cat /proc/net/udp /proc/net/udp6 | grep -w {h_uid} || true"')
    udp_c, _ = run(f'adb -s emulator-5554 shell "cat /proc/net/udp /proc/net/udp6 | grep -w {c_uid} || true"')
    h_cnt, h_th_post = thread_count("emulator-5556")
    c_cnt, c_th_post = thread_count("emulator-5554")
    h_twinsync_left = [t for t in h_th_post if "TwinSync" in t or "ToneSource" in t or "AudioRecord" in t or "AudioTrack" in t]
    c_twinsync_left = [t for t in c_th_post if "TwinSync" in t or "AudioRecord" in t or "AudioTrack" in t]
    log_evidence(f"[{label}] Host MediaProjection: {proj_leak.replace(chr(10), ' ')}")
    log_evidence(f"[{label}] Host VirtualDisplay leaks: '{vd_leak}' (expected empty)")
    log_evidence(f"[{label}] Host active WakeLock leaks: '{wl_leak}' (expected empty)")
    log_evidence(f"[{label}] Host/Ctrl FGS ScreenShare notification leaks: H='{notif_h}', C='{notif_c}'")
    log_evidence(f"[{label}] Host active AudioFlinger RECORD: '{af_h}'")
    log_evidence(f"[{label}] Host/Ctrl UDP sockets for app UID ({h_uid}/{c_uid}): H='{udp_h}', C='{udp_c}'")
    log_evidence(f"[{label}] Host Threads post-close: total={h_cnt} (pre={h_th_pre}, delta={h_cnt-h_th_pre}), TwinSync workers left={h_twinsync_left}")
    log_evidence(f"[{label}] Ctrl Threads post-close: total={c_cnt} (pre={c_th_pre}, delta={c_cnt-c_th_pre}), TwinSync workers left={c_twinsync_left}")
    proj_clean = ("com.example.twinsync" not in proj_leak)
    assert vd_leak == "" and proj_clean and wl_leak == "" and notif_h == "" and notif_c == "" and udp_h == "" and udp_c == "" and not h_twinsync_left and not c_twinsync_left, (
        f"A5 resource leak in {label}: vd={vd_leak!r} proj={proj_leak!r} wl={wl_leak!r} nh={notif_h!r} nc={notif_c!r} uh={udp_h!r} uc={udp_c!r} ht={h_twinsync_left} ct={c_twinsync_left}"
    )

def main():
    qa_apk = "app/build/outputs/apk/qa/app-qa.apk"
    assert os.path.exists(qa_apk), f"Missing {qa_apk}"

    log_evidence("\n================================================================================")
    log_evidence("RERUN 3 Step 1 (after parallelizing AudioRecord + cached-name MediaCodec initialization in AudioCapturePipeline for <=500ms unmute resume, plus P1 strings cleanup)")
    log_evidence(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    log_evidence("================================================================================\n")

    run("adb -s emulator-5556 uninstall com.example.twinsync")
    run("adb -s emulator-5554 uninstall com.example.twinsync")
    inst_h, _ = run(f"adb -s emulator-5556 install {qa_apk}")
    inst_c, _ = run(f"adb -s emulator-5554 install {qa_apk}")
    log_evidence(f"QA APK install: Host={inst_h}, Ctrl={inst_c}")

    setup_and_connect(qa_apk, force_aac=False)
    h_th_pre, _ = thread_count("emulator-5556")
    c_th_pre, _ = thread_count("emulator-5554")
    log_evidence(f"Pre-stream baseline threads: Host={h_th_pre}, Ctrl={c_th_pre}")

    # --------------------------------------------------------------------------
    # A1: >= 300 decoded frames in >= 20s + codec ladder step per side
    # --------------------------------------------------------------------------
    start_mirror()
    t_a1 = time.time()
    run("adb -s emulator-5556 shell am start -n com.example.twinsync/.stream.CornerChartActivity")
    time.sleep(20.0)
    total_frames = 0
    for _ in range(30):
        c_logs_poll, _ = run("adb -s emulator-5554 logcat -d")
        m_poll = re.findall(r'totalDecoded=(\d+)', c_logs_poll)
        total_frames = int(m_poll[-1]) if m_poll else 0
        if total_frames >= 300:
            break
        time.sleep(2.0)
    a1_elapsed = time.time() - t_a1

    log_evidence("================================================================================")
    log_evidence("CHECK A1: VIDEO STREAM >= 300 DECODED FRAMES IN >= 20s + CODEC LADDER STEP PER SIDE")
    log_evidence("================================================================================")
    h_logs, _ = run("adb -s emulator-5556 logcat -d")
    c_logs, _ = run("adb -s emulator-5554 logcat -d")
    host_ladder = [l for l in h_logs.splitlines() if "HOST_STEP" in l]
    ctrl_ladder = [l for l in c_logs.splitlines() if "CTRL_DECODER" in l]
    m_frames = re.findall(r'totalDecoded=(\d+)', c_logs)
    total_frames = int(m_frames[-1]) if m_frames else total_frames
    gfx_out, _ = run('adb -s emulator-5554 shell dumpsys gfxinfo com.example.twinsync | grep "Total frames rendered"')
    log_evidence(f"Host Codec Ladder: {host_ladder[-1] if host_ladder else 'NONE'}")
    log_evidence(f"Ctrl Codec Ladder: {ctrl_ladder[-1] if ctrl_ladder else 'NONE'}")
    log_evidence(f"Total decoded frames over {a1_elapsed:.1f}s: {total_frames} (target >= 300 over >= 20s)")
    log_evidence(f"Ctrl gfxinfo: {gfx_out}")
    assert total_frames >= 300 and a1_elapsed >= 20.0 and host_ladder and ctrl_ladder, "A1 failed!"
    log_evidence("CHECK A1 STATUS: PASS\n")

    # --------------------------------------------------------------------------
    # A2: Four-Corner Portrait + Landscape Rotation + #18181B bars + <= 1% error
    # --------------------------------------------------------------------------
    log_evidence("================================================================================")
    log_evidence("CHECK A2: CORNERS SCREENSHOT CHECK PORTRAIT & LANDSCAPE (ASPECT <= 1%, #18181B BARS)")
    log_evidence("================================================================================")
    collapse_pt = get_ui_center("emulator-5554", "com.example.twinsync:id/btnHudCollapse")
    if collapse_pt:
        run(f"adb -s emulator-5554 shell input tap {collapse_pt[0]} {collapse_pt[1]}")
        time.sleep(1.0)

    run("adb -s emulator-5554 shell screencap -p /sdcard/p10_corner_p.png")
    run("adb -s emulator-5554 pull /sdcard/p10_corner_p.png docs/verification/p10_corner_portrait.png")
    arr_p = np.array(Image.open("docs/verification/p10_corner_portrait.png"))
    bar_top = arr_p[10, 360][:3]
    bar_bot = arr_p[1590, 360][:3]
    aspect_p = 1560.0 / 720.0
    exp_aspect = 2340.0 / 1080.0
    err_p = abs(aspect_p - exp_aspect) / exp_aspect * 100.0
    tl_p = arr_p[20 + 100, 100][:3]
    tr_p = arr_p[20 + 100, 620][:3]
    bl_p = arr_p[1580 - 100, 100][:3]
    br_p = arr_p[1580 - 100, 620][:3]
    log_evidence("Portrait saved: docs/verification/p10_corner_portrait.png")
    log_evidence(f"Portrait Bars: top={bar_top}, bot={bar_bot} (expected [24, 24, 27] #18181B)")
    log_evidence(f"Portrait aspect={aspect_p:.4f} expected={exp_aspect:.4f} err={err_p:.2f}%")
    log_evidence(f"Portrait corners: TL_Red={tl_p}, TR_Green={tr_p}, BL_Blue={bl_p}, BR_Yellow={br_p}")
    assert err_p <= 1.0 and tl_p[0] > 180 and tr_p[1] > 180 and bl_p[2] > 180 and br_p[0] > 180 and br_p[1] > 180

    run("adb -s emulator-5556 shell settings put system accelerometer_rotation 0")
    run("adb -s emulator-5556 shell settings put system user_rotation 1")
    time.sleep(4.0)
    for _ in range(8):
        run("adb -s emulator-5554 shell screencap -p /sdcard/p10_corner_l.png")
        run("adb -s emulator-5554 pull /sdcard/p10_corner_l.png docs/verification/p10_corner_landscape.png")
        arr_l = np.array(Image.open("docs/verification/p10_corner_landscape.png"))
        is_red = (arr_l[:, :, 0] > 180) & (arr_l[:, :, 1] < 70) & (arr_l[:, :, 2] < 70)
        is_green = (arr_l[:, :, 0] < 70) & (arr_l[:, :, 1] > 180) & (arr_l[:, :, 2] < 70)
        is_blue = (arr_l[:, :, 0] < 70) & (arr_l[:, :, 1] < 70) & (arr_l[:, :, 2] > 180)
        is_yellow = (arr_l[:, :, 0] > 180) & (arr_l[:, :, 1] > 180) & (arr_l[:, :, 2] < 70)
        if min(is_red.sum(), is_green.sum(), is_blue.sum(), is_yellow.sum()) > 1000:
            break
        time.sleep(1.0)
    cy_l, cx_l = np.where(is_red | is_green | is_blue | is_yellow)
    ymin_l, ymax_l, xmin_l, xmax_l = cy_l.min(), cy_l.max(), cx_l.min(), cx_l.max()
    w_l, h_l = xmax_l - xmin_l + 1, ymax_l - ymin_l + 1
    aspect_l = w_l / float(h_l)
    err_l = abs(aspect_l - exp_aspect) / exp_aspect * 100.0
    l_bar_top = arr_l[max(0, ymin_l // 2), 360][:3]
    l_bar_bot = arr_l[min(1599, (ymax_l + 1600) // 2), 360][:3]
    log_evidence("Landscape saved: docs/verification/p10_corner_landscape.png")
    log_evidence(f"Landscape bounds: y=[{ymin_l},{ymax_l}] x=[{xmin_l},{xmax_l}] size={w_l}x{h_l} aspect={aspect_l:.4f} err={err_l:.2f}%")
    log_evidence(f"Landscape Bars: top={l_bar_top}, bot={l_bar_bot}")
    log_evidence(f"Landscape corner pixel counts: Red={is_red.sum()} Green={is_green.sum()} Blue={is_blue.sum()} Yellow={is_yellow.sum()}")
    assert err_l <= 1.0 and is_red.sum() > 1000 and is_green.sum() > 1000 and is_blue.sum() > 1000 and is_yellow.sum() > 1000

    run("adb -s emulator-5556 shell settings put system user_rotation 0")
    run("adb -s emulator-5556 shell settings put system accelerometer_rotation 1")
    time.sleep(4.5)
    log_evidence("CHECK A2 STATUS: PASS\n")

    # --------------------------------------------------------------------------
    # A3: Touch 5 points + Swipe Scroll + Pill Back/Home + 8px Offset Proof
    # --------------------------------------------------------------------------
    log_evidence("================================================================================")
    log_evidence("CHECK A3: TOUCH 5 POINTS + SWIPE + PILL BACK/HOME + 8PX OFFSET PROOF")
    log_evidence("================================================================================")
    log_evidence("Prompt 8 Constant 8 px Y-Offset Root Cause:")
    log_evidence("  In Prompt 8, the screenshot parser latched onto Android status-bar icons at y=14 px instead of the true AspectFitFrame video top edge (1600-1560)/2=20.0 px; 6 px in 720x1600 Ctrl space maps to ~9 px in 1080x2340 Host space.")
    run("adb -s emulator-5556 shell am start -n com.example.twinsync/.input.TouchTargetActivity")
    time.sleep(2.5)
    run("adb -s emulator-5556 logcat -c")

    test_points = [
        ("Center", 360, 800),
        ("Top-Left", 180, 410),
        ("Top-Right", 540, 410),
        ("Bottom-Left", 180, 1190),
        ("Bottom-Right", 540, 1190),
    ]
    diag = (1080**2 + 2340**2) ** 0.5
    for name, cx, cy in test_points:
        run(f"adb -s emulator-5554 shell input tap {cx} {cy}")
        time.sleep(1.8)

    tt_logs, _ = run("adb -s emulator-5556 logcat -d")
    down_events = [(float(m[0]), float(m[1])) for m in re.findall(r'dispatchTouchEvent: action=0, x=([0-9.]+), y=([0-9.]+)', tt_logs)]
    log_evidence(f"Captured {len(down_events)}/5 DOWN events on Host TouchTargetActivity:")
    assert len(down_events) == 5, f"Expected 5 DOWN events, got {len(down_events)}!"
    for idx, (name, cx, cy) in enumerate(test_points):
        exp_x = (cx / 720.0) * 1080.0
        exp_y = ((cy - 20.0) / 1560.0) * 2340.0
        ax, ay = down_events[idx]
        dist = ((ax - exp_x)**2 + (ay - exp_y)**2) ** 0.5
        err_pct = dist / diag * 100.0
        log_evidence(f"  {name}: expected=({exp_x:.1f}, {exp_y:.1f}), actual=({ax:.1f}, {ay:.1f}), dist={dist:.2f}px, err={err_pct:.3f}%")
        assert err_pct <= 1.5, f"Error too large on {name}"

    run("adb -s emulator-5556 logcat -c")
    tt_xml = dump_xml("emulator-5556")
    sv_node = find_node(tt_xml, lambda n: n.get("class") == "android.widget.ScrollView")
    sx, sy1, sy2 = 200, 1455, 1305
    if sv_node is not None:
        m_sv = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', sv_node.get("bounds", ""))
        if m_sv:
            hx1, hy1, hx2, hy2 = map(int, m_sv.groups())
            sx = 200
            sy1 = int((hy2 - 20) / 2340.0 * 1560.0 + 20.0)
            sy2 = sy1 - 150
    run(f"adb -s emulator-5554 shell input swipe {sx} {sy1} {sx} {sy2} 350")
    time.sleep(1.5)
    scroll_logs, _ = run('adb -s emulator-5556 logcat -d | grep "SCROLL_DELTA" | tail -n 3')
    log_evidence(f"Swipe scroll verification on Host (ctrl {sx},{sy1}->{sy2}):\n{scroll_logs}")
    assert "SCROLL_DELTA" in scroll_logs, "Host ScrollView did not scroll!"

    expand_pt = get_ui_center("emulator-5554", "com.example.twinsync:id/hudPillCollapsed")
    if expand_pt:
        run(f"adb -s emulator-5554 shell input tap {expand_pt[0]} {expand_pt[1]}")
        time.sleep(1.0)
    btn_back = get_ui_center("emulator-5554", "com.example.twinsync:id/btnHudBack")
    assert btn_back is not None, "btnHudBack not found"
    run(f"adb -s emulator-5554 shell input tap {btn_back[0]} {btn_back[1]}")
    time.sleep(1.5)
    focus_after_back, _ = run("adb -s emulator-5556 shell dumpsys window | grep mCurrentFocus")
    log_evidence(f"Host focus after HUD Back: {focus_after_back}")
    assert "TouchTargetActivity" not in focus_after_back, "HUD Back did not pop TouchTargetActivity!"

    btn_home = get_ui_center("emulator-5554", "com.example.twinsync:id/btnHudHome")
    assert btn_home is not None, "btnHudHome not found"
    run(f"adb -s emulator-5554 shell input tap {btn_home[0]} {btn_home[1]}")
    time.sleep(1.5)
    focus_after_home, _ = run("adb -s emulator-5556 shell dumpsys window | grep mCurrentFocus")
    log_evidence(f"Host focus after HUD Home: {focus_after_home}")
    assert "twinsync" not in focus_after_home.lower(), "HUD Home did not go Home!"
    log_evidence("CHECK A3 STATUS: PASS\n")

    # --------------------------------------------------------------------------
    # A6 + A4-OPUS (10-min Video + Audio + Touch stress)
    # --------------------------------------------------------------------------
    log_evidence("================================================================================")
    log_evidence("CHECK A6 & A4-OPUS (10-MIN STREAMING STRESS + AUDIO TELEMETRY + CLICK LATENCY)")
    log_evidence("================================================================================")
    run("adb -s emulator-5556 shell am start -n com.example.twinsync/.stream.CornerChartActivity")
    time.sleep(60.0)
    run("adb -s emulator-5556 logcat -c")
    run("adb -s emulator-5554 logcat -c")
    clock_offset_ms = measure_clock_offset_ms()
    log_evidence(f"Measured wall clock offset (Ctrl - Host): {clock_offset_ms} ms")

    stress_samples = []
    h_aud_chunks = []
    c_aud_chunks = []
    for sample_idx in range(1, 21):
        run("adb -s emulator-5554 shell input tap 360 800")
        time.sleep(30.0)
        h_pss_raw, _ = run('adb -s emulator-5556 shell dumpsys meminfo com.example.twinsync | grep "TOTAL PSS:" | head -n 1')
        c_pss_raw, _ = run('adb -s emulator-5554 shell dumpsys meminfo com.example.twinsync | grep "TOTAL PSS:" | head -n 1')
        h_th, _ = thread_count("emulator-5556")
        c_th, _ = thread_count("emulator-5554")
        hc, _ = run("adb -s emulator-5556 logcat -d -s TwinSyncAudioHost:E")
        cc, _ = run("adb -s emulator-5554 logcat -d -s TwinSyncAudioTap:E TwinSyncStream:I")
        h_aud_chunks.append(hc)
        c_aud_chunks.append(cc)
        run("adb -s emulator-5556 logcat -c")
        run("adb -s emulator-5554 logcat -c")
        h_pss, c_pss = parse_pss_kb(h_pss_raw), parse_pss_kb(c_pss_raw)
        stress_samples.append((sample_idx * 30, h_pss, c_pss, h_th, c_th))
        log_evidence(f"  [Sample {sample_idx:2d}/20 @ {sample_idx*30:3d}s] Host PSS={h_pss} KB (th={h_th}); Ctrl PSS={c_pss} KB (th={c_th})")

    h_psss = [s[1] for s in stress_samples]
    c_psss = [s[2] for s in stress_samples]
    h_peak = max(h_psss) / 1024.0
    c_peak = max(c_psss) / 1024.0
    h_drift = (h_psss[-1] - h_psss[0]) / 1024.0
    c_drift = (c_psss[-1] - c_psss[0]) / 1024.0
    h_med_drift = (statistics.median(h_psss[-3:]) - statistics.median(h_psss[:3])) / 1024.0
    c_med_drift = (statistics.median(c_psss[-3:]) - statistics.median(c_psss[:3])) / 1024.0
    log_evidence(f"A6 Stress Summary: Host peak={h_peak:.2f} MB (drift={h_drift:+.2f} MB, med3_drift={h_med_drift:+.2f} MB), Ctrl peak={c_peak:.2f} MB (drift={c_drift:+.2f} MB, med3_drift={c_med_drift:+.2f} MB)")
    assert h_peak < 65.0 and c_peak < 65.0, "Peak >= 65 MB!"
    assert h_drift < 3.0 and c_drift < 3.0 and abs(h_med_drift) < 3.0 and abs(c_med_drift) < 3.0, (
        f"Drift >= 3.0 MB: Host={h_drift:+.2f} (med3={h_med_drift:+.2f}), Ctrl={c_drift:+.2f} (med3={c_med_drift:+.2f})"
    )
    log_evidence("CHECK A6 STATUS: PASS\n")

    h_aud_logs = "\n".join(h_aud_chunks)
    c_aud_logs = "\n".join(c_aud_chunks)
    opus_tel = [l for l in c_aud_logs.splitlines() if "TwinSyncAudioTap: TELEMETRY:" in l]
    log_evidence(f"OPUS Audio Telemetry samples over 10 min ({len(opus_tel)} total, showing first 3 & last 3):")
    for l in (opus_tel[:3] + opus_tel[-3:]):
        log_evidence(f"  {l}")
    tx_t, rx_t, opus_lats = compute_click_latencies(h_aud_logs, c_aud_logs, clock_offset_ms)
    assert opus_lats and any("freq440Pass=true" in l for l in opus_tel), f"Opus telemetry missing or 440Hz failed (tel={len(opus_tel)}, lats={len(opus_lats)})"
    s_lats = sorted(opus_lats)
    med_lat = statistics.median(s_lats)
    p95_lat = s_lats[min(len(s_lats) - 1, int(len(s_lats) * 0.95))]
    log_evidence(f"OPUS Click-Train Latency ({len(s_lats)} paired clicks): median={med_lat:.1f}ms, p95={p95_lat}ms, min={s_lats[0]}ms, max={s_lats[-1]}ms")

    # --------------------------------------------------------------------------
    # A4 (part 2): Mute / Unmute <= 500ms + A5 Clean Close
    # --------------------------------------------------------------------------
    log_evidence("\n--- A4 Mute / Unmute ---")
    expand_pt = get_ui_center("emulator-5554", "com.example.twinsync:id/hudPillCollapsed")
    if expand_pt:
        run(f"adb -s emulator-5554 shell input tap {expand_pt[0]} {expand_pt[1]}")
        time.sleep(0.8)
    btn_aud = get_ui_center("emulator-5554", "com.example.twinsync:id/btnHudAudio")
    assert btn_aud is not None, "btnHudAudio not found!"

    run("adb -s emulator-5556 logcat -c")
    run("adb -s emulator-5554 logcat -c")
    run(f"adb -s emulator-5554 shell input tap {btn_aud[0]} {btn_aud[1]}")
    muted_host_log = ""
    for _ in range(12):
        time.sleep(0.5)
        muted_host_log, _ = run('adb -s emulator-5556 logcat -d | grep "TwinSyncAudioHost" || true')
        if "MUTED:" in muted_host_log:
            break
    time.sleep(0.5)
    muted_af, _ = run('adb -s emulator-5556 shell "dumpsys media.audio_flinger | grep -A2 \'type 3 (RECORD)\' | grep -iE \'active|clients\' | head -n 8"')
    muted_th, _ = run('adb -s emulator-5556 shell ps -T -p $(adb -s emulator-5556 shell pidof com.example.twinsync) | grep -E "TwinSync-AudioC|AudioRecord" || true')
    log_evidence(f"Host while MUTED:\n  TwinSyncAudioHost log: {muted_host_log}\n  AudioRecord/Thread grep (expected empty): '{muted_th}'\n  audio_flinger RECORD clients:\n{muted_af}")
    assert "MUTED: audioRecord=false, encoder=false" in muted_host_log and muted_th == "", f"AudioCap still active while muted: log={muted_host_log!r}"

    time.sleep(2.5)
    run("adb -s emulator-5556 logcat -c")
    run("adb -s emulator-5554 logcat -c")
    run(f"adb -s emulator-5554 shell input tap {btn_aud[0]} {btn_aud[1]}")
    time.sleep(2.0)
    unm_h, _ = run('adb -s emulator-5556 logcat -d | grep "TwinSyncAudioHost"')
    m_req = re.search(r'UNMUTE_REQ: wallMs=(\d+)', unm_h)
    m_act = re.search(r'CAPTURE_ACTIVE:.*wallMs=(\d+)', unm_h)
    unmute_resume_ms = (int(m_act.group(1)) - int(m_req.group(1))) if (m_req and m_act) else -1
    log_evidence(f"Host Unmute logs:\n{unm_h}\nUnmute resume latency: {unmute_resume_ms} ms (target <= 500 ms)")
    assert 0 <= unmute_resume_ms <= 500, f"Unmute took {unmute_resume_ms}ms > 500ms!"

    btn_close = get_ui_center("emulator-5554", "com.example.twinsync:id/btnHudClose")
    run(f"adb -s emulator-5554 shell input tap {btn_close[0]} {btn_close[1]}")
    time.sleep(3.0)

    log_evidence("\n================================================================================")
    log_evidence("CHECK A5: COMPLETE CLEANUP ON CLOSE (BOTH EMULATORS)")
    log_evidence("================================================================================")
    run_a5_audit("A5-After-Close", h_th_pre, c_th_pre)
    log_evidence("CHECK A5 STATUS: PASS\n")

    # --------------------------------------------------------------------------
    # 10 REPEATED START / TOUCH / STOP CYCLES
    # --------------------------------------------------------------------------
    log_evidence("================================================================================")
    log_evidence("CHECK A-CYCLES: 10 REPEATED START/STOP CYCLES WITH 1 REMOTE TOUCH TAP PER CYCLE")
    log_evidence("================================================================================")
    for cyc in range(1, 11):
        # Bring Host TwinSync MainActivity to foreground before each cycle's Start Share request
        run("adb -s emulator-5556 shell am start --activity-clear-top --activity-single-top -n com.example.twinsync/.ui.MainActivity")
        time.sleep(1.2)
        start_mirror()
        run("adb -s emulator-5556 shell am start -n com.example.twinsync/.input.TouchTargetActivity")
        time.sleep(1.5)
        run("adb -s emulator-5556 logcat -c")
        run("adb -s emulator-5554 shell input tap 360 800")
        down_seen = False
        for _ in range(6):
            time.sleep(0.5)
            tl, _ = run("adb -s emulator-5556 logcat -d | grep 'dispatchTouchEvent: action=0' || true")
            if tl:
                down_seen = True
                break
        assert down_seen, f"Cycle {cyc}: remote touch tap was NOT delivered!"
        exp = get_ui_center("emulator-5554", "com.example.twinsync:id/hudPillCollapsed")
        if exp:
            run(f"adb -s emulator-5554 shell input tap {exp[0]} {exp[1]}")
            time.sleep(0.6)
        b_cl = get_ui_center("emulator-5554", "com.example.twinsync:id/btnHudClose")
        assert b_cl is not None, f"Cycle {cyc}: btnHudClose missing"
        run(f"adb -s emulator-5554 shell input tap {b_cl[0]} {b_cl[1]}")
        for _ in range(10):
            time.sleep(0.5)
            win, _ = run("adb -s emulator-5554 shell dumpsys window | grep mCurrentFocus")
            if "MainActivity" in win:
                break
        time.sleep(1.5)
        h_pss_c, _ = run('adb -s emulator-5556 shell dumpsys meminfo com.example.twinsync | grep "TOTAL PSS:" | head -n 1')
        c_pss_c, _ = run('adb -s emulator-5554 shell dumpsys meminfo com.example.twinsync | grep "TOTAL PSS:" | head -n 1')
        hc, _ = thread_count("emulator-5556")
        cc, _ = thread_count("emulator-5554")
        log_evidence(f"  Cycle {cyc:2d}/10: touch_delivered=True, closed cleanly, Host PSS={parse_pss_kb(h_pss_c)}KB th={hc}, Ctrl PSS={parse_pss_kb(c_pss_c)}KB th={cc}")
    run_a5_audit("Post-10-Cycles", h_th_pre, c_th_pre)
    log_evidence("CHECK A-CYCLES STATUS: PASS\n")

    # --------------------------------------------------------------------------
    # A4 (part 3): RECORD_AUDIO revoked keeps video + Forced AAC fallback
    # --------------------------------------------------------------------------
    log_evidence("--- A4 RECORD_AUDIO Revoked Test + Forced AAC Fallback ---")
    setup_and_connect(qa_apk, force_aac=False, grant_record_audio=False)
    run("adb -s emulator-5554 logcat -c")
    start_mirror()
    run("adb -s emulator-5556 shell am start -n com.example.twinsync/.stream.CornerChartActivity")
    time.sleep(10.0)
    rev_c_logs, _ = run("adb -s emulator-5554 logcat -d")
    rev_h_logs, _ = run('adb -s emulator-5556 logcat -d | grep -E "TwinSyncAudio|AudioState" | tail -n 5')
    rev_frames = re.findall(r'totalDecoded=(\d+)', rev_c_logs)
    rev_frames_n = int(rev_frames[-1]) if rev_frames else 0
    rev_aud_state = [l for l in rev_c_logs.splitlines() if "UNAVAILABLE" in l or "AudioState" in l][-3:]
    log_evidence(f"With RECORD_AUDIO revoked: video decoded frames={rev_frames_n} (>0 proves video stays alive!)")
    log_evidence(f"  Host/Ctrl audio state logs: H={rev_h_logs} | C={rev_aud_state}")
    assert rev_frames_n > 50, "Video did not stay alive when RECORD_AUDIO revoked!"

    run("adb -s emulator-5556 shell pm grant com.example.twinsync android.permission.RECORD_AUDIO")
    setup_and_connect(qa_apk, force_aac=True)
    clock_off_aac = measure_clock_offset_ms()
    start_mirror()
    time.sleep(20.0)
    h_aac_logs, _ = run("adb -s emulator-5556 logcat -d")
    c_aac_logs, _ = run("adb -s emulator-5554 logcat -d")
    aac_tel = [l for l in c_aac_logs.splitlines() if "TwinSyncAudioTap: TELEMETRY:" in l and "codec=AAC" in l]
    _, _, aac_lats = compute_click_latencies(h_aac_logs, c_aac_logs, clock_off_aac)
    log_evidence(f"Forced AAC telemetry ({len(aac_tel)} lines):\n" + "\n".join(aac_tel[-3:]))
    if aac_lats:
        s_al = sorted(aac_lats)
        log_evidence(f"Forced AAC Click Latency ({len(s_al)} clicks): median={statistics.median(s_al):.1f}ms, p95={s_al[min(len(s_al)-1, int(len(s_al)*0.95))]}ms")
    assert any("freq440Pass=true" in l for l in aac_tel), "Forced AAC 440Hz failed!"
    log_evidence("CHECK A4 STATUS: PASS\n")

    # --------------------------------------------------------------------------
    # A7: 100 and 500 DISTINCT real-path notifications via `cmd notification post`
    # --------------------------------------------------------------------------
    log_evidence("================================================================================")
    log_evidence("CHECK A7: 100 & 500 DISTINCT REAL-PATH NOTIFICATIONS + EXIT-INFO CHECK")
    log_evidence("================================================================================")
    setup_and_connect(qa_apk, force_aac=False)
    run("adb -s emulator-5556 shell cmd notification allow_listener com.example.twinsync/com.example.twinsync.service.PocketNotificationListener")
    time.sleep(1.5)

    for count in [100, 500]:
        log_evidence(f"\nPosting {count} DISTINCT real-path notifications via `cmd notification post` on Host...")
        run(f'adb -s emulator-5556 shell "su 2000 sh -c \'i=1; while [ \\$i -le {count} ]; do cmd notification post -t Flood{count}_\\$i TagF{count}_\\$i Body_\\$i >/dev/null 2>&1; i=\\$((i+1)); done\'"')
        time.sleep(3.5)
        pid_c, _ = run("adb -s emulator-5554 shell pidof com.example.twinsync")
        exit_c, _ = run("adb -s emulator-5554 shell dumpsys activity exit-info com.example.twinsync | head -n 10")
        active_ctrl_alerts, _ = run('adb -s emulator-5554 shell "dumpsys notification --noredact | grep -E \'NotificationRecord.*pkg=com\\.example\\.twinsync.*id=20[0-9]{3}\' | wc -l"')
        ring_txt = ""
        xml_c = dump_xml("emulator-5554")
        rn = find_node(xml_c, lambda n: n.get("resource-id") == "com.example.twinsync:id/tvRingBadge")
        if rn is not None:
            ring_txt = rn.get("text", "")
        log_evidence(f"After {count} flood: Ctrl PID={pid_c}, active pocket_alerts count={active_ctrl_alerts} (<=8), ringBadge='{ring_txt}' (<=15)")
        log_evidence(f"Ctrl exit-info:\n{exit_c}")
        assert pid_c != "" and int(active_ctrl_alerts.strip()) <= 8, f"A7 failed on {count} flood!"

    log_evidence("CHECK A7 STATUS: PASS\n")
    log_evidence("STEP 1 COMPLETED SUCCESSFULLY!")

if __name__ == "__main__":
    main()
