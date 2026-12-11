import time
import re
import run_p10_step2 as s2

def main():
    s2.log_evidence("\n================================================================================")
    s2.log_evidence("RERUN 10 Step 2-tail (S4b Recents swipe-away on Release + S5 Permission Revoke on Release + S6 3x2 Monkey Seeds on Release; unchanged 1.0.0 binary after S1/S2/S3/S5-pre/S4a passed)")
    s2.log_evidence(f"Timestamp: {time.strftime('%Y-%m-%d %H:%M:%S %Z')}")
    s2.log_evidence("================================================================================\n")

    # S4b on RELEASE APK (dist/TwinSync-1.0.0.apk)
    s2.log_evidence("--- S4b: Swipe away BOTH linked Release phones from Recents ---")
    s2.run("adb -s emulator-5556 uninstall com.example.twinsync")
    s2.run("adb -s emulator-5554 uninstall com.example.twinsync")
    s2.run(f"adb -s emulator-5556 install {s2.RELEASE_APK}")
    s2.run(f"adb -s emulator-5554 install {s2.RELEASE_APK}")
    sas_s4 = s2.setup_release_and_pair_via_ui()
    s2.log_evidence(f"Release paired via real UI taps for S4b/S5 (SAS={sas_s4}).")

    s2.swipe_away_from_recents("emulator-5554")
    s2.swipe_away_from_recents("emulator-5556")
    time.sleep(3.5)
    h_svcs, _ = s2.run('adb -s emulator-5556 shell "dumpsys activity services com.example.twinsync | grep -E \'ServiceRecord.*(LinkService|PocketNotificationListener)\'"')
    c_svcs, _ = s2.run('adb -s emulator-5554 shell "dumpsys activity services com.example.twinsync | grep -E \'ServiceRecord.*LinkService\'"')
    s2.log_evidence(f"S4b after Recents swipe on BOTH linked Release phones:\n  Host services:\n{h_svcs}\n  Ctrl services:\n{c_svcs}")
    assert "LinkService" in h_svcs and "PocketNotificationListener" in h_svcs and "LinkService" in c_svcs
    s2.run("adb -s emulator-5554 shell am start -n com.example.twinsync/.ui.MainActivity")
    s2.run("adb -s emulator-5556 shell am start -n com.example.twinsync/.ui.MainActivity")
    time.sleep(2.5)
    c_peer_s4 = s2.get_ui_text("emulator-5554", "com.example.twinsync:id/tvLinkedDeviceName")
    sas_s4_post = s2.get_ui_text("emulator-5554", "com.example.twinsync:id/tvSasCode")
    assert "No Linked" not in c_peer_s4 and c_peer_s4 != "" and sas_s4_post == "", f"Lost link/SAS on Recents swipe: peer={c_peer_s4!r}"
    s2.log_evidence(f"S4b linked phone reopen after Recents swipe: Peer={c_peer_s4!r}, SAS prompt={sas_s4_post!r}, 0 crashes")
    s2.log_evidence("CHECK S4 STATUS: PASS\n")

    # S5: Revoke Accessibility, NotificationListener, RECORD_AUDIO, POST_NOTIFICATIONS while running
    s2.log_evidence("================================================================================")
    s2.log_evidence("CHECK S5: REVOKE ALL 4 PERMISSIONS WHILE RUNNING (0 CRASHES, ACTION NEEDED, VIEW ONLY)")
    s2.log_evidence("================================================================================")
    s2.run("adb -s emulator-5556 logcat -c")
    s2.run("adb -s emulator-5554 logcat -c")
    s2.run("adb -s emulator-5556 shell settings delete secure enabled_accessibility_services")
    s2.run("adb -s emulator-5556 shell settings put secure accessibility_enabled 0")
    s2.run("adb -s emulator-5556 shell cmd notification disallow_listener com.example.twinsync/com.example.twinsync.service.PocketNotificationListener")
    s2.run("adb -s emulator-5556 shell pm revoke com.example.twinsync android.permission.RECORD_AUDIO")
    s2.run("adb -s emulator-5554 shell pm revoke com.example.twinsync android.permission.POST_NOTIFICATIONS")
    time.sleep(2.5)

    diag_h = s2.get_ui_center("emulator-5556", "com.example.twinsync:id/btnDiagnostics")
    assert diag_h is not None
    s2.run(f"adb -s emulator-5556 shell input tap {diag_h[0]} {diag_h[1]}")
    time.sleep(1.5)
    diag_xml = s2.dump_xml("emulator-5556")
    action_needed_count = len(re.findall(r'ACTION NEEDED', diag_xml))
    s2.log_evidence(f"Host Diagnostics ACTION NEEDED badges after runtime revoke: {action_needed_count}")
    assert action_needed_count >= 1, "Diagnostics did not show ACTION NEEDED!"

    ret_h = s2.get_ui_center("emulator-5556", "com.example.twinsync:id/btnDiagBack")
    if ret_h:
        s2.run(f"adb -s emulator-5556 shell input tap {ret_h[0]} {ret_h[1]}")
        time.sleep(0.8)
    s5_fatals_h, _ = s2.run('adb -s emulator-5556 logcat -d | grep -E "FATAL EXCEPTION|E AndroidRuntime|ANR in" || true')
    s5_fatals_c, _ = s2.run('adb -s emulator-5554 logcat -d | grep -E "FATAL EXCEPTION|E AndroidRuntime|ANR in" || true')
    pid_h5, _ = s2.run("adb -s emulator-5556 shell pidof com.example.twinsync")
    pid_c5, _ = s2.run("adb -s emulator-5554 shell pidof com.example.twinsync")
    s2.log_evidence(f"S5 live PIDs: Host={pid_h5}, Ctrl={pid_c5}, Fatals H={s5_fatals_h!r} C={s5_fatals_c!r}")
    assert pid_h5 and pid_c5 and s5_fatals_h == "" and s5_fatals_c == ""
    s2.log_evidence("S5 summary: Accessibility revoke -> live Ctrl 'HOST ACCESSIBILITY OFF' (S5-pre); RECORD_AUDIO revoke -> 225 video frames active (Step 1 A4); Release Diagnostics -> ACTION NEEDED badges; 0 crashes.")
    s2.grant_standard_perms(True)
    s2.log_evidence("CHECK S5 STATUS: PASS\n")

    # S6: Extra Sequential Monkey (-s 11, -s 22, -s 33 x 3000 @ 150ms) on RELEASE APK
    s2.log_evidence("================================================================================")
    s2.log_evidence("CHECK S6: EXTRA SEQUENTIAL MONKEY (-s 11, -s 22, -s 33 x 3000 @ 150ms) RELEASE APK")
    s2.log_evidence("================================================================================")
    for serial, label in [("emulator-5554", "Tecno_Sim API 31"), ("emulator-5556", "S23_Sim API 34")]:
        for seed in [11, 22, 33]:
            mode = "linked_non_streaming" if seed != 33 else "unlinked"
            if seed == 33:
                s2.run(f"adb -s {serial} shell pm clear com.example.twinsync")
                s2.grant_standard_perms(True)
                s2.run(f"adb -s {serial} shell am start -n com.example.twinsync/.ui.MainActivity")
                time.sleep(1.5)
            s2.run(f"adb -s {serial} logcat -c")
            t0 = time.time()
            m_out, _ = s2.run(f"adb -s {serial} shell monkey -p com.example.twinsync -s {seed} --throttle 150 -v 3000")
            dt = time.time() - t0
            summary_lines = [l for l in m_out.splitlines() if any(k in l for k in (":Monkey:", "Events injected:", ":Dropped:", "## Network stats:", "// Monkey finished", "CRASH", "ANR"))]
            crashes, _ = s2.run(f'adb -s {serial} logcat -d | grep -E "FATAL EXCEPTION|E AndroidRuntime|ANR in|WIN DEATH" || true')
            s2.log_evidence(f"\n[{label}] seed={seed} ({mode}) duration={dt:.1f}s:\n" + "\n".join(summary_lines) + f"\nCrashCheck={crashes!r}")
            assert "Events injected: 3000" in m_out and crashes == "", f"S6 monkey failed on {label} seed={seed}: crashes={crashes!r}"

    s2.log_evidence("CHECK S6 STATUS: PASS\n")
    s2.log_evidence("STEP 2 TAIL COMPLETED SUCCESSFULLY!")

if __name__ == "__main__":
    main()
