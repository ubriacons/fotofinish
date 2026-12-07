#!/usr/bin/env python3
"""Genera due sessioni simulate (angolazione laterale + angolazione posteriore, orologi sfasati)
per provare il visualizzatore PC senza telefono.   python demo_session.py [cartella_output]"""
import json
import sys
from pathlib import Path

import numpy as np

FPS = 120
DUR = 8.0
H = 360


def make(folder, device, role, clock_shift_ns, line_delay_s, seed):
    rng = np.random.default_rng(seed)
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    n = int(FPS * DUR)
    base = 5_000_000_000_000  # tempo "master" di partenza (ns)
    t_master = base + (np.arange(n) / FPS * 1e9).astype(np.int64) + (line_delay_s * 1e9)
    local = t_master - clock_shift_ns  # il dispositivo ha un orologio diverso dal master
    img = np.full((n, H, 3), 40, np.uint8)
    img[:, :, :] += rng.integers(0, 12, (n, H, 1), dtype=np.uint8)
    arrivals = [3.12, 3.31, 3.34, 3.90, 4.62]  # secondi dopo lo start (tempo master)
    start_master = base + int(1.0 * 1e9)
    for i, ta in enumerate(arrivals):
        y0 = 30 + i * 62
        color = rng.integers(80, 255, 3)
        t_cross = 1.0 + ta  # secondi da base
        c0 = int((t_cross) * FPS)
        width = int(0.28 * FPS)
        for c in range(c0, min(n, c0 + width)):
            body = (c - c0) / width
            shade = 0.6 + 0.4 * np.sin(body * np.pi)
            img[c, y0:y0 + 50, :] = (color * shade).astype(np.uint8)
    (folder / "slit.raw").write_bytes(img.tobytes())
    (folder / "slit_ts.bin").write_bytes(local.astype(">i8").tobytes())
    meta = {
        "id": folder.name, "device": device, "role": role, "height_px": H, "columns": n, "fps": FPS,
        "clock_offset_ns": int(clock_shift_ns),
        "start_local_ns": int(start_master - clock_shift_ns) if role == "host" else int(start_master - clock_shift_ns),
        "video_start_local_ns": None, "video_offset_ms": 0, "has_video": False,
        "ts_source": "REALTIME", "line_x_frac": 0.5,
    }
    (folder / "meta.json").write_text(json.dumps(meta, indent=2))


if __name__ == "__main__":
    out = Path(sys.argv[1] if len(sys.argv) > 1 else "demo")
    # host: orologio = master. client: orologio sfasato di 12.345 s ma offset noto
    make(out / "demo_host", "PixelHost", "host", 0, 0.0, 1)
    make(out / "demo_client", "ClientDietro", "client", 12_345_000_000, 0.0, 2)
    print("create:", out / "demo_host", out / "demo_client")
