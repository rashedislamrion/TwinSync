#!/usr/bin/env python3
"""
TwinSync PART 1 Network Impairment Proxy (TCP control + bidirectional UDP media/audio).

Routing for two emulators via QEMU host-loopback (10.0.2.2):
  Host emulator:
    adb -s <host> forward tcp:45883 tcp:45873
    adb -s <host> emu redir add udp:45884:45874
    app extras: udp_local_port=45874, udp_peer_override=10.0.2.2:45875
  Controller emulator:
    adb -s <ctrl> emu redir add udp:45885:45875
    app extras: connect_host=10.0.2.2:45873, udp_local_port=45875, udp_peer_override=10.0.2.2:45874

Proxy sockets on Mac:
  TCP listen 127.0.0.1:45873 -> relays to 127.0.0.1:45883 (Ctrl <-> Host control channel)
  UDP listen 0.0.0.0:45875   -> forwards to 127.0.0.1:45885 (Host -> Ctrl video/audio)
  UDP listen 0.0.0.0:45874   -> forwards to 127.0.0.1:45884 (Ctrl -> Host hello/keepalive/nack/stats)
  Control socket 127.0.0.1:45890 -> SET_PROFILE <NAME> / STATS / STOP
"""

import argparse
import heapq
import json
import random
import signal
import socket
import sys
import threading
import time

PROFILES = {
    "CLEAN": {
        "loss": 0.0,
        "burst_interval_s": None,
        "burst_min": 0,
        "burst_max": 0,
        "jitter_base_ms": 0.0,
        "jitter_span_ms": 0.0,
        "reorder_prob": 0.0,
        "cap_mbps": None,
        "blackout_period_s": None,
        "blackout_dur_s": 0.0,
        "tcp_stall_period_s": None,
        "tcp_stall_dur_s": 0.0,
    },
    "HOME_WIFI_BAD": {
        "loss": 0.03,
        "burst_interval_s": 2.0,
        "burst_min": 8,
        "burst_max": 20,
        "jitter_base_ms": 30.0,
        "jitter_span_ms": 40.0,
        "reorder_prob": 0.02,
        "cap_mbps": 6.0,
        "blackout_period_s": None,
        "blackout_dur_s": 0.0,
        "tcp_stall_period_s": None,
        "tcp_stall_dur_s": 0.0,
    },
    "WEAK": {
        "loss": 0.08,
        "burst_interval_s": None,
        "burst_min": 0,
        "burst_max": 0,
        "jitter_base_ms": 80.0,
        "jitter_span_ms": 80.0,
        "reorder_prob": 0.0,
        "cap_mbps": 2.0,
        "blackout_period_s": None,
        "blackout_dur_s": 0.0,
        "tcp_stall_period_s": None,
        "tcp_stall_dur_s": 0.0,
    },
    "BLACKOUT": {
        "loss": 0.0,
        "burst_interval_s": None,
        "burst_min": 0,
        "burst_max": 0,
        "jitter_base_ms": 0.0,
        "jitter_span_ms": 0.0,
        "reorder_prob": 0.0,
        "cap_mbps": None,
        "blackout_period_s": 20.0,
        "blackout_dur_s": 1.5,
        "tcp_stall_period_s": None,
        "tcp_stall_dur_s": 0.0,
    },
    "CONTROL_STALL": {
        "loss": 0.0,
        "burst_interval_s": None,
        "burst_min": 0,
        "burst_max": 0,
        "jitter_base_ms": 5.0,
        "jitter_span_ms": 5.0,
        "reorder_prob": 0.0,
        "cap_mbps": None,
        "blackout_period_s": None,
        "blackout_dur_s": 0.0,
        "tcp_stall_period_s": 60.0,
        "tcp_stall_dur_s": 3.0,
    },
}


class NetShim:
    def __init__(self, profile_name="CLEAN", stats_out=None, tcp_listen=45873, tcp_upstream=45883,
                 udp_h2c_listen=45875, udp_h2c_dst=45885, udp_c2h_listen=45874, udp_c2h_dst=45884,
                 ctrl_port=45890):
        self.profile_lock = threading.Lock()
        self.set_profile(profile_name)
        self.stats_out = stats_out
        self.tcp_listen = tcp_listen
        self.tcp_upstream = tcp_upstream
        self.udp_h2c_listen = udp_h2c_listen
        self.udp_h2c_dst = ("127.0.0.1", udp_h2c_dst)
        self.udp_c2h_listen = udp_c2h_listen
        self.udp_c2h_dst = ("127.0.0.1", udp_c2h_dst)
        self.ctrl_port = ctrl_port

        self.stop_event = threading.Event()
        self.start_mono = time.monotonic()
        self.rng = random.Random(1103)

        self.stats_lock = threading.Lock()
        self.counters = {
            "h2c_rx": 0, "h2c_fwd": 0, "h2c_drop": 0, "h2c_reord": 0, "h2c_bytes": 0,
            "c2h_rx": 0, "c2h_fwd": 0, "c2h_drop": 0, "c2h_reord": 0, "c2h_bytes": 0,
            "tcp_h2c_bytes": 0, "tcp_c2h_bytes": 0, "tcp_stalls": 0,
        }
        self._sockets = []

    def set_profile(self, name):
        name = name.upper()
        if name not in PROFILES:
            raise ValueError(f"Unknown profile: {name}")
        with self.profile_lock:
            self.profile_name = name
            self.profile = dict(PROFILES[name])
            self.profile_changed_at = time.monotonic()

    def _get_profile(self):
        with self.profile_lock:
            return self.profile_name, dict(self.profile), self.profile_changed_at

    def _udp_worker(self, direction, listen_port, dst_addr):
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 2 * 1024 * 1024)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 2 * 1024 * 1024)
        except OSError:
            pass
        sock.bind(("0.0.0.0", listen_port))
        sock.settimeout(0.2)
        self._sockets.append(sock)

        send_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            send_sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 2 * 1024 * 1024)
        except OSError:
            pass
        self._sockets.append(send_sock)

        queue = []
        q_lock = threading.Lock()
        seq = 0
        next_pace_mono = time.monotonic()
        next_burst_mono = time.monotonic() + 2.0
        burst_rem = 0

        def sender_loop():
            while not self.stop_event.is_set():
                due = None
                pkt = None
                with q_lock:
                    if queue:
                        due = queue[0][0]
                        if due <= time.monotonic():
                            _, _, pkt = heapq.heappop(queue)
                if pkt is not None:
                    try:
                        send_sock.sendto(pkt, dst_addr)
                        with self.stats_lock:
                            self.counters[f"{direction}_fwd"] += 1
                            self.counters[f"{direction}_bytes"] += len(pkt)
                    except OSError:
                        pass
                else:
                    wait = min(0.005, max(0.0005, (due - time.monotonic()) if due else 0.005))
                    time.sleep(wait)

        st = threading.Thread(target=sender_loop, daemon=True, name=f"netshim-udp-tx-{direction}")
        st.start()

        while not self.stop_event.is_set():
            try:
                data, _ = sock.recvfrom(4096)
            except socket.timeout:
                continue
            except OSError:
                break

            now = time.monotonic()
            with self.stats_lock:
                self.counters[f"{direction}_rx"] += 1

            pname, prof, pstart = self._get_profile()

            # Outage check (e.g., 1.5s every 20s -> active blackout during last 1.5s of period)
            b_period = prof["blackout_period_s"]
            if b_period and ((now - pstart) % b_period) >= (b_period - prof["blackout_dur_s"]):
                with self.stats_lock:
                    self.counters[f"{direction}_drop"] += 1
                continue

            # Burst loss scheduler (HOME_WIFI_BAD)
            if prof["burst_interval_s"]:
                if now >= next_burst_mono:
                    burst_rem = self.rng.randint(prof["burst_min"], prof["burst_max"])
                    next_burst_mono = now + self.rng.uniform(0.85, 1.15) * prof["burst_interval_s"]
                if burst_rem > 0:
                    burst_rem -= 1
                    with self.stats_lock:
                        self.counters[f"{direction}_drop"] += 1
                    continue

            # Random loss
            if prof["loss"] > 0.0 and self.rng.random() < prof["loss"]:
                with self.stats_lock:
                    self.counters[f"{direction}_drop"] += 1
                continue

            # Rate cap + jitter + reordering
            base_delay = 0.0
            if prof["jitter_base_ms"] > 0.0 or prof["jitter_span_ms"] > 0.0:
                j_ms = prof["jitter_base_ms"] + self.rng.uniform(-prof["jitter_span_ms"], prof["jitter_span_ms"])
                base_delay = max(0.0, j_ms) / 1000.0

            reordered = False
            if prof["reorder_prob"] > 0.0 and self.rng.random() < prof["reorder_prob"]:
                base_delay += 0.045
                reordered = True
                with self.stats_lock:
                    self.counters[f"{direction}_reord"] += 1

            if prof["cap_mbps"]:
                bytes_per_sec = (prof["cap_mbps"] * 1_000_000.0) / 8.0
                next_pace_mono = max(now, next_pace_mono) + (len(data) / bytes_per_sec)
                deliver_at = max(now + base_delay, next_pace_mono + (0.045 if reordered else 0.0))
            else:
                deliver_at = now + base_delay

            with q_lock:
                if len(queue) >= 350:
                    # Drop tail if shaper queue is severely backlogged
                    with self.stats_lock:
                        self.counters[f"{direction}_drop"] += 1
                else:
                    seq += 1
                    heapq.heappush(queue, (deliver_at, seq, data))

    def _tcp_relay_half(self, src, dst, stat_key):
        src.settimeout(0.5)
        stall_next_at = time.monotonic() + 20.0  # first stall at ~20s in CONTROL_STALL, then every 60s
        try:
            while not self.stop_event.is_set():
                try:
                    chunk = src.recv(16384)
                except socket.timeout:
                    continue
                if not chunk:
                    break
                _, prof, _ = self._get_profile()
                stall_period = prof["tcp_stall_period_s"]
                now = time.monotonic()
                if stall_period and now >= stall_next_at:
                    with self.stats_lock:
                        self.counters["tcp_stalls"] += 1
                    stall_next_at = now + stall_period
                    # Hold bytes without closing TCP for stall_dur_s
                    time.sleep(prof["tcp_stall_dur_s"])
                dst.sendall(chunk)
                with self.stats_lock:
                    self.counters[stat_key] += len(chunk)
        except OSError:
            pass
        finally:
            try:
                src.shutdown(socket.SHUT_RD)
            except OSError:
                pass
            try:
                dst.shutdown(socket.SHUT_WR)
            except OSError:
                pass

    def _tcp_server(self):
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("127.0.0.1", self.tcp_listen))
        srv.listen(16)
        srv.settimeout(0.5)
        self._sockets.append(srv)

        def handle(client):
            client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            upstream = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            try:
                upstream.settimeout(3.0)
                upstream.connect(("127.0.0.1", self.tcp_upstream))
                upstream.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                client.close()
                upstream.close()
                return
            t1 = threading.Thread(target=self._tcp_relay_half, args=(client, upstream, "tcp_c2h_bytes"), daemon=True)
            t2 = threading.Thread(target=self._tcp_relay_half, args=(upstream, client, "tcp_h2c_bytes"), daemon=True)
            t1.start()
            t2.start()
            t1.join()
            t2.join()
            client.close()
            upstream.close()

        while not self.stop_event.is_set():
            try:
                cli, _ = srv.accept()
                threading.Thread(target=handle, args=(cli,), daemon=True).start()
            except socket.timeout:
                continue
            except OSError:
                break

    def _ctrl_server(self):
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("127.0.0.1", self.ctrl_port))
        srv.listen(4)
        srv.settimeout(0.5)
        self._sockets.append(srv)
        while not self.stop_event.is_set():
            try:
                cli, _ = srv.accept()
                data = cli.recv(1024).decode("utf-8", errors="ignore").strip()
                if data.startswith("SET_PROFILE "):
                    p = data.split(None, 1)[1].strip()
                    self.set_profile(p)
                    cli.sendall(f"OK {p}\n".encode())
                elif data == "STATS":
                    with self.stats_lock:
                        snap = dict(self.counters)
                    cli.sendall((json.dumps(snap) + "\n").encode())
                elif data == "STOP":
                    cli.sendall(b"BYE\n")
                    self.stop_event.set()
                else:
                    cli.sendall(b"ERR\n")
                cli.close()
            except socket.timeout:
                continue
            except OSError:
                break

    def _stats_reporter(self):
        prev = dict(self.counters)
        last_t = time.monotonic()
        while not self.stop_event.is_set():
            time.sleep(5.0)
            now = time.monotonic()
            dt = max(0.1, now - last_t)
            last_t = now
            with self.stats_lock:
                cur = dict(self.counters)
            dh_rx = cur["h2c_rx"] - prev["h2c_rx"]
            dh_drop = cur["h2c_drop"] - prev["h2c_drop"]
            dh_reord = cur["h2c_reord"] - prev["h2c_reord"]
            dh_kbps = ((cur["h2c_bytes"] - prev["h2c_bytes"]) * 8.0) / (dt * 1000.0)
            loss_pct = (100.0 * dh_drop / dh_rx) if dh_rx > 0 else 0.0
            row = {
                "t": round(now - self.start_mono, 1),
                "profile": self.profile_name,
                "h2c_rx": dh_rx,
                "h2c_drop": dh_drop,
                "h2c_loss_pct": round(loss_pct, 2),
                "h2c_reord": dh_reord,
                "h2c_kbps": round(dh_kbps, 1),
                "tcp_c2h_B": cur["tcp_c2h_bytes"] - prev["tcp_c2h_bytes"],
                "tcp_h2c_B": cur["tcp_h2c_bytes"] - prev["tcp_h2c_bytes"],
                "tcp_stalls": cur["tcp_stalls"],
            }
            prev = cur
            line = json.dumps(row)
            print(f"[netshim] {line}", flush=True)
            if self.stats_out:
                with open(self.stats_out, "a") as f:
                    f.write(line + "\n")

    def start(self):
        threads = [
            threading.Thread(target=self._tcp_server, daemon=True, name="netshim-tcp"),
            threading.Thread(target=self._udp_worker, args=("h2c", self.udp_h2c_listen, self.udp_h2c_dst), daemon=True, name="netshim-h2c"),
            threading.Thread(target=self._udp_worker, args=("c2h", self.udp_c2h_listen, self.udp_c2h_dst), daemon=True, name="netshim-c2h"),
            threading.Thread(target=self._ctrl_server, daemon=True, name="netshim-ctrl"),
            threading.Thread(target=self._stats_reporter, daemon=True, name="netshim-stats"),
        ]
        for t in threads:
            t.start()
        return threads

    def stop(self):
        self.stop_event.set()
        for s in self._sockets:
            try:
                s.close()
            except OSError:
                pass


def send_shim_cmd(cmd, port=45890):
    s = socket.create_connection(("127.0.0.1", port), timeout=2.0)
    s.sendall((cmd + "\n").encode())
    resp = s.recv(4096).decode("utf-8", errors="ignore").strip()
    s.close()
    return resp


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--profile", default="CLEAN", choices=list(PROFILES.keys()))
    ap.add_argument("--stats-out", default=None)
    args = ap.parse_args()

    shim = NetShim(profile_name=args.profile, stats_out=args.stats_out)

    def _sig(*_):
        shim.stop()
        sys.exit(0)

    signal.signal(signal.SIGINT, _sig)
    signal.signal(signal.SIGTERM, _sig)

    shim.start()
    print(f"[netshim] started profile={args.profile} tcp=45873->45883 h2c=45875->45885 c2h=45874->45884 ctrl=45890", flush=True)
    while not shim.stop_event.is_set():
        time.sleep(0.5)


if __name__ == "__main__":
    main()
