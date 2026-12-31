#!/usr/bin/env python3
"""
ZhiBo MultiBoxSync PC Slave Simulator (UDP 45678).
Speaks the exact MultiBoxSync protocol (ping/pong NTP clock lock, 2-phase Frame-0
PREPARE/READY/GO barrier, continuous zero-drift loop clock) so you can test
frame-level sync side-by-side with 1 physical RK3528 box + PC.

Usage:
    python tools/pc_sync_sim.py --master 192.168.1.11 --group 1 --fps 30 --duration 10.0
    python tools/pc_sync_sim.py --master 192.168.1.11 --headless --seconds 12
"""
import argparse
import json
import socket
import sys
import threading
import time
import uuid

SYNC_PORT = 45678
LONG_MIN = -9223372036854775808


class SyncSlaveEngine:
    def __init__(self, master_ip: str, group_id: int, sim_decode_ms: int = 40):
        self.master_ip = master_ip
        self.group_id = group_id
        self.sim_decode_ms = max(0, sim_decode_ms)
        self.node_id = "pc-" + uuid.uuid4().hex[:5]
        self.lock = threading.Lock()
        self.running = True

        self.samples = []  # (rtt_ns, offset_ns)
        self.clock_synced = False
        self.clock_offset_ns = 0
        self.best_rtt_ns = 0

        self.master_phase = "idle"
        self.master_idx = -1
        self.master_pos_ms = 0
        self.master_dur_ms = 0
        self.master_kind = ""
        self.master_blank = False
        self.master_anchor_ns = LONG_MIN
        self.active_bseq = 0
        self.last_ready_bseq = -1
        self.last_hb_rx_ts = 0.0
        self.barrier_events = []  # list of (bseq, ready_sent_ms, go_rx_ms, lead_ms)
        self._barrier_t0 = {}

        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            self.sock.bind(("", 0))  # Ephemeral port works for unicast ping/pong & ready
        except OSError:
            self.sock.bind(("", 0))
        self.sock.settimeout(0.2)

        # Also listen on SYNC_PORT for Master broadcasts if available
        self.bcast_sock = None
        try:
            bs = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            bs.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            bs.bind(("", SYNC_PORT))
            bs.settimeout(0.2)
            self.bcast_sock = bs
        except OSError:
            self.bcast_sock = None

    def start(self):
        threading.Thread(target=self._rx_loop, args=(self.sock,), daemon=True).start()
        if self.bcast_sock is not None:
            threading.Thread(target=self._rx_loop, args=(self.bcast_sock,), daemon=True).start()
        threading.Thread(target=self._ping_loop, daemon=True).start()

    def stop(self):
        self.running = False
        try:
            self.sock.close()
        except OSError:
            pass
        if self.bcast_sock is not None:
            try:
                self.bcast_sock.close()
            except OSError:
                pass

    def local_start_anchor_ns(self) -> int:
        with self.lock:
            if not self.clock_synced or self.master_anchor_ns == LONG_MIN:
                return LONG_MIN
            return self.master_anchor_ns - self.clock_offset_ns

    def snapshot(self):
        with self.lock:
            return {
                "node_id": self.node_id,
                "synced": self.clock_synced,
                "rtt_ms": self.best_rtt_ns / 1e6 if self.clock_synced else -1.0,
                "offset_ms": self.clock_offset_ns / 1e6,
                "phase": self.master_phase,
                "idx": self.master_idx,
                "pos_ms": self.master_pos_ms,
                "dur_ms": self.master_dur_ms,
                "kind": self.master_kind,
                "blank": self.master_blank,
                "bseq": self.active_bseq,
                "anchor_ns": self.master_anchor_ns,
                "local_anchor_ns": (self.master_anchor_ns - self.clock_offset_ns)
                if (self.clock_synced and self.master_anchor_ns != LONG_MIN)
                else LONG_MIN,
                "hb_age_ms": (time.monotonic() - self.last_hb_rx_ts) * 1000.0 if self.last_hb_rx_ts else -1.0,
            }

    def _send(self, payload: dict):
        data = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        try:
            self.sock.sendto(data, (self.master_ip, SYNC_PORT))
        except OSError:
            pass

    def _ping_loop(self):
        while self.running:
            with self.lock:
                idx = self.master_idx
                ph = self.master_phase
            self._send({
                "t": "ping",
                "g": self.group_id,
                "sid": self.node_id,
                "t1": time.perf_counter_ns(),
                "drift": 0,
                "idx": idx,
                "ph": ph,
            })
            time.sleep(0.5)

    def _send_ready_after_decode(self, bseq: int, idx: int):
        if self.sim_decode_ms > 0:
            time.sleep(self.sim_decode_ms / 1000.0)
        for _ in range(15):
            if not self.running:
                return
            with self.lock:
                if self.active_bseq != bseq or self.master_anchor_ns != LONG_MIN:
                    return
            self._send({
                "t": "ready",
                "g": self.group_id,
                "sid": self.node_id,
                "bseq": bseq,
                "idx": idx,
            })
            time.sleep(0.06)

    def _rx_loop(self, sock: socket.socket):
        while self.running:
            try:
                raw, addr = sock.recvfrom(2048)
            except socket.timeout:
                continue
            except OSError:
                break
            rx_ns = time.perf_counter_ns()
            try:
                msg = json.loads(raw.decode("utf-8", errors="ignore"))
            except ValueError:
                continue
            if msg.get("g") != self.group_id:
                continue
            t = msg.get("t", "")
            if t == "pong" and addr[0] == self.master_ip:
                t1 = int(msg.get("t1", 0))
                t2 = int(msg.get("t2", 0))
                t3 = int(msg.get("t3", 0))
                rtt_ns = max(0, (rx_ns - t1) - (t3 - t2))
                offset_ns = ((t2 - t1) + (t3 - rx_ns)) // 2
                with self.lock:
                    self.samples.append((rtt_ns, offset_ns))
                    if len(self.samples) > 16:
                        self.samples.pop(0)
                    best = min(self.samples, key=lambda x: x[0])
                    self.best_rtt_ns = best[0]
                    self.clock_offset_ns = best[1]
                    self.clock_synced = True
            elif t == "hb" and addr[0] == self.master_ip:
                idx = int(msg.get("idx", -1))
                ph = str(msg.get("ph", "idle"))
                pos = int(msg.get("pos", 0))
                dur = int(msg.get("dur", 0))
                mk = str(msg.get("mk", ""))
                anc = int(msg.get("anc", LONG_MIN))
                bseq = int(msg.get("bseq", 0))
                blk = bool(msg.get("blk", False))
                trigger_ready = False
                with self.lock:
                    prev_anc = self.master_anchor_ns
                    prev_idx = self.master_idx
                    self.master_idx = idx
                    self.master_phase = ph
                    self.master_pos_ms = pos
                    if dur > 0:
                        self.master_dur_ms = dur
                    elif idx != prev_idx:
                        self.master_dur_ms = 0
                    self.master_kind = mk
                    self.master_blank = blk
                    self.master_anchor_ns = anc
                    self.last_hb_rx_ts = time.monotonic()
                    if bseq > 0 and bseq != self.active_bseq:
                        self.active_bseq = bseq
                        self._barrier_t0[bseq] = rx_ns
                    if bseq > 0 and anc == LONG_MIN and bseq != self.last_ready_bseq:
                        self.last_ready_bseq = bseq
                        trigger_ready = True
                    if prev_anc == LONG_MIN and anc != LONG_MIN and bseq > 0:
                        local_go = anc - self.clock_offset_ns
                        lead_ms = (local_go - rx_ns) / 1e6
                        prep_ms = (rx_ns - self._barrier_t0.get(bseq, rx_ns)) / 1e6
                        self.barrier_events.append((bseq, prep_ms, lead_ms))
                        print(
                            f"[BARRIER GO] bseq={bseq} idx={idx} prepWait={prep_ms:.1f}ms "
                            f"goLead={lead_ms:.1f}ms rtt={self.best_rtt_ns/1e6:.2f}ms",
                            flush=True,
                        )
                if trigger_ready:
                    threading.Thread(
                        target=self._send_ready_after_decode, args=(bseq, idx), daemon=True
                    ).start()


def run_gui(engine: SyncSlaveEngine, fps: float, duration_s: float):
    import tkinter as tk

    root = tk.Tk()
    root.title(f"ZhiBo PC Sync Slave ({engine.node_id}) -> {engine.master_ip}")
    root.geometry("960x540")
    root.configure(bg="#090D16")

    canvas = tk.Canvas(root, bg="#090D16", highlightthickness=0)
    canvas.pack(fill=tk.BOTH, expand=True)

    total_frames = max(1, int(round(fps * duration_s)))
    cycle_ns = int(round(duration_s * 1e9))

    def tick():
        st = engine.snapshot()
        w = max(400, canvas.winfo_width())
        h = max(300, canvas.winfo_height())
        canvas.delete("all")

        # Prefer live duration reported by Master in hb.dur; fall back to --duration CLI arg
        eff_dur_s = (st["dur_ms"] / 1000.0) if st["dur_ms"] > 0 else duration_s
        eff_total_frames = max(1, int(round(fps * eff_dur_s)))
        eff_cycle_ns = max(1_000_000, int(round(eff_dur_s * 1e9)))

        now_ns = time.perf_counter_ns()
        loc_anc = st["local_anchor_ns"]

        if st["blank"]:
            canvas.create_rectangle(0, 0, w, h, fill="#000000", outline="")
            canvas.create_text(w // 2, h // 2, text="BLANK", fill="#334155", font=("Consolas", 48, "bold"))
        elif loc_anc == LONG_MIN:
            canvas.create_text(
                w // 2,
                h // 2 - 20,
                text=f"HOLDING FRAME 0 (bseq={st['bseq']} idx={st['idx']})",
                fill="#38BDF8",
                font=("Consolas", 26, "bold"),
            )
            canvas.create_text(
                w // 2,
                h // 2 + 30,
                text=f"phase={st['phase']} | synced={st['synced']} | rtt={st['rtt_ms']:.2f}ms",
                fill="#94A3B8",
                font=("Consolas", 16),
            )
        else:
            elapsed_ns = now_ns - loc_anc
            if elapsed_ns < 0:
                rem_ms = -elapsed_ns / 1e6
                canvas.create_text(
                    w // 2,
                    h // 2,
                    text=f"ARMED FRAME #0000  T-{rem_ms:05.1f} ms",
                    fill="#FACC15",
                    font=("Consolas", 36, "bold"),
                )
            else:
                loop_idx = elapsed_ns // eff_cycle_ns
                in_cycle_ns = elapsed_ns % eff_cycle_ns
                frame_num = int((in_cycle_ns / 1e9) * fps) % eff_total_frames
                elapsed_ms = in_cycle_ns / 1e6

                # Flash bright green on Frame 0..1 of every loop, amber on every whole second
                bg = "#090D16"
                if frame_num <= 1:
                    bg = "#065F46"
                elif frame_num % int(round(fps)) == 0:
                    bg = "#1E293B"
                canvas.create_rectangle(0, 0, w, h, fill=bg, outline="")

                # Giant frame number (or IMAGE countdown)
                is_img = st["kind"] in ("image", "welcome")
                if is_img:
                    rem_s = max(0.0, eff_dur_s - (elapsed_ms / 1000.0))
                    main_txt = f"IMG {rem_s:04.1f}s"
                else:
                    main_txt = f"#{frame_num:04d}"
                canvas.create_text(
                    w // 2,
                    int(h * 0.36),
                    text=main_txt,
                    fill="#F8FAFC",
                    font=("Consolas", int(min(w, h) * 0.22), "bold"),
                )
                canvas.create_text(
                    w // 2,
                    int(h * 0.62),
                    text=f"LOOP {loop_idx}  |  {elapsed_ms/1000.0:05.2f}s / {eff_dur_s:05.2f}s  |  IDX {st['idx']} ({st['kind'] or 'video'})",
                    fill="#38BDF8",
                    font=("Consolas", 21, "bold"),
                )

                # Moving progress bar for slow-motion camera comparison
                bar_y1, bar_y2 = int(h * 0.74), int(h * 0.82)
                margin = 60
                bar_w = w - 2 * margin
                canvas.create_rectangle(margin, bar_y1, w - margin, bar_y2, fill="#1E293B", outline="#475569", width=2)
                frac = min(1.0, max(0.0, in_cycle_ns / eff_cycle_ns))
                x_pos = margin + int(bar_w * frac)
                canvas.create_rectangle(margin, bar_y1, x_pos, bar_y2, fill="#0D9488", outline="")
                canvas.create_rectangle(x_pos - 10, bar_y1 - 8, x_pos + 10, bar_y2 + 8, fill="#2DD4BF", outline="")

        # Telemetry footer
        footer = (
            f"PC Slave {st['node_id']} | Master {engine.master_ip} | "
            f"RTT={st['rtt_ms']:.2f}ms | bseq={st['bseq']} | phase={st['phase']} | hbAge={st['hb_age_ms']:.0f}ms"
        )
        canvas.create_text(w // 2, h - 24, text=footer, fill="#94A3B8", font=("Consolas", 13))
        root.after(8, tick)

    root.protocol("WM_DELETE_WINDOW", lambda: (engine.stop(), root.destroy()))
    root.after(10, tick)
    root.mainloop()


def run_headless(engine: SyncSlaveEngine, seconds: float):
    t_end = time.monotonic() + seconds
    while time.monotonic() < t_end:
        st = engine.snapshot()
        loc = st["local_anchor_ns"]
        el_ms = (time.perf_counter_ns() - loc) / 1e6 if loc != LONG_MIN else -1.0
        print(
            f"synced={st['synced']} rtt={st['rtt_ms']:.2f}ms phase={st['phase']} "
            f"idx={st['idx']} bseq={st['bseq']} elapsed={el_ms:.1f}ms",
            flush=True,
        )
        time.sleep(1.0)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--master", default="192.168.1.11", help="Master box IP")
    ap.add_argument("--group", type=int, default=1, help="Sync group ID (1..99)")
    ap.add_argument("--fps", type=float, default=30.0, help="Test video FPS")
    ap.add_argument("--duration", type=float, default=10.0, help="Test video duration in seconds")
    ap.add_argument("--decode-ms", type=int, default=40, help="Simulated Frame-0 decode delay (ms)")
    ap.add_argument("--headless", action="store_true", help="Run CLI telemetry mode without GUI")
    ap.add_argument("--seconds", type=float, default=10.0, help="Duration for --headless mode")
    args = ap.parse_args()

    eng = SyncSlaveEngine(args.master, args.group, args.decode_ms)
    eng.start()
    try:
        if args.headless:
            run_headless(eng, args.seconds)
        else:
            run_gui(eng, args.fps, args.duration)
    finally:
        eng.stop()


if __name__ == "__main__":
    main()
