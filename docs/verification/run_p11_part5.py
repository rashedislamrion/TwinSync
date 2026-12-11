#!/usr/bin/env python3
"""
PART 5 Acceptance: Audio Permission Prompt, Truthful AUDIO_STATE (ACTIVE / SILENT / MUTED / NO MIC PERM),
Both-Direction ToneSource 440Hz + Click Latency (Trimmed), Mute/Unmute, Forced AAC Fallback.
"""

import os
import re
import statistics
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.dirname(__file__))
import netshim  # noqa: E402
import run_p11_part1_baseline as p1  # noqa: E402

FWD_HOST = p1.HOST_DEFAULT  # emulator-5556 (S23_Sim)
FWD_CTRL = p1.CTRL_DEFAULT  # emulator-5554 (Tecno_Sim)
LOG = p1.log_ev
run = p1.run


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


def compute_click_latencies(host_log, ctrl_log, ctrl_minus_host_ms):
    tx_times = [int(m) for m in re.findall(r"CLICK_TX wallMs=(\d+)", host_log)]
    rx_times = [int(m) for m in re.findall(r"CLICK_RX wallMs=(\d+)", ctrl_log)]
    lats = []
    for rx in rx_times:
        best = None
        for tx in tx_times:
            dt = rx - (tx + ctrl_minus_host_ms)
            if 0 <= dt <= 350 and (best is None or dt < best):
                best = dt
        if best is not None:
            lats.append(best)
    return tx_times, rx_times, lats


def connect_custom(host_serial, ctrl_serial, tone=False, force_aac=False, revoke_host_audio=False):
    for s in (host_serial, ctrl_serial):
        run(f"adb -s {s} shell am force-stop com.example.twinsync")
    time.sleep(0.8)
    run(f"adb -s {host_serial} shell settings put secure enabled_accessibility_services com.example.twinsync/com.example.twinsync.service.RemoteInputService")
    run(f"adb -s {host_serial} shell settings put secure accessibility_enabled 1")
    if revoke_host_audio:
        run(f"adb -s {host_serial} shell pm revoke com.example.twinsync android.permission.RECORD_AUDIO")
    else:
        run(f"adb -s {host_serial} shell pm grant com.example.twinsync android.permission.RECORD_AUDIO")
    run(f"adb -s {host_serial} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")
    run(f"adb -s {ctrl_serial} shell pm grant com.example.twinsync android.permission.POST_NOTIFICATIONS")

    run(f"adb -s {host_serial} logcat -c")
    run(f"adb -s {ctrl_serial} logcat -c")

    extras = "--es role host --ez open_pairing_mode true --ei udp_local_port 45874 --es udp_peer_override \"10.0.2.2:45875\""
    if tone:
        extras += " --ez tone_source true"
    if force_aac:
        extras += " --ez force_aac true"
    run(f"adb -s {host_serial} shell am start -n com.example.twinsync/.ui.MainActivity {extras}")
    for _ in range(15):
        time.sleep(0.8)
        hl, _ = run(f'adb -s {host_serial} logcat -d | grep "pairingModeSecondsLeft=" | tail -n 1')
        if "pairingModeSecondsLeft=" in hl and "pairingModeSecondsLeft=null" not in hl:
            break
        run(f"adb -s {host_serial} shell am start -n com.example.twinsync/.ui.MainActivity --ez open_pairing_mode true")
    time.sleep(0.5)
    run(f'adb -s {ctrl_serial} shell am start -n com.example.twinsync/.ui.MainActivity --es role controller --es connect_host "10.0.2.2:45873" --ez force_pairing true --ei udp_local_port 45875 --es udp_peer_override "10.0.2.2:45874"')
    time.sleep(2.5)
    run(f"adb -s {host_serial} shell am start -n com.example.twinsync/.ui.MainActivity --ez confirm_sas true")
    run(f"adb -s {ctrl_serial} shell am start -n com.example.twinsync/.ui.MainActivity --ez confirm_sas true")
    for _ in range(15):
        time.sleep(0.8)
        hl2, _ = run(f'adb -s {host_serial} logcat -d | grep "LinkState: Connected" | tail -n 1')
        cl2, _ = run(f'adb -s {ctrl_serial} logcat -d | grep "LinkState: Connected" | tail -n 1')
        if "Connected" in hl2 and "Connected" in cl2:
            return True
    return False


def get_text(xml_str, res_id):
    try:
        tree = ET.fromstring(xml_str)
        for n in tree.iter("node"):
            if n.get("resource-id") == res_id:
                return n.get("text")
    except Exception:
        pass
    return None


def run_audio_direction_test(label, host_s, ctrl_s, duration_s=20, force_aac=False, test_mute=False):
    LOG(f"\n--- PART 5: {label} (Host={host_s} -> Ctrl={ctrl_s}) ---")
    p1.setup_bridge_and_install(host_s, ctrl_s, install=False)
    shim = netshim.NetShim(profile_name="CLEAN", stats_out=f"docs/verification/p5_{label.lower().replace(' ', '_')}.jsonl")
    shim.start()
    time.sleep(0.5)
    try:
        assert connect_custom(host_s, ctrl_s, tone=True, force_aac=force_aac)
        clock_off = measure_clock_offset_ms(host_s, ctrl_s)
        assert p1.start_stream_with_consent(host_s, ctrl_s)
        run(f"adb -s {host_s} logcat -c")
        run(f"adb -s {ctrl_s} logcat -c")
        time.sleep(duration_s)

        h_logs, _ = run(f"adb -s {host_s} logcat -d -s TwinSyncAudioHost:E")
        c_logs, _ = run(f"adb -s {ctrl_s} logcat -d -s TwinSyncAudioTap:E")
        tel = [l for l in c_logs.splitlines() if "TELEMETRY:" in l]
        _, _, lats = compute_click_latencies(h_logs, c_logs, clock_off)
        med = statistics.median(lats) if lats else -1
        p95 = sorted(lats)[min(len(lats) - 1, int(len(lats) * 0.95))] if lats else -1
        LOG(f"{label} telemetry ({len(tel)} lines), tail={tel[-2:]}")
        LOG(f"{label} Click Latency ({len(lats)} clicks, offset={clock_off}ms): median={med:.1f}ms, p95={p95}ms")
        assert any("freq440Pass=true" in l for l in tel), f"{label}: 440Hz check failed!"
        if force_aac:
            assert any("codec=AAC" in l for l in tel), f"{label}: expected codec=AAC!"

        if test_mute:
            btn_aud = None
            for _ in range(4):
                xml_cur = p1.dump_xml(ctrl_s)
                btn_aud = p1.find_center(xml_cur, "com.example.twinsync:id/btnHudAudio")
                if btn_aud is not None:
                    break
                exp_pt = p1.find_center(xml_cur, "com.example.twinsync:id/hudPillCollapsed")
                if exp_pt:
                    run(f"adb -s {ctrl_s} shell input tap {exp_pt[0]} {exp_pt[1]}")
                    time.sleep(0.8)
                else:
                    time.sleep(1.0)
            assert btn_aud is not None, "btnHudAudio not found"
            run(f"adb -s {host_s} logcat -c")
            run(f"adb -s {ctrl_s} logcat -c")
            run(f"adb -s {ctrl_s} shell input tap {btn_aud[0]} {btn_aud[1]}")
            mute_line = ""
            for _ in range(10):
                time.sleep(0.5)
                hl_m, _ = run(f"adb -s {host_s} logcat -d -s TwinSyncAudioHost:E")
                if "MUTED: audioRecord=false, encoder=false" in hl_m:
                    mute_line = [l for l in hl_m.splitlines() if "MUTED:" in l][-1]
                    break
            LOG(f"{label} Mute verified: {mute_line}")
            assert mute_line != "", "Mute did not stop AudioRecord & encoder!"
            time.sleep(2.0)
            run(f"adb -s {host_s} logcat -c")
            run(f"adb -s {ctrl_s} logcat -c")
            run(f"adb -s {ctrl_s} shell input tap {btn_aud[0]} {btn_aud[1]}")
            unmute_ok = False
            for _ in range(10):
                time.sleep(0.5)
                hl_u, _ = run(f"adb -s {host_s} logcat -d -s TwinSyncAudioHost:E")
                cl_u, _ = run(f"adb -s {ctrl_s} logcat -d -s TwinSyncAudioTap:E")
                if "CAPTURE_ACTIVE" in hl_u and "AUDIO_RESUMED" in cl_u:
                    unmute_ok = True
                    LOG(f"{label} Unmute logs: H={[l for l in hl_u.splitlines() if 'CAPTURE_ACTIVE' in l][-1]} | C={[l for l in cl_u.splitlines() if 'AUDIO_RESUMED' in l][-1]}")
                    break
            assert unmute_ok, "Unmute resume logs missing!"

        p1.stop_stream(ctrl_s)
    finally:
        shim.stop()


def run_silence_and_revoked_checks():
    LOG("\n--- PART 5: 5s SILENT Detection & RECORD_AUDIO Revoked Badge Checks ---")
    p1.setup_bridge_and_install(FWD_HOST, FWD_CTRL, install=False)
    shim = netshim.NetShim(profile_name="CLEAN", stats_out="docs/verification/p5_silence_revoked.jsonl")
    shim.start()
    time.sleep(0.5)
    try:
        # 1. Silence check (tone=False -> 7s quiet capture -> SILENT (5s) badge!)
        assert connect_custom(FWD_HOST, FWD_CTRL, tone=False, force_aac=False, revoke_host_audio=False)
        assert p1.start_stream_with_consent(FWD_HOST, FWD_CTRL)
        time.sleep(7.5)
        xml_sil = p1.dump_xml(FWD_CTRL)
        badge_sil = get_text(xml_sil, "com.example.twinsync:id/tvMirrorAudioStatus")
        LOG(f"Silence badge on MirrorActivity after 7.5s quiet audio: {badge_sil!r}")
        assert badge_sil and badge_sil.upper() == "SILENT (5S)", f"Expected 'SILENT (5S)', got {badge_sil!r}"
        p1.stop_stream(FWD_CTRL)
        time.sleep(1.5)

        # 2. RECORD_AUDIO revoked check (video keeps decoding + HOST NEEDS MICROPHONE PERMISSION)
        assert connect_custom(FWD_HOST, FWD_CTRL, tone=False, force_aac=False, revoke_host_audio=True)
        run(f"adb -s {FWD_CTRL} logcat -c")
        assert p1.start_stream_with_consent(FWD_HOST, FWD_CTRL)
        run(f"adb -s {FWD_HOST} shell am start -n com.example.twinsync/.stream.CornerChartActivity")
        time.sleep(8.0)
        xml_rev = p1.dump_xml(FWD_CTRL)
        badge_rev = get_text(xml_rev, "com.example.twinsync:id/tvMirrorAudioStatus")
        c_logs, _ = run(f"adb -s {FWD_CTRL} logcat -d")
        tot_dec = max([int(m.group(1)) for m in re.finditer(r"totalDecoded=(\d+)", c_logs)] or [0])
        LOG(f"Revoked RECORD_AUDIO: video totalDecoded={tot_dec}, Mirror badge={badge_rev!r}")
        assert tot_dec >= 30 and badge_rev == "HOST NEEDS MICROPHONE PERMISSION", f"Unexpected revoked badge={badge_rev!r}, dec={tot_dec}"

        # Close Mirror and verify MainActivity tileAudio reflects UNAVAILABLE_PERMISSION ("NO MIC PERM")
        p1.stop_stream(FWD_CTRL)
        time.sleep(1.5)
        xml_main = p1.dump_xml(FWD_CTRL)
        tile_val = get_text(xml_main, "com.example.twinsync:id/tvAudioValue")
        tile_sub = get_text(xml_main, "com.example.twinsync:id/tvAudioSubtitle")
        LOG(f"MainActivity tileAudio when Host lacks mic perm: value={tile_val!r}, sub={tile_sub!r}")
        assert tile_val == "NO MIC PERM"
    finally:
        run(f"adb -s {FWD_HOST} shell pm grant com.example.twinsync android.permission.RECORD_AUDIO")
        shim.stop()


def main():
    LOG("\n================================================================================")
    LOG("RERUN 6 PART 5 ACCEPTANCE: AUDIO RELIABILITY, STATE ACCURACY & LATENCY REDUCTION")
    LOG(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    LOG("================================================================================")
    p1.setup_bridge_and_install(FWD_HOST, FWD_CTRL, install=True)
    run_audio_direction_test("Forward Opus", FWD_HOST, FWD_CTRL, duration_s=20, force_aac=False, test_mute=True)
    run_audio_direction_test("Forward Forced AAC", FWD_HOST, FWD_CTRL, duration_s=22, force_aac=True, test_mute=False)
    run_audio_direction_test("Reverse Opus", FWD_CTRL, FWD_HOST, duration_s=20, force_aac=False, test_mute=False)
    run_silence_and_revoked_checks()
    LOG("CHECK PART 5 STATUS: PASS")


if __name__ == "__main__":
    main()
