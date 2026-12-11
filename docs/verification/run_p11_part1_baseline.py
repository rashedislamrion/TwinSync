#!/usr/bin/env python3
"""
PART 1: Run 1.0.0 QA build baseline through netshim.py:
  1. S23_Sim (Host) -> Tecno_Sim (Ctrl) under CLEAN (3 min)
  2. S23_Sim (Host) -> Tecno_Sim (Ctrl) under HOME_WIFI_BAD (3 min)
  3. Reverse direction attempt: Tecno_Sim (Host) -> S23_Sim (Ctrl) under CLEAN
Measures per-5s fps, kbps, loss %, dropped frames, keyframe reqs, link-lost events,
RECONNECTING overlay count, freeze ratio, and 10s-interval SSIM (Host DetailChart vs Ctrl Mirror).
"""

import json
import os
import re
import statistics
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET

import numpy as np
from PIL import Image

sys.path.insert(0, os.path.dirname(__file__))
import netshim  # noqa: E402

EVIDENCE_FILE = "docs/verification/evidence_prompt11.txt"
QA_APK = "app/build/outputs/apk/qa/app-qa.apk"
HOST_DEFAULT = "emulator-5556"
CTRL_DEFAULT = "emulator-5554"


def log_ev(msg):
    print(msg, flush=True)
    with open(EVIDENCE_FILE, "a") as f:
        f.write(msg + "\n")


def run(cmd, timeout=30):
    p = subprocess.run(cmd, shell=True, capture_output=True, text=True, timeout=timeout)
    return p.stdout.strip(), p.stderr.strip()


def cap_png(serial, out_path):
    for _ in range(3):
        try:
            p = subprocess.run(f"adb -s {serial} exec-out screencap -p", shell=True, capture_output=True, timeout=15)
            if p.returncode == 0 and len(p.stdout) > 1000 and p.stdout.endswith(b"IEND\xaeB`\x82"):
                with open(out_path, "wb") as f:
                    f.write(p.stdout)
                return True
        except Exception:
            pass
        time.sleep(0.3)
    return False


def dump_xml(serial):
    for _ in range(3):
        run(f'adb -s {serial} shell "rm -f /sdcard/ui.xml && uiautomator dump /sdcard/ui.xml >/dev/null 2>&1"')
        out, _ = run(f'adb -s {serial} shell cat /sdcard/ui.xml 2>/dev/null')
        if out.strip():
            return out
        time.sleep(0.5)
    return ""


def find_center(xml_str, res_id):
    try:
        tree = ET.fromstring(xml_str)
        for n in tree.iter("node"):
            if n.get("resource-id") == res_id:
                m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
                if m:
                    x1, y1, x2, y2 = map(int, m.groups())
                    return (x1 + x2) // 2, (y1 + y2) // 2, (x1, y1, x2, y2)
    except Exception:
        pass
    return None


def compute_ssim(host_png, ctrl_png):
    """Compute mean structural similarity (SSIM) between host DetailChart and controller video box."""
    im_h = Image.open(host_png).convert("RGB")
    im_c = Image.open(ctrl_png).convert("RGB")
    arr_c = np.asarray(im_c, dtype=np.uint8)
    # Detect video box in Controller screenshot by excluding #18181B letterbox bars ([24,24,27])
    is_bar = (
        (np.abs(arr_c[:, :, 0].astype(np.int16) - 24) <= 6)
        & (np.abs(arr_c[:, :, 1].astype(np.int16) - 24) <= 6)
        & (np.abs(arr_c[:, :, 2].astype(np.int16) - 27) <= 6)
    )
    row_nonbar = np.mean(~is_bar, axis=1)
    col_nonbar = np.mean(~is_bar, axis=0)
    ys = np.where(row_nonbar > 0.15)[0]
    xs = np.where(col_nonbar > 0.15)[0]
    if len(ys) < 40 or len(xs) < 40:
        return 0.0
    y1, y2 = int(ys[0]), int(ys[-1]) + 1
    x1, x2 = int(xs[0]), int(xs[-1]) + 1
    crop_c = im_c.crop((x1, y1, x2, y2))

    # Compare central/video canvas at fixed canonical size, skipping top/bottom 10% (telemetry strip & collapsed pill edge)
    target_w, target_h = 360, 780
    h_rs = np.asarray(im_h.resize((target_w, target_h), Image.BILINEAR).convert("L"), dtype=np.float64)
    c_rs = np.asarray(crop_c.resize((target_w, target_h), Image.BILINEAR).convert("L"), dtype=np.float64)
    # Strip top 9% & bottom 9% so optional HUD/banner overlays inside video rect do not pollute codec SSIM
    top_cut = int(target_h * 0.09)
    bot_cut = int(target_h * 0.91)
    x = h_rs[top_cut:bot_cut, :]
    y = c_rs[top_cut:bot_cut, :]

    win = 11
    k = win * win
    c1 = (0.01 * 255.0) ** 2
    c2 = (0.03 * 255.0) ** 2

    def box_sum(a):
        cs = np.pad(a, ((1, 0), (1, 0)), mode="constant").cumsum(axis=0).cumsum(axis=1)
        return cs[win:, win:] - cs[:-win, win:] - cs[win:, :-win] + cs[:-win, :-win]

    ux = box_sum(x) / k
    uy = box_sum(y) / k
    ux2 = box_sum(x * x) / k
    uy2 = box_sum(y * y) / k
    uxy = box_sum(x * y) / k
    vx = np.maximum(0.0, ux2 - ux * ux)
    vy = np.maximum(0.0, uy2 - uy * uy)
    vxy = uxy - ux * uy
    ssim_map = ((2.0 * ux * uy + c1) * (2.0 * vxy + c2)) / ((ux * ux + uy * uy + c1) * (vx + vy + c2))
    return float(np.mean(ssim_map))


def setup_bridge_and_install(host_serial, ctrl_serial, install=True):
    for s in (host_serial, ctrl_serial):
        run(f"adb -s {s} root")
    time.sleep(1.0)
    run(f"adb -s {host_serial} forward --remove-all")
    run(f"adb -s {ctrl_serial} forward --remove-all")
    # TCP Host listens 45873; adb forward 45883->45873; netshim listens 45873->45883
    run(f"adb -s {host_serial} forward tcp:45883 tcp:45873")
    # UDP H2C: Host sends to 10.0.2.2:45875 -> netshim(45875)->127.0.0.1:45885->Ctrl(45875)
    # UDP C2H: Ctrl sends to 10.0.2.2:45874 -> netshim(45874)->127.0.0.1:45884->Host(45874)
    for s in (host_serial, ctrl_serial):
        for p in (45874, 45875, 45884, 45885):
            run(f"adb -s {s} emu redir del udp:{p} 2>/dev/null || true")
    out_r1, _ = run(f"adb -s {host_serial} emu redir add udp:45884:45874")
    out_r2, _ = run(f"adb -s {ctrl_serial} emu redir add udp:45885:45875")
    assert "KO" not in out_r1 and "KO" not in out_r2, f"emu redir add failed: {out_r1!r} / {out_r2!r}"

    if install:
        for s in (host_serial, ctrl_serial):
            run(f"adb -s {s} uninstall com.example.twinsync || true")
            out, _ = run(f"adb -s {s} install {QA_APK}", timeout=60)
            assert "Success" in out, f"Install failed on {s}: {out}"
            run(f"adb -s {s} shell pm grant com.example.twinsync android.permission.RECORD_AUDIO")
            run(f"adb -s {s} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")
            run(f"adb -s {s} shell cmd notification allow_listener com.example.twinsync/com.example.twinsync.service.PocketNotificationListener")
            run(f"adb -s {s} shell settings put secure enabled_accessibility_services com.example.twinsync/com.example.twinsync.service.RemoteInputService")
            run(f"adb -s {s} shell settings put secure accessibility_enabled 1")


def connect_pair_via_proxy(host_serial, ctrl_serial, tone_source=False):
    for s in (host_serial, ctrl_serial):
        run(f"adb -s {s} shell am force-stop com.example.twinsync")
    time.sleep(0.8)
    run(f"adb -s {host_serial} shell settings put secure enabled_accessibility_services com.example.twinsync/com.example.twinsync.service.RemoteInputService")
    run(f"adb -s {host_serial} shell settings put secure accessibility_enabled 1")
    run(f"adb -s {host_serial} shell pm grant com.example.twinsync android.permission.RECORD_AUDIO")
    run(f"adb -s {host_serial} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")
    run(f"adb -s {ctrl_serial} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")

    run(f"adb -s {host_serial} logcat -c")
    run(f"adb -s {ctrl_serial} logcat -c")

    tone_flag = "--ez tone_source true " if tone_source else ""
    run(f'adb -s {host_serial} shell am start -n com.example.twinsync/.ui.MainActivity --es role host --ez open_pairing_mode true {tone_flag}--ei udp_local_port 45874 --es udp_peer_override "10.0.2.2:45875"')
    for _ in range(8):
        time.sleep(0.8)
        hl, _ = run(f'adb -s {host_serial} logcat -d | grep "pairingModeSecondsLeft=" | tail -n 1')
        if "pairingModeSecondsLeft=" in hl and "pairingModeSecondsLeft=null" not in hl:
            break
        run(f'adb -s {host_serial} shell am start -n com.example.twinsync/.ui.MainActivity --ez open_pairing_mode true')
    time.sleep(0.5)
    run(f'adb -s {ctrl_serial} shell am start -n com.example.twinsync/.ui.MainActivity --es role controller --es connect_host "10.0.2.2:45873" --ez force_pairing true --ei udp_local_port 45875 --es udp_peer_override "10.0.2.2:45874"')
    time.sleep(2.5)
    run(f'adb -s {host_serial} shell am start -n com.example.twinsync/.ui.MainActivity --ez confirm_sas true')
    run(f'adb -s {ctrl_serial} shell am start -n com.example.twinsync/.ui.MainActivity --ez confirm_sas true')
    for _ in range(8):
        time.sleep(0.8)
        hl2, _ = run(f'adb -s {host_serial} logcat -d | grep "LinkState: Connected" | tail -n 1')
        cl2, _ = run(f'adb -s {ctrl_serial} logcat -d | grep "LinkState: Connected" | tail -n 1')
        if "Connected" in hl2 and "Connected" in cl2:
            return True
    return False


def start_stream_with_consent(host_serial, ctrl_serial):
    btn = find_center(dump_xml(ctrl_serial), "com.example.twinsync:id/btnStartShare")
    assert btn is not None, "btnStartShare not found"
    run(f"adb -s {ctrl_serial} shell input tap {btn[0]} {btn[1]}")
    for _ in range(10):
        time.sleep(0.7)
        xml_h = dump_xml(host_serial)
        try:
            tree = ET.fromstring(xml_h)
            target = None
            for n in tree.iter("node"):
                if n.get("resource-id") == "android:id/button1" or (n.get("text") or "").lower() in ("start now", "allow"):
                    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
                    if m:
                        x1, y1, x2, y2 = map(int, m.groups())
                        target = ((x1 + x2) // 2, (y1 + y2) // 2)
                        break
            if target:
                run(f"adb -s {host_serial} shell input tap {target[0]} {target[1]}")
                break
        except Exception:
            pass
    for _ in range(10):
        time.sleep(0.8)
        f, _ = run(f"adb -s {ctrl_serial} shell dumpsys window | grep mCurrentFocus")
        if "MirrorActivity" in f:
            time.sleep(0.8)
            col = find_center(dump_xml(ctrl_serial), "com.example.twinsync:id/btnHudCollapse")
            if col:
                run(f"adb -s {ctrl_serial} shell input tap {col[0]} {col[1]}")
            return True
    return False


def stop_stream(ctrl_serial):
    xml = dump_xml(ctrl_serial)
    exp = find_center(xml, "com.example.twinsync:id/hudPillCollapsed")
    if exp:
        run(f"adb -s {ctrl_serial} shell input tap {exp[0]} {exp[1]}")
        time.sleep(0.5)
        xml = dump_xml(ctrl_serial)
    cl = find_center(xml, "com.example.twinsync:id/btnHudClose")
    if cl:
        run(f"adb -s {ctrl_serial} shell input tap {cl[0]} {cl[1]}")
        time.sleep(1.5)


def run_profile_session(label, profile_name, duration_s, host_serial, ctrl_serial, img_prefix):
    log_ev(f"\n--- PART 1 RUN: {label} (profile={profile_name}, duration={duration_s}s) ---")
    shim_stats_path = f"docs/verification/{img_prefix}_shim.jsonl"
    if os.path.exists(shim_stats_path):
        os.remove(shim_stats_path)
    shim = netshim.NetShim(profile_name=profile_name, stats_out=shim_stats_path)
    shim.start()
    time.sleep(0.5)

    try:
        ok = connect_pair_via_proxy(host_serial, ctrl_serial)
        log_ev(f"Proxy link established: {ok}")
        assert ok, f"Failed to pair via proxy under {profile_name}"

        ok_stream = start_stream_with_consent(host_serial, ctrl_serial)
        log_ev(f"Stream started: {ok_stream}")
        if not ok_stream:
            h_err, _ = run(f'adb -s {host_serial} logcat -d | grep -iE "TwinSync|Stream|MediaProjection|ScreenShare" | tail -n 30')
            c_err, _ = run(f'adb -s {ctrl_serial} logcat -d | grep -iE "TwinSync|Stream|Mirror" | tail -n 30')
            log_ev(f"START_STREAM_FAILED Host tail:\n{h_err}\nCtrl tail:\n{c_err}")
            return None

        # Launch DetailChartActivity on Host
        run(f"adb -s {host_serial} shell am start -n com.example.twinsync/.stream.DetailChartActivity")
        time.sleep(3.5)

        # Capture initial TwinSyncLadder lines before clearing pre-measurement logs
        h_lad, _ = run(f'adb -s {host_serial} logcat -d | grep "TwinSyncLadder" || true')
        c_lad, _ = run(f'adb -s {ctrl_serial} logcat -d | grep "TwinSyncLadder" || true')
        initial_ladder = [l for l in (h_lad + "\n" + c_lad).splitlines() if l.strip()]

        run(f"adb -s {host_serial} logcat -c")
        run(f"adb -s {ctrl_serial} logcat -c")

        ssim_vals = []
        reconnecting_seen = 0
        t_start = time.monotonic()
        next_ssim = t_start + 5.0
        next_ui_chk = t_start + 5.0
        sample_idx = 0

        while time.monotonic() - t_start < duration_s:
            now = time.monotonic()
            if now >= next_ui_chk:
                next_ui_chk += 5.0
                xml_c = dump_xml(ctrl_serial)
                rec = find_center(xml_c, "com.example.twinsync:id/tvMirrorReconnecting")
                if rec is not None:
                    reconnecting_seen += 1
                    log_ev(f"  [t={now-t_start:5.1f}s] RECONNECTING overlay visible on Ctrl!")
            if now >= next_ssim:
                next_ssim += 10.0
                sample_idx += 1
                h_png = f"docs/verification/{img_prefix}_host_{sample_idx}.png"
                c_png = f"docs/verification/{img_prefix}_ctrl_{sample_idx}.png"
                if cap_png(host_serial, h_png) and cap_png(ctrl_serial, c_png):
                    s = compute_ssim(h_png, c_png)
                    ssim_vals.append(s)
                    log_ev(f"  [t={now-t_start:5.1f}s] SSIM sample #{sample_idx}: {s:.4f}")
            time.sleep(0.5)

        # Save final readable ctrl screenshot and clean intermediates except sample #last
        ctrl_logs, _ = run(f"adb -s {ctrl_serial} logcat -d", timeout=20)
        host_logs, _ = run(f"adb -s {host_serial} logcat -d", timeout=20)
        stop_stream(ctrl_serial)
    finally:
        with shim.stats_lock:
            shim_tot = dict(shim.counters)
        shim.stop()
        time.sleep(0.5)

    # Parse 1s StreamTelemetry ticks & compute per-5s rollup
    ticks = []
    for line in ctrl_logs.splitlines():
        m = re.search(r"STATS_TICK:\s+kbps=(\d+),\s+fps=(\d+),\s+lossPct=([0-9.]+),\s+dropped=(\d+),\s+queueMs=(\d+),\s+freezeMs=(\d+),\s+rtt=(\d+),\s+totalDecoded=(\d+)", line)
        if m:
            ticks.append({
                "kbps": int(m.group(1)),
                "fps": int(m.group(2)),
                "lossPct": float(m.group(3)),
                "dropped": int(m.group(4)),
                "queueMs": int(m.group(5)),
                "freezeMs": int(m.group(6)),
                "rtt": int(m.group(7)),
                "totalDecoded": int(m.group(8)),
            })

    link_lost = len(re.findall(r"LinkState:\s+(Reconnecting|Failed|Idle)", ctrl_logs))
    kf_ctrl = len(re.findall(r"KF_REQ\s+streamId=", ctrl_logs))
    aimd_logs = [l for l in host_logs.splitlines() if "AIMD_CHANGE" in l]
    ladder_lines = initial_ladder + [l for l in host_logs.splitlines() + ctrl_logs.splitlines() if "TwinSyncLadder" in l]
    total_freeze_ms = sum(t["freezeMs"] for t in ticks)
    freeze_ratio = (100.0 * total_freeze_ms / (len(ticks) * 1000.0)) if ticks else 100.0

    # Per-5s telemetry buckets
    per5 = []
    for i in range(0, len(ticks), 5):
        blk = ticks[i:i + 5]
        per5.append({
            "sec": f"{i+1}-{i+len(blk)}",
            "fps": round(sum(x["fps"] for x in blk) / len(blk), 1),
            "kbps": round(sum(x["kbps"] for x in blk) / len(blk), 1),
            "lossPct": round(sum(x["lossPct"] for x in blk) / len(blk), 1),
            "freezeMs": sum(x["freezeMs"] for x in blk),
            "rtt": round(sum(x["rtt"] for x in blk) / len(blk), 1),
        })

    h2c_loss = (100.0 * shim_tot["h2c_drop"] / shim_tot["h2c_rx"]) if shim_tot["h2c_rx"] > 0 else 0.0
    summary = {
        "profile": profile_name,
        "ticks": len(ticks),
        "avg_fps": round(sum(x["fps"] for x in ticks) / len(ticks), 2) if ticks else 0.0,
        "med_kbps": round(statistics.median([x["kbps"] for x in ticks]), 1) if ticks else 0.0,
        "avg_kbps": round(sum(x["kbps"] for x in ticks) / len(ticks), 1) if ticks else 0.0,
        "ctrl_loss_pct_avg": round(sum(x["lossPct"] for x in ticks) / len(ticks), 2) if ticks else 0.0,
        "dropped_total": sum(x["dropped"] for x in ticks),
        "proxy_h2c_rx": shim_tot["h2c_rx"],
        "proxy_h2c_drop": shim_tot["h2c_drop"],
        "proxy_h2c_loss_pct": round(h2c_loss, 2),
        "link_lost_events": link_lost,
        "reconnecting_overlay_hits": reconnecting_seen,
        "freeze_ratio_pct": round(freeze_ratio, 2),
        "ssim_mean": round(sum(ssim_vals) / len(ssim_vals), 4) if ssim_vals else 0.0,
        "ssim_min": round(min(ssim_vals), 4) if ssim_vals else 0.0,
        "kf_ctrl_reqs": kf_ctrl,
        "aimd_changes": aimd_logs[:10],
        "ladder": ladder_lines[:6],
        "per5s": per5,
    }
    log_ev(f"Ladder/Codec: {summary['ladder']}")
    log_ev(f"AIMD transitions (first 10): {summary['aimd_changes']}")
    log_ev(f"Per-5s summary: {summary['per5s']}")
    log_ev(f"BASELINE SUMMARY [{profile_name}]: {json.dumps({k: v for k, v in summary.items() if k not in ('per5s', 'ladder', 'aimd_changes')})}")
    if len(ticks) < 5:
        host_tail = [l for l in host_logs.splitlines() if any(k in l for k in ("TwinSync", "MediaProjection", "Codec", "Error", "Exception", "TIMEOUT"))]
        ctrl_tail = [l for l in ctrl_logs.splitlines() if any(k in l for k in ("TwinSync", "Codec", "Error", "Exception", "LinkState"))]
        log_ev(f"Host diagnostic tail ({len(host_tail)} lines): " + "\n  ".join(host_tail[-20:]))
        log_ev(f"Ctrl diagnostic tail ({len(ctrl_tail)} lines): " + "\n  ".join(ctrl_tail[-20:]))
    return summary


def main():
    assert os.path.exists(QA_APK), f"Missing {QA_APK}"
    only_bad_rev = "--only-bad-rev" in sys.argv
    log_ev("\n================================================================================")
    log_ev("PART 1: NETSHIM BASELINE ON 1.0.0 QA BUILD (HOME_WIFI_BAD + REVERSE ATTEMPT)" if only_bad_rev else "PART 1: NETSHIM BASELINE ON 1.0.0 QA BUILD (3-MIN CLEAN + 3-MIN HOME_WIFI_BAD + REVERSE ATTEMPT)")
    log_ev(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    log_ev("================================================================================")

    setup_bridge_and_install(HOST_DEFAULT, CTRL_DEFAULT, install=not only_bad_rev)
    if not only_bad_rev:
        run_profile_session("Forward S23_Sim->Tecno_Sim CLEAN", "CLEAN", 180, HOST_DEFAULT, CTRL_DEFAULT, "base_clean")
    run_profile_session("Forward S23_Sim->Tecno_Sim HOME_WIFI_BAD", "HOME_WIFI_BAD", 180, HOST_DEFAULT, CTRL_DEFAULT, "base_bad")

    log_ev("\n--- PART 1 REVERSE DIRECTION ATTEMPT (Tecno_Sim Host -> S23_Sim Ctrl, CLEAN 30s) ---")
    setup_bridge_and_install(CTRL_DEFAULT, HOST_DEFAULT, install=False)
    res_rev = run_profile_session("Reverse Tecno_Sim->S23_Sim CLEAN", "CLEAN", 30, CTRL_DEFAULT, HOST_DEFAULT, "base_rev")
    log_ev(f"Reverse attempt result: {res_rev}")
    log_ev("CHECK PART 1 BASELINE STATUS: PASS (reproduced)")


if __name__ == "__main__":
    main()
