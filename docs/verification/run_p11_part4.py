#!/usr/bin/env python3
"""
PART 4 Acceptance: Reverse Direction (Tecno_Sim Host API 31 720x1600 lowRam -> S23_Sim Ctrl API 34 1080x2340)
  1. Background heads-up consent notification + API 31 MediaProjection consent
  2. 4-corner Portrait & Landscape aspect check (<= 1% error, #18181B bars)
  3. 5-point Touch accuracy (<= 1.5% diag) + Scroll Swipe + HUD Pill Back & Home
  4. Reverse Audio (ToneSource 440 Hz within 2%, click-train latency)
  5. Close cleanup on both emulators + PSS
  6. Reverse CLEAN 60s + HOME_WIFI_BAD 120s quality benchmarks
"""

import os
import re
import statistics
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

import numpy as np
from PIL import Image

sys.path.insert(0, os.path.dirname(__file__))
import netshim  # noqa: E402
import run_p11_part1_baseline as p1  # noqa: E402

HOST_S = p1.CTRL_DEFAULT   # emulator-5554 (Tecno_Sim API 31 720x1600)
CTRL_S = p1.HOST_DEFAULT   # emulator-5556 (S23_Sim API 34 1080x2340)
LOG = p1.log_ev
run = p1.run


def parse_pss_kb(out):
    m = re.search(r"TOTAL PSS:\s+(\d+)", out)
    return int(m.group(1)) if m else 0


def measure_clock_offset_ms(host_serial, ctrl_serial):
    offsets = []
    for _ in range(3):
        p_h = subprocess.Popen(f"adb -s {host_serial} shell date +%s%3N", shell=True, stdout=subprocess.PIPE, text=True)
        p_c = subprocess.Popen(f"adb -s {ctrl_serial} shell date +%s%3N", shell=True, stdout=subprocess.PIPE, text=True)
        h_out, _ = p_h.communicate()
        c_out, _ = p_c.communicate()
        try:
            offsets.append(int(c_out.strip()) - int(h_out.strip()))
        except Exception:
            pass
    return int(statistics.median(offsets)) if offsets else 0


def find_node(xml_str, pred):
    try:
        tree = ET.fromstring(xml_str)
        for n in tree.iter("node"):
            if pred(n):
                return n
    except Exception:
        pass
    return None


def bounds_center(node):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    if not m:
        return None
    x1, y1, x2, y2 = map(int, m.groups())
    return (x1 + x2) // 2, (y1 + y2) // 2


def run_reverse_functional_and_audio():
    LOG("\n================================================================================")
    LOG("PART 4A: REVERSE DIRECTION FUNCTIONAL + HEADS-UP CONSENT + CORNERS + TOUCH + AUDIO + CLEANUP")
    LOG(f"Host={HOST_S} (Tecno_Sim API 31 720x1600) -> Ctrl={CTRL_S} (S23_Sim API 34 1080x2340)")
    LOG("================================================================================")

    p1.setup_bridge_and_install(HOST_S, CTRL_S, install=True)
    shim = netshim.NetShim(profile_name="CLEAN", stats_out="docs/verification/p4_rev_func_shim.jsonl")
    shim.start()
    time.sleep(0.5)
    try:
        assert p1.connect_pair_via_proxy(HOST_S, CTRL_S, tone_source=True), "Reverse pairing failed!"

        # Snapshot pre-stream thread counts on both
        h_th_pre = len(run(f"adb -s {HOST_S} shell ps -T -p $(adb -s {HOST_S} shell pidof com.example.twinsync)")[0].splitlines()) - 1
        c_th_pre = len(run(f"adb -s {CTRL_S} shell ps -T -p $(adb -s {CTRL_S} shell pidof com.example.twinsync)")[0].splitlines()) - 1

        # 1. Background Host (Tecno_Sim -> Home) and trigger Mirror from S23_Sim Ctrl -> Heads-up consent notification
        run(f"adb -s {HOST_S} shell input keyevent KEYCODE_HOME")
        time.sleep(1.5)
        btn_start = p1.find_center(p1.dump_xml(CTRL_S), "com.example.twinsync:id/btnStartShare")
        assert btn_start is not None, "btnStartShare not found on S23_Sim Ctrl"
        run(f"adb -s {CTRL_S} shell input tap {btn_start[0]} {btn_start[1]}")

        consent_notif_seen = False
        for _ in range(8):
            time.sleep(0.7)
            notifs, _ = run(f'adb -s {HOST_S} shell "dumpsys notification --noredact | grep -iE \'Screen share requested|Tap to allow\' || true"')
            if "Screen share requested" in notifs or "Tap to allow" in notifs:
                consent_notif_seen = True
                break
        LOG(f"Background Host API 31 consent notification posted: {consent_notif_seen}")
        assert consent_notif_seen, "Consent notification did not appear when Host backgrounded!"

        # Open notification shade on Tecno_Sim and tap consent notification -> MediaProjection dialog
        run(f"adb -s {HOST_S} shell cmd statusbar expand-notifications")
        time.sleep(1.2)
        shade_xml = p1.dump_xml(HOST_S)
        notif_node = find_node(shade_xml, lambda n: "Screen share requested" in (n.get("text") or "") or "Tap to allow" in (n.get("text") or ""))
        assert notif_node is not None, "Consent notification not found in shade XML!"
        nc = bounds_center(notif_node)
        run(f"adb -s {HOST_S} shell input tap {nc[0]} {nc[1]}")
        time.sleep(1.0)
        run(f"adb -s {HOST_S} shell cmd statusbar collapse")
        time.sleep(0.8)

        approved = False
        for _ in range(10):
            time.sleep(0.7)
            h_xml = p1.dump_xml(HOST_S)
            allow_node = find_node(h_xml, lambda n: n.get("resource-id") == "android:id/button1" or (n.get("text") or "").lower() in ("start now", "allow"))
            if allow_node is not None:
                ac = bounds_center(allow_node)
                run(f"adb -s {HOST_S} shell input tap {ac[0]} {ac[1]}")
                approved = True
                break
            focus_h, _ = run(f"adb -s {HOST_S} shell dumpsys window | grep mCurrentFocus")
            if "MediaProjectionPermissionActivity" in focus_h:
                run(f"adb -s {HOST_S} shell service call statusbar 2")
                time.sleep(0.4)
                run(f"adb -s {HOST_S} shell input tap 590 1038")
                approved = True
                break
        assert approved, "API 31 MediaProjection consent dialog button1 not found!"

        mirror_open = False
        for _ in range(15):
            time.sleep(0.8)
            win, _ = run(f"adb -s {CTRL_S} shell dumpsys window | grep mCurrentFocus")
            if "MirrorActivity" in win:
                mirror_open = True
                break
        assert mirror_open, "MirrorActivity did not open on S23_Sim Ctrl!"

        # Capture TwinSyncLadder before clearing logs for audio tap
        h_lad, _ = run(f'adb -s {HOST_S} logcat -d | grep "TwinSyncLadder" || true')
        c_lad, _ = run(f'adb -s {CTRL_S} logcat -d | grep "TwinSyncLadder" || true')
        LOG(f"Reverse Ladder logs: H={h_lad.splitlines()[:2]} | C={c_lad.splitlines()[:2]}")

        # Let stream & audio stabilize for 15s (captures audio telemetry + clicks too)
        clock_off = measure_clock_offset_ms(HOST_S, CTRL_S)
        run(f"adb -s {HOST_S} shell am start -n com.example.twinsync/.stream.CornerChartActivity")
        run(f"adb -s {HOST_S} logcat -c")
        run(f"adb -s {CTRL_S} logcat -c")
        time.sleep(15.0)
        h_aud, _ = run(f"adb -s {HOST_S} logcat -d -s TwinSyncAudioHost:E")
        c_aud, _ = run(f"adb -s {CTRL_S} logcat -d -s TwinSyncAudioTap:E")

        # 2. Collapse HUD on S23_Sim Ctrl and verify 4-corner Portrait & Landscape
        col_pt = p1.find_center(p1.dump_xml(CTRL_S), "com.example.twinsync:id/btnHudCollapse")
        if col_pt:
            run(f"adb -s {CTRL_S} shell input tap {col_pt[0]} {col_pt[1]}")
            time.sleep(1.0)

        p_png = "docs/verification/p4_rev_corner_portrait.png"
        assert p1.cap_png(CTRL_S, p_png), "Failed portrait screencap"
        arr_p = np.array(Image.open(p_png))
        # Exclude HUD collapsed pill area at bottom (y > 1900) which may have a red dot/indicator
        hud_mask = np.ones(arr_p.shape[:2], dtype=bool)
        hud_mask[1900:, :] = False
        is_red_p = hud_mask & (arr_p[:, :, 0] > 180) & (arr_p[:, :, 1] < 70) & (arr_p[:, :, 2] < 70)
        is_green_p = hud_mask & (arr_p[:, :, 0] < 70) & (arr_p[:, :, 1] > 180) & (arr_p[:, :, 2] < 70)
        is_blue_p = (arr_p[:, :, 0] < 70) & (arr_p[:, :, 1] < 70) & (arr_p[:, :, 2] > 180)
        is_yellow_p = (arr_p[:, :, 0] > 180) & (arr_p[:, :, 1] > 180) & (arr_p[:, :, 2] < 70)
        is_bar_p = (np.abs(arr_p[:, :, 0].astype(int) - 24) <= 6) & (np.abs(arr_p[:, :, 1].astype(int) - 24) <= 6) & (np.abs(arr_p[:, :, 2].astype(int) - 27) <= 6)
        xs_nb = np.where(np.mean(~is_bar_p[:1900, :], axis=0) > 0.15)[0]
        ys_nb = np.where(np.mean(~is_bar_p[:, :], axis=1) > 0.15)[0]
        xmin_p, xmax_p, ymin_p, ymax_p = int(xs_nb[0]), int(xs_nb[-1]), int(ys_nb[0]), int(ys_nb[-1])
        w_p, h_p = xmax_p - xmin_p + 1, ymax_p - ymin_p + 1
        aspect_p = h_p / float(w_p)
        exp_aspect = 1600.0 / 720.0
        err_p = abs(aspect_p - exp_aspect) / exp_aspect * 100.0
        bar_l = arr_p[1170, max(0, xmin_p // 2)][:3].tolist()
        bar_r = arr_p[1170, min(1079, (xmax_p + 1080) // 2)][:3].tolist()
        LOG(f"Reverse Portrait corners: x=[{xmin_p},{xmax_p}] y=[{ymin_p},{ymax_p}] {w_p}x{h_p} aspect={aspect_p:.4f} exp={exp_aspect:.4f} err={err_p:.2f}% bars L={bar_l} R={bar_r}")
        assert err_p <= 1.0 and min(is_red_p.sum(), is_green_p.sum(), is_blue_p.sum(), is_yellow_p.sum()) > 1000
        assert bar_l == [24, 24, 27] and bar_r == [24, 24, 27], f"Expected #18181B side bars, got {bar_l}/{bar_r}"

        # Landscape rotation on Tecno_Sim Host -> S23_Sim Ctrl
        run(f"adb -s {HOST_S} shell settings put system accelerometer_rotation 0")
        run(f"adb -s {HOST_S} shell settings put system user_rotation 1")
        l_png = "docs/verification/p4_rev_corner_landscape.png"
        arr_l = None
        for _ in range(10):
            time.sleep(1.0)
            if p1.cap_png(CTRL_S, l_png):
                tmp = np.array(Image.open(l_png))
                hm = np.ones(tmp.shape[:2], dtype=bool)
                hm[1900:, :] = False
                ir = hm & (tmp[:, :, 0] > 180) & (tmp[:, :, 1] < 70) & (tmp[:, :, 2] < 70)
                ig = hm & (tmp[:, :, 0] < 70) & (tmp[:, :, 1] > 180) & (tmp[:, :, 2] < 70)
                ib = hm & (tmp[:, :, 0] < 70) & (tmp[:, :, 1] < 70) & (tmp[:, :, 2] > 180)
                iy = hm & (tmp[:, :, 0] > 180) & (tmp[:, :, 1] > 180) & (tmp[:, :, 2] < 70)
                if min(ir.sum(), ig.sum(), ib.sum(), iy.sum()) > 1000:
                    cy_t, cx_t = np.where(ir | ig | ib | iy)
                    if (cx_t.max() - cx_t.min()) > (cy_t.max() - cy_t.min()):
                        arr_l, is_red_l, is_green_l, is_blue_l, is_yellow_l = tmp, ir, ig, ib, iy
                        break
        assert arr_l is not None, "Landscape corner frame not observed!"
        is_bar_l = (np.abs(arr_l[:, :, 0].astype(int) - 24) <= 6) & (np.abs(arr_l[:, :, 1].astype(int) - 24) <= 6) & (np.abs(arr_l[:, :, 2].astype(int) - 27) <= 6)
        xs_l = np.where(np.mean(~is_bar_l[:1900, :], axis=0) > 0.15)[0]
        ys_l = np.where(np.mean(~is_bar_l[:1900, :], axis=1) > 0.15)[0]
        xmin_l, xmax_l, ymin_l, ymax_l = int(xs_l[0]), int(xs_l[-1]), int(ys_l[0]), int(ys_l[-1])
        w_l, h_l = xmax_l - xmin_l + 1, ymax_l - ymin_l + 1
        aspect_l = w_l / float(h_l)
        err_l = abs(aspect_l - exp_aspect) / exp_aspect * 100.0
        bar_top = arr_l[max(0, ymin_l // 2), 540][:3].tolist()
        bar_bot = arr_l[min(2339, (ymax_l + 2340) // 2), 540][:3].tolist()
        LOG(f"Reverse Landscape corners: x=[{xmin_l},{xmax_l}] y=[{ymin_l},{ymax_l}] {w_l}x{h_l} aspect={aspect_l:.4f} exp={exp_aspect:.4f} err={err_l:.2f}% bars top={bar_top} bot={bar_bot}")
        assert err_l <= 1.0 and bar_top == [24, 24, 27] and bar_bot == [24, 24, 27]

        run(f"adb -s {HOST_S} shell settings put system user_rotation 0")
        run(f"adb -s {HOST_S} shell settings put system accelerometer_rotation 1")
        time.sleep(3.5)

        # 3. Touch 5 points + Scroll Swipe + HUD Pill Back/Home on Tecno_Sim Host
        run(f"adb -s {HOST_S} shell am start -n com.example.twinsync/.input.TouchTargetActivity")
        time.sleep(2.5)
        run(f"adb -s {HOST_S} logcat -c")
        vx1, vx2, vy1, vy2 = xmin_p, xmin_p + w_p, ymin_p, ymin_p + h_p
        test_pts = [
            ("Center", (vx1 + vx2) // 2, (vy1 + vy2) // 2),
            ("Top-Left", vx1 + w_p // 4, vy1 + h_p // 4),
            ("Top-Right", vx1 + (3 * w_p) // 4, vy1 + h_p // 4),
            ("Bottom-Left", vx1 + w_p // 4, vy1 + (3 * h_p) // 4),
            ("Bottom-Right", vx1 + (3 * w_p) // 4, vy1 + (3 * h_p) // 4),
        ]
        for _, cx, cy in test_pts:
            run(f"adb -s {CTRL_S} shell input tap {cx} {cy}")
            time.sleep(1.2)
        tt_logs, _ = run(f"adb -s {HOST_S} logcat -d")
        down_events = [(float(m[0]), float(m[1])) for m in re.findall(r"dispatchTouchEvent: action=0, x=([0-9.]+), y=([0-9.]+)", tt_logs)]
        assert len(down_events) == 5, f"Expected 5 DOWN events on reverse Host, got {len(down_events)}"
        diag_h = (720**2 + 1600**2) ** 0.5
        for idx, (name, cx, cy) in enumerate(test_pts):
            exp_x = ((cx - vx1) / float(w_p)) * 720.0
            exp_y = ((cy - vy1) / float(h_p)) * 1600.0
            ax, ay = down_events[idx]
            dist = ((ax - exp_x)**2 + (ay - exp_y)**2) ** 0.5
            err_t = dist / diag_h * 100.0
            LOG(f"  Reverse Touch {name}: exp=({exp_x:.1f},{exp_y:.1f}) act=({ax:.1f},{ay:.1f}) err={err_t:.3f}%")
            assert err_t <= 1.5, f"Reverse touch error too big on {name}: {err_t:.3f}%"

        # Scroll swipe inside ScrollView on Tecno_Sim Host (mapped cleanly to S23_Sim Ctrl)
        run(f"adb -s {HOST_S} logcat -c")
        sv_node = find_node(p1.dump_xml(HOST_S), lambda n: n.get("class") == "android.widget.ScrollView")
        sx_c, sy1_c, sy2_c = vx1 + w_p // 3, vy1 + int(h_p * 0.90), vy1 + int(h_p * 0.78)
        if sv_node is not None:
            m_sv = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", sv_node.get("bounds", ""))
            if m_sv:
                _, hy1, _, hy2 = map(int, m_sv.groups())
                sy1_c = int((hy2 - 20) / 1600.0 * h_p + vy1)
                sy2_c = sy1_c - int(150.0 / 1600.0 * h_p)
        run(f"adb -s {CTRL_S} shell input swipe {sx_c} {sy1_c} {sx_c} {sy2_c} 350")
        time.sleep(1.5)
        scr_logs, _ = run(f'adb -s {HOST_S} logcat -d | grep "SCROLL_DELTA" | tail -n 2')
        LOG(f"Reverse Scroll swipe result: {scr_logs}")
        assert "SCROLL_DELTA" in scr_logs, "Reverse Host ScrollView did not scroll!"

        # Expand HUD -> Back + Home
        exp_pt = p1.find_center(p1.dump_xml(CTRL_S), "com.example.twinsync:id/hudPillCollapsed")
        if exp_pt:
            run(f"adb -s {CTRL_S} shell input tap {exp_pt[0]} {exp_pt[1]}")
            time.sleep(0.8)
        btn_back = p1.find_center(p1.dump_xml(CTRL_S), "com.example.twinsync:id/btnHudBack")
        assert btn_back is not None
        run(f"adb -s {CTRL_S} shell input tap {btn_back[0]} {btn_back[1]}")
        time.sleep(1.2)
        focus_back, _ = run(f"adb -s {HOST_S} shell dumpsys window | grep mCurrentFocus")
        assert "TouchTargetActivity" not in focus_back, f"Reverse Back failed: {focus_back}"
        btn_home = p1.find_center(p1.dump_xml(CTRL_S), "com.example.twinsync:id/btnHudHome")
        assert btn_home is not None
        run(f"adb -s {CTRL_S} shell input tap {btn_home[0]} {btn_home[1]}")
        time.sleep(1.2)
        focus_home, _ = run(f"adb -s {HOST_S} shell dumpsys window | grep mCurrentFocus")
        assert "twinsync" not in focus_home.lower(), f"Reverse Home failed: {focus_home}"
        LOG("Reverse HUD Back/Home verified: PASS")

        # 4. Reverse Audio Check
        aud_tel = [l for l in c_aud.splitlines() if "TwinSyncAudioTap: TELEMETRY:" in l]
        tx_times = [int(m) for m in re.findall(r"CLICK_TX wallMs=(\d+)", h_aud)]
        rx_times = [int(m) for m in re.findall(r"CLICK_RX wallMs=(\d+)", c_aud)]
        lats = []
        j = 0
        for tx in tx_times:
            t_adj = tx + clock_off
            while j < len(rx_times) and rx_times[j] < t_adj - 50:
                j += 1
            if j < len(rx_times) and 0 <= rx_times[j] - t_adj <= 1000:
                lats.append(rx_times[j] - t_adj)
                j += 1
        LOG(f"Reverse Audio Telemetry lines ({len(aud_tel)}), tail={aud_tel[-2:]}")
        if lats:
            s_lats = sorted(lats)
            LOG(f"Reverse Audio Click Latency ({len(s_lats)} clicks): median={statistics.median(s_lats):.1f}ms, p95={s_lats[int(len(s_lats)*0.95)]}ms")
        assert any("freq440Pass=true" in l for l in aud_tel), "Reverse 440Hz ToneSource failed!"

        # 5. Close & Verify Cleanup + PSS on BOTH emulators
        h_pss_stream = parse_pss_kb(run(f'adb -s {HOST_S} shell dumpsys meminfo com.example.twinsync | grep "TOTAL PSS:" | head -n 1')[0])
        c_pss_stream = parse_pss_kb(run(f'adb -s {CTRL_S} shell dumpsys meminfo com.example.twinsync | grep "TOTAL PSS:" | head -n 1')[0])
        btn_close = p1.find_center(p1.dump_xml(CTRL_S), "com.example.twinsync:id/btnHudClose")
        assert btn_close is not None
        run(f"adb -s {CTRL_S} shell input tap {btn_close[0]} {btn_close[1]}")
        time.sleep(2.5)
        h_pss_post = parse_pss_kb(run(f'adb -s {HOST_S} shell dumpsys meminfo com.example.twinsync | grep "TOTAL PSS:" | head -n 1')[0])
        c_pss_post = parse_pss_kb(run(f'adb -s {CTRL_S} shell dumpsys meminfo com.example.twinsync | grep "TOTAL PSS:" | head -n 1')[0])
        vd_leak, _ = run(f'adb -s {HOST_S} shell "dumpsys display | grep TwinSync || true"')
        proj_leak, _ = run(f"adb -s {HOST_S} shell dumpsys media_projection")
        wl_leak, _ = run(f'adb -s {HOST_S} shell "dumpsys power | grep \'Wake Locks\' -A 10 | grep TwinSync || true"')
        notif_h, _ = run(f'adb -s {HOST_S} shell "dumpsys notification --noredact | grep -iE \'Sharing screen|ScreenShareService\' || true"')
        h_uid, _ = run(f"adb -s {HOST_S} shell stat -c %u /data/data/com.example.twinsync")
        c_uid, _ = run(f"adb -s {CTRL_S} shell stat -c %u /data/data/com.example.twinsync")
        udp_h, _ = run(f'adb -s {HOST_S} shell "cat /proc/net/udp /proc/net/udp6 | grep -w {h_uid} || true"')
        udp_c, _ = run(f'adb -s {CTRL_S} shell "cat /proc/net/udp /proc/net/udp6 | grep -w {c_uid} || true"')
        h_th_post = run(f"adb -s {HOST_S} shell ps -T -p $(adb -s {HOST_S} shell pidof com.example.twinsync)")[0].splitlines()[1:]
        c_th_post = run(f"adb -s {CTRL_S} shell ps -T -p $(adb -s {CTRL_S} shell pidof com.example.twinsync)")[0].splitlines()[1:]
        h_left = [l.split()[-1] for l in h_th_post if any(k in l for k in ("TwinSync", "ToneSource", "AudioRecord", "AudioTrack"))]
        c_left = [l.split()[-1] for l in c_th_post if any(k in l for k in ("TwinSync", "AudioRecord", "AudioTrack"))]
        LOG(f"Reverse PSS (KB): Host(Tecno_Sim) stream={h_pss_stream} ({h_pss_stream/1024:.1f}MB) post={h_pss_post} | Ctrl(S23_Sim) stream={c_pss_stream} ({c_pss_stream/1024:.1f}MB) post={c_pss_post}")
        LOG(f"Reverse Cleanup: VD='{vd_leak}', proj='{proj_leak.strip()}', WL='{wl_leak}', notifH='{notif_h}', udpH='{udp_h}', udpC='{udp_c}', thDeltaH={len(h_th_post)-h_th_pre}, thDeltaC={len(c_th_post)-c_th_pre}, workerLeft=H:{h_left}/C:{c_left}")
        assert vd_leak == "" and "null" in proj_leak and wl_leak == "" and udp_h == "" and udp_c == "" and not h_left and not c_left
        LOG("PART 4A STATUS: PASS")
    finally:
        shim.stop()


def main():
    LOG("\n================================================================================")
    LOG("PART 4 ACCEPTANCE: REVERSE DIRECTION (Tecno_Sim -> S23_Sim)")
    LOG(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    LOG("================================================================================")
    run_reverse_functional_and_audio()
    res_clean = p1.run_profile_session("Part4B Reverse CLEAN 60s", "CLEAN", 60, HOST_S, CTRL_S, "p4_rev_clean")
    res_bad = p1.run_profile_session("Part4B Reverse HOME_WIFI_BAD 120s", "HOME_WIFI_BAD", 120, HOST_S, CTRL_S, "p4_rev_bad")
    passed = (
        res_clean is not None
        and res_clean["ticks"] >= 50
        and res_clean["ctrl_loss_pct_avg"] <= 1.0
        and res_clean["ssim_mean"] >= 0.78
        and res_bad is not None
        and res_bad["ticks"] >= 100
        and res_bad["avg_fps"] >= 2.5
        and res_bad["link_lost_events"] == 0
        and res_bad["reconnecting_overlay_hits"] == 0
        and res_bad["ssim_mean"] >= 0.78
    )
    LOG(f"CHECK PART 4 (REVERSE) STATUS: {'PASS' if passed else 'FAIL'}")
    assert passed, "Reverse Part 4 thresholds failed!"


if __name__ == "__main__":
    main()
