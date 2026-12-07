#!/usr/bin/env python3
"""
FotoFinish PC - scarica le sessioni dai telefoni e le rivede, anche con due angolazioni
allineate sulla stessa base temporale.

  python photofinish_pc.py fetch 192.168.43.1 [--out sessioni]   scarica tutte le sessioni dal telefono
  python photofinish_pc.py view  sessioni/<id> [sessioni/<id2>]   visualizzatore (2 sessioni = 2 angolazioni)
  python photofinish_pc.py bibs  <fotofinish> <video> --axis y --line 0.7   legge i pettorali (EasyOCR) e li abbina
  python photofinish_pc.py compose arrivo.mp4 <fotofinish> <video2> [<video3>] --from 118 --dur 8 --slow 4
                                       video affiancati e sincronizzati (richiede ffmpeg)

Formato sessione (vedi README): meta.json, slit.raw (colonne RGB), slit_ts.bin (int64 big-endian, ns).
Dipendenze: numpy, pillow  (opzionale: opencv-python per i fotogrammi video, tasto V)
"""
import argparse
import csv
import json
import os
import re
import shutil
import subprocess
import sys
import urllib.request
from pathlib import Path

import numpy as np
from PIL import Image

STEPS_MS = [1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000]


class Session:
    def __init__(self, folder):
        self.dir = Path(folder)
        self.meta = json.loads((self.dir / "meta.json").read_text())
        h = int(self.meta.get("height_px") or 0)
        self.has_slit = h > 0 and (self.dir / "slit.raw").exists() and (self.dir / "slit_ts.bin").exists()
        self.offset = int(self.meta.get("clock_offset_ns", 0))
        start = self.meta.get("start_local_ns")
        vstart = self.meta.get("video_start_local_ns")
        if self.has_slit:
            ts = np.fromfile(self.dir / "slit_ts.bin", dtype=">i8").astype(np.int64)
            raw = np.fromfile(self.dir / "slit.raw", dtype=np.uint8)
            n = min(len(ts), raw.size // (h * 3), self.meta.get("columns") or len(ts))
            self.ts = ts[:n]
            self.h = h
            # (altezza, colonne, 3)
            self.img = np.transpose(raw[: n * h * 3].reshape(n, h, 3), (1, 0, 2))
            self.cols = n
            self.dt_ns = (self.ts[-1] - self.ts[0]) / max(1, n - 1)
            ref0 = int(self.ts[0])
        else:  # sessione SOLO VIDEO: nessuna striscia
            self.ts = np.zeros(0, np.int64)
            self.h = 0
            self.img = None
            self.cols = 0
            self.dt_ns = 0.0
            ref0 = int(vstart) if vstart is not None else 0
        self.t0 = int(start) if start is not None else ref0
        self.has_start = start is not None

    def col_for_time(self, local_ns):
        i = int(np.searchsorted(self.ts, local_ns))
        return min(max(i, 0), self.cols - 1)

    def rel_s(self, col):
        return (int(self.ts[col]) - self.t0) / 1e9

    def video_ms(self, local_ns):
        vs = self.meta.get("video_start_local_ns")
        if vs is None or not self.meta.get("has_video"):
            return None
        return (local_ns - vs) / 1e6 + self.meta.get("video_offset_ms", 0)


def aligned_columns(base, other):
    """Per ogni colonna di `base`, la colonna di `other` piu' vicina nello stesso istante master."""
    target_other_local = base.ts + base.offset - other.offset
    idx = np.searchsorted(other.ts, target_other_local)
    idx = np.clip(idx, 0, other.cols - 1)
    prev = np.clip(idx - 1, 0, other.cols - 1)
    better_prev = np.abs(other.ts[prev] - target_other_local) < np.abs(other.ts[idx] - target_other_local)
    return np.where(better_prev, prev, idx)


def render_strip(session, c0, c1, width, height, col_map=None):
    """Immagine PIL delle colonne [c0, c1) ridimensionata a width x height (nearest)."""
    c0 = max(0, c0)
    c1 = min(session.cols, max(c1, c0 + 1))
    if col_map is None:
        arr = session.img[:, c0:c1, :]
    else:
        arr = session.img[:, col_map[c0:c1], :]
    return Image.fromarray(np.ascontiguousarray(arr)).resize((max(1, width), height), Image.NEAREST)


def fmt(sec):
    sign = "-" if sec < 0 else ""
    sec = abs(sec)
    if sec >= 60:
        return f"{sign}{int(sec // 60)}:{sec % 60:06.3f}"
    return f"{sign}{sec:.3f}"


# ------------------------------------------------------------------ fetch

def http_get(url):
    with urllib.request.urlopen(url, timeout=15) as r:
        return r.read()


def cmd_fetch(args):
    base = f"http://{args.ip}:{args.port}/sessions"
    ids = json.loads(http_get(base))
    out = Path(args.out)
    for sid in ids:
        dest = out / sid
        if dest.exists() and not args.force:
            print(f"salto {sid} (gia' presente)")
            continue
        dest.mkdir(parents=True, exist_ok=True)
        for name in json.loads(http_get(f"{base}/{sid}")):
            print(f"scarico {sid}/{name}")
            with urllib.request.urlopen(f"{base}/{sid}/{name}", timeout=30) as r, open(dest / name, "wb") as f:
                while chunk := r.read(1 << 20):
                    f.write(chunk)
    print("fatto")


# ------------------------------------------------------------------ compose

def video_master_start_ns(s):
    """Istante (tempo master, ns) corrispondente al secondo 0 del video della sessione."""
    vs = s.meta.get("video_start_local_ns")
    if vs is None or not s.meta.get("has_video") or not (s.dir / "video.mp4").exists():
        return None
    return int(vs) - int(float(s.meta.get("video_offset_ms", 0)) * 1e6) + s.offset


def cmd_compose(args):
    """Compone i video di piu' sessioni, affiancati e allineati nel tempo, in un unico filmato."""
    if not shutil.which("ffmpeg"):
        sys.exit("ffmpeg non trovato: installalo (https://ffmpeg.org) e riprova.")
    sessions = [Session(p) for p in args.sessions]
    vids = []
    for s in sessions:
        m0 = video_master_start_ns(s)
        if m0 is None:
            print(f"salto {s.meta['id']}: nessun video")
            continue
        vids.append((s, m0))
    if not vids:
        sys.exit("Nessun video disponibile nelle sessioni indicate.")
    if len(vids) > 4:
        print("Uso solo le prime 4 sessioni.")
        vids = vids[:4]

    first = sessions[0]
    ref = first.t0 + first.offset  # tempo 0 = START della prima sessione (in tempo master)
    t_from_master = ref + int(args.start * 1e9)
    tw, th = 640, 360
    slow = max(1.0, args.slow)

    cmd = ["ffmpeg", "-y", "-loglevel", "error"]
    filters = []
    for i, (s, m0) in enumerate(vids):
        pos = (t_from_master - m0) / 1e9  # secondo del video da cui partire (puo' essere negativo)
        if pos >= 0:
            cmd += ["-ss", f"{pos:.3f}", "-i", str(s.dir / "video.mp4")]
            pad = ""
        else:
            cmd += ["-i", str(s.dir / "video.mp4")]
            pad = f",tpad=start_duration={-pos:.3f}:color=black"
        f = (f"[{i}:v]scale={tw}:{th}:force_original_aspect_ratio=decrease,"
             f"pad={tw}:{th}:(ow-iw)/2:(oh-ih)/2,setsar=1,fps=30{pad}")
        if slow > 1:
            f += f",setpts={slow}*PTS"
        filters.append(f + f"[v{i}]")
        print(f"{s.meta['id']}: parte dal secondo {pos:.3f} del suo video" + (" (nero iniziale)" if pos < 0 else ""))
    n = len(vids)
    labels = "".join(f"[v{i}]" for i in range(n))
    if n == 1:
        filters.append("[v0]null[out]")
    elif n <= 3:
        filters.append(f"{labels}hstack=inputs={n}[out]")
    else:
        filters.append(f"{labels}xstack=inputs=4:layout=0_0|w0_0|0_h0|w0_h0[out]")
    cmd += ["-filter_complex", ";".join(filters), "-map", "[out]", "-t", f"{args.dur * slow:.3f}",
            "-an", "-c:v", "libx264", "-preset", "veryfast", "-crf", "20", "-pix_fmt", "yuv420p", args.out]
    subprocess.run(cmd, check=True)
    print(f"creato {args.out}  (finestra: da {args.start:+.2f}s a {args.start + args.dur:+.2f}s rispetto allo START)")


# ------------------------------------------------------------------ corsie, arrivi, suggerimenti (logica pura)

def lane_of(lines, y, reverse=False):
    """Corsia (1..N) per la quota verticale y (0..1) data la lista di linee di confine.
    N+1 linee = N corsie. La corsia 1 e' la piu' in alto (la piu' in basso se reverse)."""
    if y is None or len(lines) < 2:
        return None
    ls = sorted(lines)
    if y < ls[0] or y > ls[-1]:
        return None
    k = max(1, sum(1 for l in ls if l < y))
    n = len(ls) - 1
    return n + 1 - k if reverse else k


def parse_lane_bibs(text):
    """'1=101, 2=87 3:55' -> {'1': '101', '2': '87', '3': '55'}"""
    return {m.group(1): m.group(2) for m in re.finditer(r"(\d+)\s*[=:]\s*([A-Za-z0-9\-]+)", text or "")}


def format_lane_bibs(d):
    return ", ".join(f"{k}={v}" for k, v in sorted(d.items(), key=lambda kv: int(kv[0])))


def load_marks(path):
    marks = []
    path = Path(path)
    if path.exists():
        for row in list(csv.reader(open(path, newline="")))[1:]:
            if len(row) < 4 or not row[2].strip().lstrip("-").isdigit():
                continue
            lane = row[4].strip() if len(row) > 4 else ""
            y = row[5].strip() if len(row) > 5 else ""
            marks.append({"col": int(row[2]), "bib": row[1].strip(),
                          "lane": int(lane) if lane.isdigit() else None,
                          "y": float(y) if y not in ("", "None") else None})
    return sorted(marks, key=lambda m: m["col"])


def save_marks(path, marks, session):
    with open(path, "w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["place", "bib", "col", "time_s", "lane", "y"])
        for i, m in enumerate(sorted(marks, key=lambda m: m["col"])):
            w.writerow([i + 1, m["bib"], m["col"], f"{session.rel_s(m['col']):.3f}",
                        m["lane"] if m.get("lane") else "",
                        f"{m['y']:.4f}" if m.get("y") is not None else ""])


def load_lanes(folder):
    p = Path(folder) / "lanes.json"
    d = {"lines": [], "bibs": {}, "reverse": False}
    if p.exists():
        try:
            d.update(json.loads(p.read_text()))
        except Exception:
            pass
    return d


def save_lanes(folder, lanes):
    (Path(folder) / "lanes.json").write_text(json.dumps(lanes, indent=2))


def load_suggestions(folder):
    p = Path(folder) / "bibs.json"
    if p.exists():
        try:
            return json.loads(p.read_text()).get("matches", [])
        except Exception:
            pass
    return []


def suggest_bib(suggestions, time_s, tol=0.25):
    best = None
    for s in suggestions:
        d = abs(s["time_s"] - time_s)
        if d <= tol and (best is None or d < best[0]):
            best = (d, s)
    return best[1] if best else None


# ------------------------------------------------------------------ riconoscimento pettorali

def _dist_le1(a, b):
    """True se le stringhe differiscono al piu' di un carattere (sostituzione, aggiunta, tolta)."""
    if a == b:
        return True
    if abs(len(a) - len(b)) > 1:
        return False
    if len(a) == len(b):
        return sum(x != y for x, y in zip(a, b)) <= 1
    s, l = (a, b) if len(a) < len(b) else (b, a)
    return any(l[:i] + l[i + 1:] == s for i in range(len(l)))


def snap_bib(text, valid):
    """Se c'e' un elenco di pettorali validi, corregge letture che differiscono di 1 cifra (se univoco)."""
    if not valid or text in valid:
        return text, bool(valid)
    cands = [v for v in valid if _dist_le1(text, v)]
    if len(cands) == 1:
        return cands[0], True
    return text, False


def make_ocr(name="easyocr", gpu=False):
    """Restituisce una funzione frame(BGR numpy) -> [(testo, confidenza, (x0, y0, x1, y1)), ...]."""
    if name != "easyocr":
        raise ValueError(f"motore OCR sconosciuto: {name}")
    try:
        import easyocr
    except ImportError:
        sys.exit("Serve EasyOCR:  pip install easyocr opencv-python   (scarica anche PyTorch, circa 2 GB)")
    reader = easyocr.Reader(["en"], gpu=gpu, verbose=False)

    def run(frame):
        out = []
        for box, text, conf in reader.readtext(frame, allowlist="0123456789", detail=1, paragraph=False):
            xs = [p[0] for p in box]
            ys = [p[1] for p in box]
            out.append((text, float(conf), (min(xs), min(ys), max(xs), max(ys))))
        return out

    return run


def merge_windows(times, half):
    ws = []
    for t in sorted(times):
        a, b = t - half, t + half
        if ws and a <= ws[-1][1]:
            ws[-1][1] = max(ws[-1][1], b)
        else:
            ws.append([a, b])
    return ws


def sample_video(v, windows, ref_ns, step, ocr, max_width=960, progress=True):
    """Legge i frame del video ogni `step` secondi nelle finestre (secondi rispetto a ref_ns, tempo master)
    e ci passa l'OCR. Restituisce [{t, text, conf, cx, cy}] con cx, cy normalizzati 0..1."""
    import cv2
    m0 = video_master_start_ns(v)
    if m0 is None:
        sys.exit(f"La sessione {v.meta['id']} non ha un video.")
    cap = cv2.VideoCapture(str(v.dir / "video.mp4"))
    if not cap.isOpened():
        sys.exit("Impossibile aprire il video (serve un opencv con supporto ffmpeg).")
    dets = []
    total = sum(int((w1 - w0) / step) + 1 for w0, w1 in windows)
    done = 0
    for w0, w1 in windows:
        t = w0
        while t <= w1 + 1e-9:
            done += 1
            pos_ms = (ref_ns + t * 1e9 - m0) / 1e6
            if pos_ms >= 0:
                cap.set(cv2.CAP_PROP_POS_MSEC, pos_ms)
                ok, fr = cap.read()
                if ok:
                    h, w = fr.shape[:2]
                    if w > max_width:
                        fr = cv2.resize(fr, (max_width, int(h * max_width / w)))
                        h, w = fr.shape[:2]
                    for text, conf, (x0, y0, x1, y1) in ocr(fr):
                        dets.append({"t": t, "text": text, "conf": conf,
                                     "cx": (x0 + x1) / 2 / w, "cy": (y0 + y1) / 2 / h})
            if progress and done % 10 == 0:
                print(f"  OCR {done}/{total} fotogrammi", end="\r", flush=True)
            t += step
    if progress:
        print(f"  OCR {done}/{total} fotogrammi")
    cap.release()
    return dets


def estimate_cross(track, axis, line, max_extrap=1.0):
    """Istante in cui il pettorale supera la linea (asse axis='x'|'y', posizione line 0..1 nel fotogramma).
    track: [(t, cx, cy)]. Ritorna (tempo, metodo)."""
    ts = np.array([p[0] for p in track], float)
    qs = np.array([p[1] if axis == "x" else p[2] for p in track], float)
    if len(ts) >= 2 and np.ptp(ts) > 0.05:
        idx = np.argsort(np.abs(qs - line))[:6]  # i punti piu' vicini alla linea
        if np.ptp(ts[idx]) > 0.05:
            m, b = np.polyfit(ts[idx], qs[idx], 1)
            if abs(m) > 1e-3:
                tc = (line - b) / m
                if ts.min() - max_extrap <= tc <= ts.max() + max_extrap:
                    return float(tc), "retta"
    return float(np.median(ts)), "mediana"


def build_tracks(dets, valid=None, min_conf=0.35, min_det=2, dmin=1, dmax=4):
    tracks = {}
    for d in dets:
        text = d["text"].strip()
        if not text.isdigit() or not (dmin <= len(text) <= dmax) or d["conf"] < min_conf:
            continue
        text, _ = snap_bib(text, valid)
        tracks.setdefault(text, []).append((d["t"], d["cx"], d["cy"], d["conf"]))
    return {k: v for k, v in tracks.items() if len(v) >= min_det}


def match_monotonic(A, B, tol):
    """Abbina arrivi A e passaggi B (liste ordinate di tempi) mantenendo l'ordine; minimizza lo scarto
    con differenza massima tol. Ritorna lista di coppie (i, j)."""
    n, m = len(A), len(B)
    dp = [[0.0] * (m + 1) for _ in range(n + 1)]
    op = [[None] * (m + 1) for _ in range(n + 1)]
    for i in range(n + 1):
        for j in range(m + 1):
            if i == 0 and j == 0:
                continue
            best, o = 1e18, None
            if i > 0 and dp[i - 1][j] + tol < best:
                best, o = dp[i - 1][j] + tol, "a"
            if j > 0 and dp[i][j - 1] + tol < best:
                best, o = dp[i][j - 1] + tol, "b"
            if i > 0 and j > 0 and abs(A[i - 1] - B[j - 1]) <= tol:
                c = dp[i - 1][j - 1] + abs(A[i - 1] - B[j - 1])
                if c < best:
                    best, o = c, "m"
            dp[i][j], op[i][j] = best, o
    pairs, i, j = [], n, m
    while i > 0 or j > 0:
        o = op[i][j]
        if o == "m":
            pairs.append((i - 1, j - 1)); i -= 1; j -= 1
        elif o == "a":
            i -= 1
        else:
            j -= 1
    return pairs[::-1]


def run_bibs(arrivals, dets, axis="y", line=0.7, tol=1.5, ambiguity=0.35, valid=None,
             min_conf=0.35, min_det=2, dmin=1, dmax=4):
    """arrivals: lista di tempi (s rispetto allo START) ordinata. Ritorna (matches, unmatched).
    matches: un dict per arrivo con bib/conf/ambiguo oppure bib=None."""
    tracks = build_tracks(dets, valid, min_conf, min_det, dmin, dmax)
    crossings = []
    for bib, tr in tracks.items():
        tc, how = estimate_cross([(t, cx, cy) for t, cx, cy, _ in tr], axis, line)
        crossings.append({"bib": bib, "t": tc, "how": how, "n": len(tr),
                          "conf": float(np.mean([c for *_, c in tr]))})
    crossings.sort(key=lambda c: c["t"])
    pairs = match_monotonic(list(arrivals), [c["t"] for c in crossings], tol)
    pmap = dict(pairs)
    used = {j for _, j in pairs}
    matches = []
    for i, t in enumerate(arrivals):
        m = {"time_s": float(t), "bib": None, "conf": 0.0, "ambiguous": False, "cross_t": None, "n_det": 0,
             "method": ""}
        if i in pmap:
            c = crossings[pmap[i]]
            near_arr = any(abs(t - arrivals[k]) <= ambiguity for k in (i - 1, i + 1) if 0 <= k < len(arrivals))
            near_bib = any(abs(c["t"] - o["t"]) <= ambiguity for o in crossings if o is not c)
            m.update(bib=c["bib"], conf=round(c["conf"], 3), ambiguous=bool(near_arr or near_bib),
                     cross_t=round(c["t"], 3), n_det=c["n"], method=c["how"])
        matches.append(m)
    unmatched = [{"bib": c["bib"], "cross_t": round(c["t"], 3), "n_det": c["n"]}
                 for j, c in enumerate(crossings) if j not in used]
    return matches, unmatched


def cmd_bibs(args):
    a = Session(args.fotofinish)
    v = Session(args.video)
    if not a.has_slit:
        sys.exit("La prima sessione deve essere quella FOTOFINISH (con striscia).")
    marks = load_marks(a.dir / "results.csv")
    if not marks:
        sys.exit("Nessun arrivo marcato: apri la sessione con 'view' (tasto A) o sul telefono e marca gli arrivi.")
    lanes = load_lanes(a.dir)
    valid = set(lanes.get("bibs", {}).values())
    if args.valid:
        valid |= {t.strip() for t in re.split(r"[\s,;]+", Path(args.valid).read_text()) if t.strip()}
    dmin, dmax = (int(x) for x in args.digits.split("-")) if "-" in args.digits else (int(args.digits),) * 2
    times = [a.rel_s(m["col"]) for m in marks]
    ref_ns = a.t0 + a.offset
    wins = merge_windows(times, args.window)
    print(f"{len(marks)} arrivi, {len(wins)} finestre di analisi; carico il motore OCR…")
    ocr = make_ocr("easyocr", gpu=args.gpu)
    dets = sample_video(v, wins, ref_ns, args.step, ocr, max_width=args.max_width)
    matches, unmatched = run_bibs(times, dets, args.axis, args.line, args.tol, valid=valid or None,
                                  min_conf=args.min_conf, min_det=args.min_det, dmin=dmin, dmax=dmax)
    for m, mk in zip(matches, marks):
        m["col"] = mk["col"]
    (a.dir / "bibs.json").write_text(json.dumps({"matches": matches, "unmatched": unmatched}, indent=2))
    write_classifica(a, marks, matches, a.dir / "classifica.csv")
    print(f"\nscritto {a.dir / 'bibs.json'} e {a.dir / 'classifica.csv'}")


def write_classifica(a, marks, matches, path):
    """Classifica cronologica: pettorale scelto = manuale/da corsia, altrimenti OCR; 'nota' segnala i dubbi."""
    rows = []
    with open(path, "w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["place", "time_s", "bib", "lane", "bib_ocr", "conf", "nota"])
        for i, (mk, m) in enumerate(zip(marks, matches)):
            note = []
            bib = mk["bib"]
            ocr_bib = m["bib"] or ""
            if not bib and ocr_bib:
                bib = ocr_bib
            if mk["bib"] and ocr_bib and mk["bib"] != ocr_bib:
                note.append("OCR diverso dal pettorale manuale/corsia")
            if m["ambiguous"]:
                note.append("arrivi vicini: ordine da controllare")
            if ocr_bib and m["conf"] < 0.5:
                note.append("lettura incerta")
            if not bib:
                note.append("pettorale non riconosciuto")
            w.writerow([i + 1, f"{m['time_s']:.3f}", bib, mk.get("lane") or "", ocr_bib, m["conf"], "; ".join(note)])
            rows.append((i + 1, m["time_s"], bib, note))
    for p, t, b, n in rows:
        print(f"{p:>3}  {fmt(t):>9}  #{b or '?':<6} {'; '.join(n)}")


# ------------------------------------------------------------------ viewer

def cmd_view(args):
    import os
    import tkinter as tk
    from tkinter import simpledialog, messagebox
    from PIL import ImageTk

    a = Session(args.session)
    if not a.has_slit:
        sys.exit("La prima sessione deve contenere la striscia fotofinish (ruolo FOTOFINISH).")
    b = Session(args.peer) if args.peer else None
    b_strip = bool(b and b.has_slit)  # una sessione SOLO VIDEO non ha striscia: si vede col tasto V
    col_map = aligned_columns(a, b) if b_strip else None
    res_file = a.dir / "results.csv"
    RULER = 30

    st = {"zx": 2.0, "c0": 0.0, "cur": a.cols // 2, "cur_y": None, "mode": "nav", "imgs": [], "drag": None,
          "marks": load_marks(res_file), "lanes": load_lanes(a.dir), "sugg": load_suggestions(a.dir)}

    root = tk.Tk()
    root.title(f"FotoFinish - {a.meta['id']}")
    body = tk.Frame(root)
    body.pack(fill="both", expand=True)
    canvas = tk.Canvas(body, width=1000, height=700, bg="black", highlightthickness=0)
    canvas.pack(side="left", fill="both", expand=True)
    side = tk.Frame(body)
    side.pack(side="right", fill="y")
    tk.Label(side, text="Arrivi", font=("Consolas", 11, "bold")).pack()
    lst = tk.Listbox(side, width=40, font=("Consolas", 10), exportselection=False)
    lst.pack(fill="y", expand=True)
    status = tk.Label(root, anchor="w", justify="left", font=("Consolas", 10))
    status.pack(fill="x")

    def persist():
        save_marks(res_file, st["marks"], a)
        save_lanes(a.dir, st["lanes"])

    def refresh_list():
        lst.delete(0, "end")
        for i, m in enumerate(st["marks"]):
            lane = f"C{m['lane']}" if m.get("lane") else "--"
            lst.insert("end", f"{i + 1:>2} {fmt(a.rel_s(m['col'])):>9} {lane:<4} {('#' + m['bib']) if m['bib'] else ''}")

    def snap():
        return json.loads(json.dumps(st["lanes"]))

    def recompute_lanes(old=None):
        """Ricalcola la corsia degli arrivi. Un pettorale preso dalla tabella corsie segue la tabella se questa
        o le linee cambiano; un pettorale scritto a mano non viene toccato."""
        L = st["lanes"]
        for m in st["marks"]:
            if m.get("y") is None:
                continue
            was_auto = not m["bib"]
            if old is not None and m["bib"]:
                was_auto = m["bib"] == old["bibs"].get(str(lane_of(old["lines"], m["y"], old["reverse"])))
            m["lane"] = lane_of(L["lines"], m["y"], L["reverse"])
            if was_auto:
                m["bib"] = L["bibs"].get(str(m["lane"]), "") if m["lane"] else ""
        persist()
        refresh_list()

    def geom():
        W, H = canvas.winfo_width(), canvas.winfo_height()
        n = 2 if b_strip else 1
        return W, H, n, max(1, (H - RULER) // n)

    def y_frac(ey):
        _, _, _, sh = geom()
        yy = ey - RULER
        return None if yy < 0 else min(max((yy % sh) / sh, 0.0), 1.0)

    def redraw(_evt=None):
        W, H, n_strips, sh = geom()
        canvas.delete("all")
        st["imgs"].clear()
        c0 = int(st["c0"])
        c1 = min(a.cols, c0 + int(W / st["zx"]) + 2)
        xoff = (c0 - st["c0"]) * st["zx"]
        width = int((c1 - c0) * st["zx"])
        L = st["lanes"]
        ls = sorted(L["lines"])
        for i, (sess, cmap) in enumerate([(a, None)] + ([(b, col_map)] if b_strip else [])):
            im = render_strip(sess, c0, c1, width, sh, cmap)
            ph = ImageTk.PhotoImage(im)
            st["imgs"].append(ph)
            top = RULER + i * sh
            canvas.create_image(xoff, top, image=ph, anchor="nw")
            canvas.create_text(6, top + 6, text=f"{sess.meta.get('device', '')} ({sess.meta.get('role', '')})",
                               anchor="nw", fill="yellow")
            for y in ls:
                canvas.create_line(0, top + y * sh, W, top + y * sh, fill="#ffd400", dash=(5, 3))
            for j in range(len(ls) - 1):
                k = (len(ls) - 1 - j) if L["reverse"] else j + 1
                bib = L["bibs"].get(str(k), "")
                canvas.create_text(W - 6, top + (ls[j] + ls[j + 1]) / 2 * sh, anchor="e", fill="#ffd400",
                                   text=f"C{k}" + (f" #{bib}" if bib else ""))
        canvas.create_rectangle(0, 0, W, RULER, fill="#111", outline="")
        ms_per_px = a.dt_ns / 1e6 / st["zx"]
        step = next((s for s in STEPS_MS if s / ms_per_px >= 90), STEPS_MS[-1])
        left_ns = int(a.ts[min(c0, a.cols - 1)]) - a.t0
        right_ns = int(a.ts[min(c1 - 1, a.cols - 1)]) - a.t0
        k = int(np.floor(left_ns / 1e6 / step))
        while k * step * 1e6 <= right_ns:
            c = a.col_for_time(int(k * step * 1e6) + a.t0)
            x = (c - st["c0"]) * st["zx"]
            canvas.create_line(x, RULER - 12, x, RULER, fill="white")
            canvas.create_text(x + 3, 2, text=fmt(k * step / 1000), anchor="nw", fill="white")
            k += 1
        for i, m in enumerate(st["marks"]):
            x = (m["col"] - st["c0"]) * st["zx"]
            canvas.create_line(x, RULER, x, H, fill="#00ff66")
            canvas.create_text(x + 4, RULER + 20, anchor="nw", fill="#00ff66",
                               text=f"{i + 1}" + (f" C{m['lane']}" if m.get("lane") else "") + (f" #{m['bib']}" if m["bib"] else ""))
            if m.get("y") is not None:
                for s_i in range(n_strips):
                    yy = RULER + s_i * sh + m["y"] * sh
                    canvas.create_oval(x - 4, yy - 4, x + 4, yy + 4, outline="#00ff66")
        cx = (st["cur"] - st["c0"]) * st["zx"]
        canvas.create_line(cx, RULER, cx, H, fill="red", width=2)
        if st["cur_y"] is not None:
            for s_i in range(n_strips):
                yy = RULER + s_i * sh + st["cur_y"] * sh
                canvas.create_line(cx - 16, yy, cx + 16, yy, fill="red", width=2)
        lane = lane_of(L["lines"], st["cur_y"], L["reverse"])
        mode = "MODO CORSIE: clic = aggiungi linea, clic destro = togli; [L] per uscire" if st["mode"] == "lanes" else ""
        status.config(text=f"T = {fmt(a.rel_s(st['cur']))} s   col {st['cur']}/{a.cols - 1}   "
                           f"1 col = {a.dt_ns / 1e6:.2f} ms   zoom {st['zx']:.2f}x   corsia: {lane or '-'}   {mode}\n"
                           "[frecce] frame  [+/-] zoom  [A] aggiungi arrivo  [D] elimina  [V] video  "
                           "[L] imposta corsie  [K] cancella linee  [B] pettorali per corsia  [R] inverti numerazione  [E] salva")

    def on_click(e):
        fy = y_frac(e.y)
        if st["mode"] == "lanes":
            if fy is not None:
                old = snap()
                st["lanes"]["lines"] = sorted(st["lanes"]["lines"] + [round(fy, 4)])
                recompute_lanes(old)
                redraw()
            return
        st["cur"] = min(max(int(st["c0"] + e.x / st["zx"]), 0), a.cols - 1)
        st["cur_y"] = fy
        st["drag"] = (e.x, st["c0"])
        redraw()

    def on_rclick(e):
        fy = y_frac(e.y)
        lines = st["lanes"]["lines"]
        if st["mode"] == "lanes" and fy is not None and lines:
            nearest = min(lines, key=lambda y: abs(y - fy))
            if abs(nearest - fy) < 0.05:
                old = snap()
                lines.remove(nearest)
                recompute_lanes(old)
                redraw()

    def on_drag(e):
        if st["drag"] and st["mode"] == "nav":
            x0, c0 = st["drag"]
            st["c0"] = min(max(c0 - (e.x - x0) / st["zx"], 0), a.cols - 1)
            redraw()

    def zoom(f, x=None):
        W = canvas.winfo_width()
        x = W / 2 if x is None else x
        col = st["c0"] + x / st["zx"]
        st["zx"] = min(max(st["zx"] * f, 0.1), 40)
        st["c0"] = max(col - x / st["zx"], 0)
        redraw()

    def step_cur(d):
        st["cur"] = min(max(st["cur"] + d, 0), a.cols - 1)
        W = canvas.winfo_width()
        x = (st["cur"] - st["c0"]) * st["zx"]
        if x < 0 or x > W:
            st["c0"] = max(st["cur"] - W / st["zx"] / 2, 0)
        redraw()

    def add_mark(_=None):
        L = st["lanes"]
        lane = lane_of(L["lines"], st["cur_y"], L["reverse"])
        t = a.rel_s(st["cur"])
        default = L["bibs"].get(str(lane), "") if lane else ""
        origin = "da tabella corsie" if default else ""
        if not default:
            s = suggest_bib(st["sugg"], t)
            if s and s.get("bib"):
                default, origin = s["bib"], f"suggerito dall'OCR (affidabilita' {s['conf']:.2f})"
        bib = simpledialog.askstring(
            "Arrivo", f"Tempo {fmt(t)} s   corsia {lane or '-'}   {origin}\nPettorale (vuoto = nessuno):",
            initialvalue=default, parent=root)
        if bib is None:
            return
        st["marks"].append({"col": st["cur"], "bib": bib.strip(), "lane": lane, "y": st["cur_y"]})
        st["marks"].sort(key=lambda m: m["col"])
        persist()
        refresh_list()
        redraw()

    def del_mark(_=None):
        if not st["marks"]:
            return
        sel = lst.curselection()
        st["marks"].pop(sel[0] if sel else len(st["marks"]) - 1)
        persist()
        refresh_list()
        redraw()

    def on_select(_=None):
        sel = lst.curselection()
        if sel:
            m = st["marks"][sel[0]]
            st["cur"], st["cur_y"] = m["col"], m.get("y")
            step_cur(0)

    def toggle_lanes(_=None):
        st["mode"] = "nav" if st["mode"] == "lanes" else "lanes"
        redraw()

    def clear_lines(_=None):
        old = snap()
        st["lanes"]["lines"] = []
        recompute_lanes(old)
        redraw()

    def edit_bibs(_=None):
        s = simpledialog.askstring(
            "Pettorali per corsia",
            "Corsia=pettorale separati da virgola (es.  1=101, 2=87, 3=55, 4=12):",
            initialvalue=format_lane_bibs(st["lanes"]["bibs"]), parent=root)
        if s is not None:
            old = snap()
            st["lanes"]["bibs"] = parse_lane_bibs(s)
            recompute_lanes(old)
            redraw()

    def reverse(_=None):
        old = snap()
        st["lanes"]["reverse"] = not st["lanes"]["reverse"]
        recompute_lanes(old)
        redraw()

    def export(_=None):
        persist()
        messagebox.showinfo("Salvato", f"{res_file}\n{a.dir / 'lanes.json'}")

    def show_video(_=None):
        try:
            import cv2
        except ImportError:
            messagebox.showinfo("Video", "Serve opencv-python:  pip install opencv-python")
            return
        local = int(a.ts[st["cur"]])
        frames = []
        for sess, loc in [(a, local)] + ([(b, local + a.offset - b.offset)] if b else []):
            ms = sess.video_ms(loc)
            vf = sess.dir / "video.mp4"
            if ms is None or not vf.exists():
                continue
            cap = cv2.VideoCapture(str(vf))
            cap.set(cv2.CAP_PROP_POS_MSEC, max(ms, 0))
            ok, fr = cap.read()
            cap.release()
            if ok:
                frames.append(Image.fromarray(cv2.cvtColor(fr, cv2.COLOR_BGR2RGB)))
        if not frames:
            messagebox.showinfo("Video", "Nessun video disponibile")
            return
        top = tk.Toplevel(root)
        top.title(f"Video a T = {fmt(a.rel_s(st['cur']))} s")
        top._imgs = []
        for fr in frames:
            fr.thumbnail((640, 480))
            ph = ImageTk.PhotoImage(fr)
            top._imgs.append(ph)
            tk.Label(top, image=ph).pack(side="left")

    canvas.bind("<Configure>", redraw)
    canvas.bind("<Button-1>", on_click)
    canvas.bind("<B1-Motion>", on_drag)
    canvas.bind("<Button-2>", on_rclick)
    canvas.bind("<Button-3>", on_rclick)
    canvas.bind("<MouseWheel>", lambda e: zoom(1.25 if e.delta > 0 else 0.8, e.x))
    lst.bind("<<ListboxSelect>>", on_select)
    root.bind("<Left>", lambda e: step_cur(-1))
    root.bind("<Right>", lambda e: step_cur(1))
    root.bind("<Shift-Left>", lambda e: step_cur(-10))
    root.bind("<Shift-Right>", lambda e: step_cur(10))
    root.bind("+", lambda e: zoom(1.25))
    root.bind("=", lambda e: zoom(1.25))
    root.bind("-", lambda e: zoom(0.8))
    for key, fn in (("a", add_mark), ("d", del_mark), ("e", export), ("v", show_video), ("l", toggle_lanes),
                    ("k", clear_lines), ("b", edit_bibs), ("r", reverse)):
        root.bind(key, fn)
    recompute_lanes()
    if os.environ.get("FF_SMOKE"):  # prova automatica senza interazione
        root.after(800, root.destroy)
    root.mainloop()


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    f = sub.add_parser("fetch")
    f.add_argument("ip")
    f.add_argument("--port", type=int, default=8080)
    f.add_argument("--out", default="sessioni")
    f.add_argument("--force", action="store_true")
    f.set_defaults(fn=cmd_fetch)
    v = sub.add_parser("view")
    v.add_argument("session")
    v.add_argument("peer", nargs="?")
    v.set_defaults(fn=cmd_view)
    c = sub.add_parser("compose", help="compone i video di piu' sessioni, affiancati e sincronizzati")
    c.add_argument("out", help="file di uscita, es. arrivo.mp4")
    c.add_argument("sessions", nargs="+", help="cartelle sessione (la prima fissa lo START, max 4)")
    c.add_argument("--from", dest="start", type=float, default=0.0,
                   help="secondi dallo START della prima sessione da cui iniziare (default 0)")
    c.add_argument("--dur", type=float, default=10.0, help="durata della finestra in secondi (default 10)")
    c.add_argument("--slow", type=float, default=1.0, help="rallentatore: 4 = 4 volte piu' lento")
    c.set_defaults(fn=cmd_compose)
    o = sub.add_parser("bibs", help="legge i pettorali dal video di un'altra angolazione e li abbina agli arrivi")
    o.add_argument("fotofinish", help="sessione FOTOFINISH con gli arrivi gia' marcati (results.csv)")
    o.add_argument("video", help="sessione con il video da cui leggere i pettorali")
    o.add_argument("--axis", choices=["x", "y"], default="y",
                   help="asse del fotogramma lungo cui gli atleti attraversano il traguardo (default y: arrivano verso/da la camera)")
    o.add_argument("--line", type=float, default=0.7, help="posizione del traguardo nel fotogramma, 0..1 (default 0.7)")
    o.add_argument("--window", type=float, default=2.0, help="secondi analizzati prima e dopo ogni arrivo (default 2)")
    o.add_argument("--step", type=float, default=0.15, help="intervallo fra i fotogrammi analizzati, secondi (default 0.15)")
    o.add_argument("--tol", type=float, default=1.5, help="scarto massimo fra arrivo e passaggio del pettorale, secondi")
    o.add_argument("--min-conf", type=float, default=0.35, help="confidenza minima OCR (default 0.35)")
    o.add_argument("--min-det", type=int, default=2, help="letture minime per accettare un pettorale (default 2)")
    o.add_argument("--digits", default="1-4", help="cifre dei pettorali, es. 3 oppure 2-4 (default 1-4)")
    o.add_argument("--valid", help="file con l'elenco dei pettorali validi (corregge le letture sbagliate di 1 cifra)")
    o.add_argument("--max-width", type=int, default=960, help="larghezza massima dei fotogrammi per l'OCR")
    o.add_argument("--gpu", action="store_true", help="usa la GPU per l'OCR (se disponibile)")
    o.set_defaults(fn=cmd_bibs)
    args = p.parse_args()
    args.fn(args)


if __name__ == "__main__":
    main()
