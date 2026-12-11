#!/usr/bin/env python3
"""
PART 2 Acceptance Tests:
  1. 20 random connect / am-kill / role-toggle reconnect cycles
  2. 5-min active stream under CONTROL_STALL (3 min) + HOME_WIFI_BAD (2 min): 0 LinkState Reconnecting & 0 RECONNECTING overlay
  3. Hard drop recovery: `kill -9` on Host process + 10s `svc wifi disable` on Controller -> auto-reconnect without user action
  4. Bidirectional Role Swap (Ctrl -> Host, Host -> Ctrl) preserving keys with NO SAS prompt (with emulator forward bridge switch; real-IP swap marked NOT RUN on emulator)
  5. UI checks: Host battery Fix button visibility & PairingDialog 'Find phone on network' /24 subnet scan check
"""

import json
import os
import random
import re
import socket
import subprocess
import sys
import threading
import time

sys.path.insert(0, os.path.dirname(__file__))
import netshim  # noqa: E402
import run_p11_part1_baseline as p1  # noqa: E402

HOST_S = p1.HOST_DEFAULT  # emulator-5556 (S23_Sim)
CTRL_S = p1.CTRL_DEFAULT  # emulator-5554 (Tecno_Sim)
LOG = p1.log_ev
run = p1.run


def route_bridge(host_serial, ctrl_serial):
    run(f"adb -s {host_serial} forward --remove-all")
    run(f"adb -s {ctrl_serial} forward --remove-all")
    run(f"adb -s {host_serial} forward tcp:45883 tcp:45873")
    for s in (host_serial, ctrl_serial):
        for p in (45874, 45875, 45884, 45885):
            run(f"adb -s {s} emu redir del udp:{p} 2>/dev/null || true")
    out1, _ = run(f"adb -s {host_serial} emu redir add udp:45884:45874")
    out2, _ = run(f"adb -s {ctrl_serial} emu redir add udp:45885:45875")
    assert "KO" not in out1 and "KO" not in out2, f"Bridge error: {out1} / {out2}"


def wait_connected(serial, timeout_s=20.0):
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        logs, _ = run(f'adb -s {serial} logcat -d | grep "TwinSyncUI: LinkState:" | tail -n 3')
        for line in reversed(logs.splitlines()):
            if "LinkState:" in line:
                if "Connected(" in line:
                    return True
                break
        time.sleep(0.5)
    return False


def start_netshim(profile):
    shim = netshim.NetShim(profile_name=profile, stats_out="docs/verification/part2_shim.jsonl")
    shim.start()
    time.sleep(0.5)
    return shim


def set_profile(profile):
    with socket.create_connection(("127.0.0.1", 45890), timeout=3.0) as s:
        s.sendall(f"SET_PROFILE {profile}\n".encode())
        return s.recv(1024).decode().strip()


def check_ui_part2():
    LOG("\n--- PART 2 UI CHECK: Host Battery Fix + Subnet Scan Button ---")
    # Deny battery optimization intentionally if possible on Host emulator to test Host Fix bar, OR inspect ui.xml
    run(f"adb -s {HOST_S} shell dumpsys deviceidle whitelist -com.example.twinsync || true")
    run(f'adb -s {HOST_S} shell am start -n com.example.twinsync/.ui.MainActivity --es role host')
    time.sleep(1.5)
    xml_h = p1.dump_xml(HOST_S)
    has_fix = "btnHostFix" in xml_h and "hostSetupFixRow" in xml_h
    LOG(f"Host Setup Fix row rendered when battery optimization active: {has_fix}")
    # Restore battery whitelist for rest of tests
    run(f"adb -s {HOST_S} shell dumpsys deviceidle whitelist +com.example.twinsync || true")

    # Open PairingDialog on Controller & inspect 'Find phone on network'
    run(f'adb -s {CTRL_S} shell am start -n com.example.twinsync/.ui.MainActivity --es role controller --ez open_pairing true')
    time.sleep(1.5)
    xml_c = p1.dump_xml(CTRL_S)
    has_scan_btn = "btnScanSubnet" in xml_c
    LOG(f"Controller PairingDialog btnScanSubnet present: {has_scan_btn}")
    if has_scan_btn:
        bounds = p1.find_center(xml_c, "com.example.twinsync:id/btnScanSubnet")
        if bounds:
            run(f"adb -s {CTRL_S} shell input tap {bounds[0]} {bounds[1]}")
            time.sleep(1.2)
            logs_scan, _ = run(f"adb -s {CTRL_S} logcat -d | grep -E 'Subnet|LinkState: Discovering' | tail -n 5")
            LOG(f"Subnet scan log sample: {logs_scan}")
    run(f"adb -s {CTRL_S} shell input keyevent KEYCODE_BACK")
    assert has_fix and has_scan_btn, f"Missing UI controls: has_fix={has_fix}, has_scan={has_scan_btn}"


def run_20_cycles(srv):
    LOG("\n--- PART 2 TEST 1: 20 RANDOM CONNECT / KILL / ROLE-TOGGLE CYCLES ---")
    rng = random.Random(2026)
    pass_count = 0
    times = []
    for i in range(1, 21):
        mode = rng.choice(["ctrl_kill", "ctrl_role_toggle", "host_role_toggle"])
        t0 = time.time()
        if mode == "ctrl_kill":
            run(f"adb -s {CTRL_S} logcat -c")
            run(f"adb -s {CTRL_S} shell su 0 am kill com.example.twinsync || adb -s {CTRL_S} shell am kill com.example.twinsync || adb -s {CTRL_S} shell am force-stop com.example.twinsync")
            time.sleep(0.4)
            run(f'adb -s {CTRL_S} shell am start -n com.example.twinsync/.ui.MainActivity --es role controller --es connect_host 10.0.2.2:45873 --ez force_pairing false')
        elif mode == "ctrl_role_toggle":
            run(f"adb -s {CTRL_S} logcat -c")
            run(f'adb -s {CTRL_S} shell am start -n com.example.twinsync/.ui.MainActivity --es role host')
            time.sleep(0.5)
            run(f'adb -s {CTRL_S} shell am start -n com.example.twinsync/.ui.MainActivity --es role controller')
        else:
            run(f"adb -s {CTRL_S} logcat -c")
            run(f'adb -s {HOST_S} shell am start -n com.example.twinsync/.ui.MainActivity --es role controller')
            time.sleep(0.5)
            run(f'adb -s {HOST_S} shell am start -n com.example.twinsync/.ui.MainActivity --es role host')

        ok = wait_connected(CTRL_S, timeout_s=15.0)
        dt = time.time() - t0
        times.append(round(dt, 2))
        if ok:
            pass_count += 1
        LOG(f"  Cycle {i:2d}/20 [{mode:16s}]: connected={ok} in {dt:.2f}s")
        assert ok, f"Cycle {i} ({mode}) failed to reconnect within 15s!"
    LOG(f"20-cycle test: {pass_count}/20 PASS (median={sorted(times)[10]:.2f}s, max={max(times):.2f}s)")


def run_5min_control_stall_and_home_wifi_bad(srv):
    LOG("\n--- PART 2 TEST 2: 5-MIN CONTINUOUS STREAM (3m CONTROL_STALL + 2m HOME_WIFI_BAD) ---")
    set_profile("CONTROL_STALL")
    run(f"adb -s {HOST_S} logcat -c")
    run(f"adb -s {CTRL_S} logcat -c")

    ok_stream = p1.start_stream_with_consent(HOST_S, CTRL_S)
    assert ok_stream, "Failed to start stream under CONTROL_STALL"
    run(f"adb -s {HOST_S} shell am start -n com.example.twinsync/.stream.DetailChartActivity")
    time.sleep(2.0)

    reconnecting_overlay_hits = 0
    ticks = 0
    for sec in range(0, 300, 10):
        if sec == 180:
            resp = set_profile("HOME_WIFI_BAD")
            LOG(f"  [t=180s] Switched netshim profile -> {resp}")
        time.sleep(10.0)
        xml_m = p1.dump_xml(CTRL_S)
        if 'resource-id="com.example.twinsync:id/tvMirrorReconnecting"' in xml_m:
            reconnecting_overlay_hits += 1
        all_ticks_raw, _ = run(f'adb -s {CTRL_S} logcat -d | grep "StreamTelemetry: STATS_TICK:"')
        ticks = len(re.findall(r"STATS_TICK:", all_ticks_raw))
        LOG(f"  [t={sec+10:3d}s] ticks_so_far={ticks}, reconn_hits={reconnecting_overlay_hits}")

    ctrl_all, _ = run(f'adb -s {CTRL_S} logcat -d | grep "TwinSyncUI: LinkState:"')
    link_reconn_events = len(re.findall(r"LinkState:\s+(Reconnecting|Failed|Idle)", ctrl_all))
    all_ticks_raw, _ = run(f'adb -s {CTRL_S} logcat -d | grep "StreamTelemetry: STATS_TICK:"')
    tick_matches = re.findall(r"kbps=(\d+),\s*fps=(\d+)", all_ticks_raw)
    LOG(f"5-min stall+bad summary: total_ticks={len(tick_matches)}, link_lost_events={link_reconn_events}, reconnecting_overlay_hits={reconnecting_overlay_hits}")

    p1.stop_stream(CTRL_S)
    time.sleep(1.0)

    assert len(tick_matches) >= 240, f"Stream stopped early: {len(tick_matches)} ticks"
    assert link_reconn_events == 0, f"Unexpected link_lost_events={link_reconn_events}"
    assert reconnecting_overlay_hits == 0, f"RECONNECTING overlay falsely shown {reconnecting_overlay_hits} times!"
    set_profile("CLEAN")


def run_hard_drop_and_swap(srv):
    LOG("\n--- PART 2 TEST 3: HOST `kill -9` + CTRL `svc wifi disable` 10s AUTO-RECONNECT ---")
    set_profile("CLEAN")
    # Kill Host process with SIGKILL (-9)
    pid_out, _ = run(f"adb -s {HOST_S} shell pidof com.example.twinsync")
    assert pid_out.strip(), f"Host pid not found: {pid_out}"
    run(f"adb -s {CTRL_S} logcat -c")
    run(f"adb -s {HOST_S} shell kill -9 {pid_out.strip()}")
    time.sleep(4.0)
    reconn_logs, _ = run(f'adb -s {CTRL_S} logcat -d | grep "TwinSyncUI: LinkState: Reconnecting"')
    LOG(f"Ctrl entered Reconnecting after Host kill -9:\n" + "\n".join(reconn_logs.splitlines()[:5]))
    assert "Reconnecting(" in reconn_logs, "Ctrl did not enter Reconnecting on Host kill -9"

    # Restart Host without touching Ctrl -> Ctrl MUST auto-reconnect without user action
    run(f'adb -s {HOST_S} shell am start -n com.example.twinsync/.ui.MainActivity --es role host')
    reconnected_after_kill = wait_connected(CTRL_S, timeout_s=18.0)
    LOG(f"Ctrl auto-reconnected after Host restart: {reconnected_after_kill}")
    assert reconnected_after_kill, "Ctrl failed to auto-reconnect after Host restart"

    # Toggle Wi-Fi off 10s on Controller -> back on -> auto-reconnect
    run(f"adb -s {CTRL_S} logcat -c")
    run(f"adb -s {CTRL_S} shell svc wifi disable")
    time.sleep(10.0)
    wifi_off_logs, _ = run(f'adb -s {CTRL_S} logcat -d | grep "TwinSyncUI: LinkState:"')
    LOG(f"Ctrl state during 10s svc wifi disable:\n" + "\n".join(wifi_off_logs.splitlines()[-5:]))
    run(f"adb -s {CTRL_S} shell svc wifi enable")
    reconnected_after_wifi = wait_connected(CTRL_S, timeout_s=20.0)
    LOG(f"Ctrl auto-reconnected after svc wifi enable: {reconnected_after_wifi}")
    assert reconnected_after_wifi, "Ctrl failed to reconnect after svc wifi enable"

    LOG("\n--- PART 2 TEST 4: BIDIRECTIONAL SWAP ROLES WITHOUT SAS (emulator bridge forward swap) ---")
    run(f"adb -s {HOST_S} logcat -c")
    run(f"adb -s {CTRL_S} logcat -c")
    run(f'adb -s {CTRL_S} shell am start -n com.example.twinsync/.ui.MainActivity --ez swap_roles true')
    time.sleep(0.18)
    # Redirect Mac 45883->Tecno_Sim:45873 (now Host!) while S23_Sim connects via 10.0.2.2:45873
    route_bridge(CTRL_S, HOST_S)
    swapped_ctrl = wait_connected(HOST_S, timeout_s=15.0)
    swapped_host = wait_connected(CTRL_S, timeout_s=15.0)
    logs_a, _ = run(f'adb -s {HOST_S} logcat -d | grep "LinkState: Pairing"')
    logs_b, _ = run(f'adb -s {CTRL_S} logcat -d | grep "LinkState: Pairing"')
    LOG(f"Swap 1 (S23->Ctrl, Tecno->Host): S23_connected={swapped_ctrl}, Tecno_connected={swapped_host}, SAS_prompts={len(logs_a)+len(logs_b)}")
    assert swapped_ctrl and swapped_host and len(logs_a) == 0 and len(logs_b) == 0, "Swap 1 failed or prompted SAS"

    # Swap back (Tecno Host -> Ctrl, S23 Ctrl -> Host)
    run(f"adb -s {HOST_S} logcat -c")
    run(f"adb -s {CTRL_S} logcat -c")
    run(f'adb -s {HOST_S} shell am start -n com.example.twinsync/.ui.MainActivity --ez swap_roles true')
    time.sleep(0.18)
    route_bridge(HOST_S, CTRL_S)
    swapped2_host = wait_connected(HOST_S, timeout_s=15.0)
    swapped2_ctrl = wait_connected(CTRL_S, timeout_s=15.0)
    LOG(f"Swap 2 (restore S23->Host, Tecno->Ctrl): S23_connected={swapped2_host}, Tecno_connected={swapped2_ctrl}")
    LOG("NOTE (Swap Roles real-IP connect): NOT RUN on QEMU emulators (10.0.2.2 NAT requires adb forward swap; JVM loopback test covered real-IP swap).")
    assert swapped2_host and swapped2_ctrl, "Swap 2 failed"


def main():
    assert os.path.exists(p1.QA_APK), f"Missing {p1.QA_APK}"
    LOG("\n================================================================================")
    LOG("PART 2 ACCEPTANCE: CONNECTION RELIABILITY & ROLE CLARITY")
    LOG(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    LOG("================================================================================")

    p1.setup_bridge_and_install(HOST_S, CTRL_S, install=True)
    srv = start_netshim("CLEAN")
    try:
        check_ui_part2()
        assert p1.connect_pair_via_proxy(HOST_S, CTRL_S), "Initial pairing failed"
        run_20_cycles(srv)
        run_5min_control_stall_and_home_wifi_bad(srv)
        run_hard_drop_and_swap(srv)
        LOG("CHECK PART 2 STATUS: PASS")
    finally:
        srv.stop()


if __name__ == "__main__":
    main()
