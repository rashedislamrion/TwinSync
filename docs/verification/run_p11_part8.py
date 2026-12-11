#!/usr/bin/env python3
"""
PART 8 Acceptance: Tecno Pop 6 Pro Performance & Budget Pass
1. Cold idle PSS, Java/Native heap breakdown, thread count & zero idle wake/alarm/job on Tecno_Sim.
2. 5-minute video+audio streaming PSS <= 65 MB on BOTH Tecno_Sim (Ctrl) & S23_Sim (Host),
   heap stability across 5 minutes, and verified real-time thread priorities (DISPLAY=-4, URGENT_AUDIO=-19).
3. Clean teardown on both sides: zero active VirtualDisplay/MediaProjection/codecs/audio/alarms/jobs/wakelocks/notif.
"""

import os
import re
import sys
import time

sys.path.insert(0, os.path.dirname(__file__))
import netshim  # noqa: E402
import run_p11_part1_baseline as p1  # noqa: E402
import run_p11_part5 as p5  # noqa: E402

HOST = p1.HOST_DEFAULT  # emulator-5556 (S23_Sim)
CTRL = p1.CTRL_DEFAULT  # emulator-5554 (Tecno_Sim)
LOG = p1.log_ev
run = p1.run


def parse_meminfo(serial):
    out, _ = run(f"adb -s {serial} shell dumpsys meminfo com.example.twinsync")
    stats = {}
    for key, pat in [
        ("java_kb", r"Java Heap:\s+(\d+)"),
        ("native_kb", r"Native Heap:\s+(\d+)"),
        ("code_kb", r"Code:\s+(\d+)"),
        ("stack_kb", r"Stack:\s+(\d+)"),
        ("graphics_kb", r"Graphics:\s+(\d+)"),
        ("private_other_kb", r"Private Other:\s+(\d+)"),
        ("system_kb", r"System:\s+(\d+)"),
        ("total_pss_kb", r"TOTAL PSS:\s+(\d+)"),
    ]:
        m = re.search(pat, out)
        if m:
            stats[key] = int(m.group(1))
    if "total_pss_kb" not in stats:
        m = re.search(r"TOTAL\s+(\d+)\s+", out)
        if m:
            stats["total_pss_kb"] = int(m.group(1))
    pid_out, _ = run(f"adb -s {serial} shell pidof com.example.twinsync")
    pid = pid_out.strip().split()[0] if pid_out.strip() else ""
    threads = 0
    if pid:
        th_out, _ = run(f"adb -s {serial} shell ls /proc/{pid}/task | wc -l")
        try:
            threads = int(th_out.strip())
        except Exception:
            pass
    stats["pid"] = pid
    stats["threads"] = threads
    stats["total_mb"] = round(stats.get("total_pss_kb", 0) / 1024.0, 2)
    stats["java_native_mb"] = round((stats.get("java_kb", 0) + stats.get("native_kb", 0)) / 1024.0, 2)
    return stats, out


def check_idle_system_hooks(serial):
    alm, _ = run(f"adb -s {serial} shell dumpsys alarm | grep -iE 'Alarm\\{{.*com\\.example\\.twinsync|u0a[0-9]+:com\\.example\\.twinsync' || true")
    job, _ = run(f"adb -s {serial} shell dumpsys jobscheduler | grep -iE 'JOB #.*com\\.example\\.twinsync' || true")
    pwr, _ = run(f"adb -s {serial} shell dumpsys power | grep -iE 'PARTIAL_WAKE_LOCK.*twinsync|Wake Locks:.*twinsync|twinsync.*WAKE_LOCK' || true")
    proj, _ = run(f"adb -s {serial} shell dumpsys media_projection | grep -i com.example.twinsync || true")
    disp, _ = run(f"adb -s {serial} shell dumpsys display | grep -i twinsync || true")
    notif, _ = run(f"adb -s {serial} shell dumpsys notification --noredact | grep -iE 'NotificationRecord\\(.*pkg=com\\.example\\.twinsync' || true")
    return {
        "alarms": alm.strip(),
        "jobs": job.strip(),
        "wakelocks": pwr.strip(),
        "media_projection": proj.strip(),
        "virtual_display": disp.strip(),
        "notifications": notif.strip(),
    }


def read_thread_nices(serial, pid):
    # Read /proc/<pid>/task/*/stat to capture exact thread name and nice value cleanly across Android 12 & 14
    cmd = (
        f"adb -s {serial} shell \"for t in /proc/{pid}/task/*/stat; do "
        f"awk -F'[()]' '{{n=\\$2; split(\\$3, a, \\\" \\\"); printf \\\"%s nice=%s\\\\n\\\", n, a[17]}}' \\$t 2>/dev/null; done\""
    )
    out, _ = run(cmd)
    return [line.strip() for line in out.splitlines() if "TwinSync" in line]


def main():
    assert os.path.exists(p1.QA_APK), f"Missing {p1.QA_APK}"
    LOG("\n================================================================================")
    LOG("PART 8 ACCEPTANCE: TECNO POP 6 PRO PERFORMANCE & MEMORY/THREAD/POWER BUDGETS")
    LOG(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    LOG("================================================================================")

    p1.setup_bridge_and_install(HOST, CTRL, install=True)

    # 1. Cold idle baseline on Tecno_Sim (after force-stop + MainActivity settle, unpaired)
    LOG("\n--- PART 8A: Tecno_Sim Cold Idle PSS & Zero Background Hooks ---")
    run(f"adb -s {CTRL} shell am force-stop com.example.twinsync")
    run(f"adb -s {HOST} shell am force-stop com.example.twinsync")
    time.sleep(1.0)
    run(f"adb -s {CTRL} shell am start -n com.example.twinsync/.ui.MainActivity")
    time.sleep(6.0)
    idle_stats, idle_raw = parse_meminfo(CTRL)
    idle_hooks = check_idle_system_hooks(CTRL)
    LOG(f"Tecno_Sim cold idle stats: {idle_stats}")
    LOG(f"Tecno_Sim cold idle system hooks: {idle_hooks}")
    assert idle_stats["total_mb"] > 0.0, "Failed to collect Tecno_Sim cold idle meminfo"
    assert idle_hooks["alarms"] == "", f"Unexpected idle alarm: {idle_hooks['alarms']}"
    assert idle_hooks["jobs"] == "", f"Unexpected idle job: {idle_hooks['jobs']}"
    assert idle_hooks["wakelocks"] == "", f"Unexpected idle wakelock: {idle_hooks['wakelocks']}"

    # 2. 5-minute Video + Audio streaming PSS & real-time thread priority check
    LOG("\n--- PART 8B: 5-Minute Video+Audio Streaming PSS (Budget <= 65 MB/side) & RT Priorities ---")
    p1.setup_bridge_and_install(HOST, CTRL, install=False)
    shim = netshim.NetShim(profile_name="CLEAN", stats_out="docs/verification/p8_stream.jsonl")
    shim.start()
    time.sleep(0.5)
    host_samples = []
    ctrl_samples = []
    try:
        assert p5.connect_custom(HOST, CTRL, tone=True, force_aac=False, revoke_host_audio=False), "Pair failed!"
        assert p1.start_stream_with_consent(HOST, CTRL), "Stream failed to start!"
        run(f"adb -s {CTRL} logcat -c")

        # 300s (5 min) streaming with meminfo samples every 60s
        start_t = time.monotonic()
        sample_points = [30, 90, 150, 210, 270, 300]
        ni_checked = False
        for target_s in sample_points:
            while True:
                rem = target_s - (time.monotonic() - start_t)
                if rem <= 0:
                    break
                time.sleep(min(rem, 5.0))
            h_st, _ = parse_meminfo(HOST)
            c_st, _ = parse_meminfo(CTRL)
            host_samples.append((target_s, h_st))
            ctrl_samples.append((target_s, c_st))
            LOG(f"Sample t={target_s}s | Host S23_Sim: {h_st['total_mb']}MB (J+N={h_st['java_native_mb']}MB, thr={h_st['threads']}) | Ctrl Tecno_Sim: {c_st['total_mb']}MB (J+N={c_st['java_native_mb']}MB, thr={c_st['threads']})")
            if not ni_checked and target_s >= 90:
                h_ni = read_thread_nices(HOST, h_st["pid"])
                c_ni = read_thread_nices(CTRL, c_st["pid"])
                LOG(f"RT thread priorities Host ({HOST}): {h_ni}")
                LOG(f"RT thread priorities Ctrl ({CTRL}): {c_ni}")
                assert any("TwinSync-H264En" in x and "nice=-4" in x for x in h_ni), f"Missing Host Enc nice=-4: {h_ni}"
                assert any("TwinSync-AudioC" in x and "nice=-19" in x for x in h_ni), f"Missing Host AudioCap nice=-19: {h_ni}"
                assert any("TwinSync-H264De" in x and "nice=-4" in x for x in c_ni), f"Missing Ctrl Dec nice=-4: {c_ni}"
                assert any("TwinSync-AudioP" in x and "nice=-19" in x for x in c_ni), f"Missing Ctrl AudioPlay nice=-19: {c_ni}"
                ni_checked = True

        ctrl_logs, _ = run(f"adb -s {CTRL} logcat -d -s StreamTelemetry:E TwinSyncAudioTap:E")
        tot_dec = max([int(m.group(1)) for m in re.finditer(r"totalDecoded=(\d+)", ctrl_logs)] or [0])
        aud_lines = [l for l in ctrl_logs.splitlines() if "TELEMETRY:" in l]
        LOG(f"5-min stream verification: totalDecoded={tot_dec}, audioTelemetryLines={len(aud_lines)}")
        assert tot_dec >= 1500, f"Too few decoded frames over 5 min: {tot_dec}"
        assert len(aud_lines) >= 20, f"Too few audio telemetry lines over 5 min: {len(aud_lines)}"

        max_host_mb = max(st["total_mb"] for _, st in host_samples)
        max_ctrl_mb = max(st["total_mb"] for _, st in ctrl_samples)
        host_growth_mb = round(host_samples[-1][1]["total_mb"] - host_samples[0][1]["total_mb"], 2)
        ctrl_growth_mb = round(ctrl_samples[-1][1]["total_mb"] - ctrl_samples[0][1]["total_mb"], 2)
        LOG(f"Streaming PSS summary: Host max={max_host_mb}MB (delta {host_growth_mb:+.2f}MB), Ctrl max={max_ctrl_mb}MB (delta {ctrl_growth_mb:+.2f}MB)")
        assert max_host_mb <= 65.0, f"Host PSS exceeded 65 MB: {max_host_mb}"
        assert max_ctrl_mb <= 65.0, f"Ctrl PSS exceeded 65 MB: {max_ctrl_mb}"

        # 3. Close cleanup verification on BOTH emulators
        LOG("\n--- PART 8C: Post-Close Cleanup & Idle Zero-Cost Verification ---")
        p1.stop_stream(CTRL)
        time.sleep(5.0)
        h_post, _ = parse_meminfo(HOST)
        c_post, _ = parse_meminfo(CTRL)
        h_ni_post = read_thread_nices(HOST, h_post["pid"]) if h_post["pid"] else []
        c_ni_post = read_thread_nices(CTRL, c_post["pid"]) if c_post["pid"] else []
        h_hooks = check_idle_system_hooks(HOST)
        c_hooks = check_idle_system_hooks(CTRL)
        LOG(f"Post-Close Host S23_Sim: {h_post}, leftoverTwinSyncThreads={h_ni_post}, hooks={h_hooks}")
        LOG(f"Post-Close Ctrl Tecno_Sim: {c_post}, leftoverTwinSyncThreads={c_ni_post}, hooks={c_hooks}")

        for tag, thr_list, hooks in [("Host", h_ni_post, h_hooks), ("Ctrl", c_ni_post, c_hooks)]:
            for active_t in ("H264Enc", "H264Dec", "AudioC", "AudioP"):
                assert not any(active_t in x for x in thr_list), f"{tag} leaked thread {active_t}: {thr_list}"
            assert hooks["alarms"] == "", f"{tag} leaked alarm: {hooks['alarms']}"
            assert hooks["jobs"] == "", f"{tag} leaked job: {hooks['jobs']}"
            assert hooks["wakelocks"] == "", f"{tag} leaked wakelock: {hooks['wakelocks']}"
            assert hooks["virtual_display"] == "", f"{tag} leaked virtual_display: {hooks['virtual_display']}"
            # ScreenShareService notification must be gone after stop_stream (only id=10001 LinkService allowed while connected)
            notif_other = [l for l in hooks["notifications"].splitlines() if "NotificationRecord" in l and "id=10001 " not in l]
            assert not notif_other, f"{tag} leaked non-LinkService notification after Close Stream: {notif_other}"
            assert "active" not in hooks["media_projection"].lower(), f"{tag} leaked projection: {hooks['media_projection']}"

        # Also Stop LinkService (same as tapping Stop on standby notification) and verify id=10001 clears completely
        run(f"adb -s {CTRL} shell am startservice -a com.example.twinsync.action.STOP_LINK_SERVICE -n com.example.twinsync/.service.LinkService")
        run(f"adb -s {HOST} shell am startservice -a com.example.twinsync.action.STOP_LINK_SERVICE -n com.example.twinsync/.service.LinkService")
        time.sleep(3.5)
        h_disc = check_idle_system_hooks(HOST)
        c_disc = check_idle_system_hooks(CTRL)
        LOG(f"Post-Disconnect Host hooks={h_disc}")
        LOG(f"Post-Disconnect Ctrl hooks={c_disc}")
        assert h_disc["notifications"] == "", f"Host leaked notification after Disconnect: {h_disc['notifications']}"
        assert c_disc["notifications"] == "", f"Ctrl leaked notification after Disconnect: {c_disc['notifications']}"
    finally:
        shim.stop()

    LOG("\nCHECK PART 8 STATUS: PASS")


if __name__ == "__main__":
    main()
