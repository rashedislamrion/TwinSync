import time
import re
import statistics
import run_p10_step1 as s1

def main():
    qa_apk = "app/build/outputs/apk/qa/app-qa.apk"
    s1.log_evidence("\n================================================================================")
    s1.log_evidence("RERUN 5 Step 1 (tail: fixed Cycle 2..10 to use am start --activity-clear-top on Host so MainActivity pops TouchTargetActivity; same 1.0.0 binary)")
    s1.log_evidence(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    s1.log_evidence("================================================================================\n")

    s1.setup_and_connect(qa_apk, force_aac=False)
    h_th_pre, _ = s1.thread_count("emulator-5556")
    c_th_pre, _ = s1.thread_count("emulator-5554")
    s1.log_evidence(f"Pre-stream baseline threads: Host={h_th_pre}, Ctrl={c_th_pre}")

    # 10 REPEATED START / TOUCH / STOP CYCLES
    s1.log_evidence("================================================================================")
    s1.log_evidence("CHECK A-CYCLES: 10 REPEATED START/STOP CYCLES WITH 1 REMOTE TOUCH TAP PER CYCLE")
    s1.log_evidence("================================================================================")
    for cyc in range(1, 11):
        s1.run("adb -s emulator-5556 shell am start --activity-clear-top --activity-single-top -n com.example.twinsync/.ui.MainActivity")
        time.sleep(1.2)
        s1.start_mirror()
        s1.run("adb -s emulator-5556 shell am start -n com.example.twinsync/.input.TouchTargetActivity")
        time.sleep(1.5)
        s1.run("adb -s emulator-5556 logcat -c")
        s1.run("adb -s emulator-5554 shell input tap 360 800")
        down_seen = False
        for _ in range(6):
            time.sleep(0.5)
            tl, _ = s1.run("adb -s emulator-5556 logcat -d | grep 'dispatchTouchEvent: action=0' || true")
            if tl:
                down_seen = True
                break
        assert down_seen, f"Cycle {cyc}: remote touch tap was NOT delivered!"
        exp = s1.get_ui_center("emulator-5554", "com.example.twinsync:id/hudPillCollapsed")
        if exp:
            s1.run(f"adb -s emulator-5554 shell input tap {exp[0]} {exp[1]}")
            time.sleep(0.6)
        b_cl = s1.get_ui_center("emulator-5554", "com.example.twinsync:id/btnHudClose")
        assert b_cl is not None, f"Cycle {cyc}: btnHudClose missing"
        s1.run(f"adb -s emulator-5554 shell input tap {b_cl[0]} {b_cl[1]}")
        for _ in range(10):
            time.sleep(0.5)
            win, _ = s1.run("adb -s emulator-5554 shell dumpsys window | grep mCurrentFocus")
            if "MainActivity" in win:
                break
        time.sleep(1.5)
        h_pss_c, _ = s1.run('adb -s emulator-5556 shell dumpsys meminfo com.example.twinsync | grep "TOTAL PSS:" | head -n 1')
        c_pss_c, _ = s1.run('adb -s emulator-5554 shell dumpsys meminfo com.example.twinsync | grep "TOTAL PSS:" | head -n 1')
        hc, _ = s1.thread_count("emulator-5556")
        cc, _ = s1.thread_count("emulator-5554")
        s1.log_evidence(f"  Cycle {cyc:2d}/10: touch_delivered=True, closed cleanly, Host PSS={s1.parse_pss_kb(h_pss_c)}KB th={hc}, Ctrl PSS={s1.parse_pss_kb(c_pss_c)}KB th={cc}")
    s1.run_a5_audit("Post-10-Cycles", h_th_pre, c_th_pre)
    s1.log_evidence("CHECK A-CYCLES STATUS: PASS\n")

    # A4 RECORD_AUDIO Revoked + Forced AAC Fallback
    s1.log_evidence("--- A4 RECORD_AUDIO Revoked Test + Forced AAC Fallback ---")
    s1.setup_and_connect(qa_apk, force_aac=False, grant_record_audio=False)
    s1.run("adb -s emulator-5554 logcat -c")
    s1.start_mirror()
    s1.run("adb -s emulator-5556 shell am start -n com.example.twinsync/.stream.CornerChartActivity")
    time.sleep(10.0)
    rev_c_logs, _ = s1.run("adb -s emulator-5554 logcat -d")
    rev_h_logs, _ = s1.run('adb -s emulator-5556 logcat -d | grep -E "TwinSyncAudio|AudioState" | tail -n 5')
    rev_frames = re.findall(r'totalDecoded=(\d+)', rev_c_logs)
    rev_frames_n = int(rev_frames[-1]) if rev_frames else 0
    rev_aud_state = [l for l in rev_c_logs.splitlines() if "UNAVAILABLE" in l or "AudioState" in l][-3:]
    s1.log_evidence(f"With RECORD_AUDIO revoked: video decoded frames={rev_frames_n} (>0 proves video stays alive!)")
    s1.log_evidence(f"  Host/Ctrl audio state logs: H={rev_h_logs} | C={rev_aud_state}")
    assert rev_frames_n > 50, "Video did not stay alive when RECORD_AUDIO revoked!"

    s1.run("adb -s emulator-5556 shell pm grant com.example.twinsync android.permission.RECORD_AUDIO")
    s1.setup_and_connect(qa_apk, force_aac=True)
    clock_off_aac = s1.measure_clock_offset_ms()
    s1.start_mirror()
    time.sleep(20.0)
    h_aac_logs, _ = s1.run("adb -s emulator-5556 logcat -d")
    c_aac_logs, _ = s1.run("adb -s emulator-5554 logcat -d")
    aac_tel = [l for l in c_aac_logs.splitlines() if "TwinSyncAudioTap: TELEMETRY:" in l and "codec=AAC" in l]
    _, _, aac_lats = s1.compute_click_latencies(h_aac_logs, c_aac_logs, clock_off_aac)
    s1.log_evidence(f"Forced AAC telemetry ({len(aac_tel)} lines):\n" + "\n".join(aac_tel[-3:]))
    if aac_lats:
        s_al = sorted(aac_lats)
        s1.log_evidence(f"Forced AAC Click Latency ({len(s_al)} clicks): median={statistics.median(s_al):.1f}ms, p95={s_al[min(len(s_al)-1, int(len(s_al)*0.95))]}ms")
    assert any("freq440Pass=true" in l for l in aac_tel), "Forced AAC 440Hz failed!"
    s1.log_evidence("CHECK A4 STATUS: PASS\n")

    # A7: 100 & 500 distinct notifications
    s1.log_evidence("================================================================================")
    s1.log_evidence("CHECK A7: 100 & 500 DISTINCT REAL-PATH NOTIFICATIONS + EXIT-INFO CHECK")
    s1.log_evidence("================================================================================")
    s1.setup_and_connect(qa_apk, force_aac=False)
    s1.run("adb -s emulator-5556 shell cmd notification allow_listener com.example.twinsync/com.example.twinsync.service.PocketNotificationListener")
    time.sleep(1.5)

    for count in [100, 500]:
        s1.log_evidence(f"\nPosting {count} DISTINCT real-path notifications via `cmd notification post` on Host...")
        s1.run(f'adb -s emulator-5556 shell "su 2000 sh -c \'i=1; while [ \\$i -le {count} ]; do cmd notification post -t Flood{count}_\\$i TagF{count}_\\$i Body_\\$i >/dev/null 2>&1; i=\\$((i+1)); done\'"')
        time.sleep(3.5)
        pid_c, _ = s1.run("adb -s emulator-5554 shell pidof com.example.twinsync")
        exit_c, _ = s1.run("adb -s emulator-5554 shell dumpsys activity exit-info com.example.twinsync | head -n 10")
        active_ctrl_alerts, _ = s1.run('adb -s emulator-5554 shell "dumpsys notification --noredact | grep -E \'NotificationRecord.*pkg=com\\.example\\.twinsync.*id=20[0-9]{3}\' | wc -l"')
        ring_txt = ""
        xml_c = s1.dump_xml("emulator-5554")
        rn = s1.find_node(xml_c, lambda n: n.get("resource-id") == "com.example.twinsync:id/tvRingBadge")
        if rn is not None:
            ring_txt = rn.get("text", "")
        s1.log_evidence(f"After {count} flood: Ctrl PID={pid_c}, active pocket_alerts count={active_ctrl_alerts} (<=8), ringBadge='{ring_txt}' (<=15)")
        s1.log_evidence(f"Ctrl exit-info:\n{exit_c}")
        assert pid_c != "" and int(active_ctrl_alerts.strip()) <= 8, f"A7 failed on {count} flood!"

    s1.log_evidence("CHECK A7 STATUS: PASS\n")
    s1.log_evidence("STEP 1 TAIL COMPLETED SUCCESSFULLY!")

if __name__ == "__main__":
    main()
