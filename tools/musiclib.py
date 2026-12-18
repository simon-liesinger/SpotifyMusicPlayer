#!/usr/bin/env python3
"""Mac-side library manager for the mood player app.

The phone app can't download or analyse music any more: everything happens here,
and the result (song list + MuQ-MuLan vectors) is shipped to the app.

  musiclib add <url|search terms|file> [--playlist NAME]   download/copy, embed, push to phone
  musiclib build                                           (re)embed anything new, write library
  musiclib push                                            sync audio + library to the phone
  musiclib apk [--install]                                 bundle library into the APK and build it
  musiclib pull                                            copy any phone-only audio back to the Mac

Data lives in $MUSICLIB_DATA (default ~/claude/workspace/music-embed):
  music/            exact mirror of the app's files/music/ on the phone
  meta.json         sha1 -> {title, artist, loudness, playlists}
  cache.npz         sha1 -> mean/intro/outro vectors (so only new songs get embedded)
  out/library.json, out/vectors.bin   what the app loads
"""
import argparse, hashlib, json, os, re, shutil, subprocess, sys, tempfile, time
from pathlib import Path

import numpy as np

DATA = Path(os.environ.get("MUSICLIB_DATA", Path.home() / "claude/workspace/music-embed"))
MUSIC, OUT = DATA / "music", DATA / "out"
META, CACHE = DATA / "meta.json", DATA / "cache.npz"
REPO = Path(__file__).resolve().parent.parent
ASSETS = REPO / "app/src/main/assets"
PKG = "com.musicdownloader.app"
ADB = str(Path.home() / "Library/Android/sdk/platform-tools/adb")
AUDIO_EXT = {".mp3", ".webm", ".m4a", ".opus", ".ogg", ".flac", ".wav", ".aac"}
SR, CLIP, N_MID = 24000, 10, 6  # MuLan was trained on 10 s clips at 24 kHz

# name, emoji, colour. Order doesn't matter: the app lays them out by `angle`.
MOODS = [
    ("happy", "😄", "#FFD54F"), ("joyful", "😁", "#FFCA28"), ("euphoric", "🤩", "#FFB300"),
    ("cheerful", "😊", "#FFE082"), ("playful", "😜", "#FFAB91"), ("triumphant", "🏆", "#FFC107"),
    ("hopeful", "🌅", "#FFCC80"), ("uplifting", "🎈", "#FFB74D"), ("carefree", "🌼", "#FFF176"),
    ("excited", "🎉", "#FF8A65"), ("energetic", "⚡", "#FF7043"), ("confident", "😎", "#FF9800"),
    ("empowering", "💪", "#F4511E"), ("romantic", "💕", "#F06292"), ("tender", "🌸", "#F8BBD0"),
    ("loving", "🥰", "#EC407A"), ("sensual", "🌹", "#C2185B"), ("warm", "☕", "#D7A86E"),
    ("nostalgic", "📼", "#BCAAA4"), ("bittersweet", "🍋", "#C5E1A5"), ("wistful", "🍂", "#A1887F"),
    ("longing", "🌙", "#9FA8DA"), ("sentimental", "💌", "#E1BEE7"), ("melancholic", "🌧️", "#7986CB"),
    ("sad", "😢", "#5C6BC0"), ("heartbroken", "💔", "#AD1457"), ("lonely", "🥀", "#607D8B"),
    ("grieving", "🖤", "#455A64"), ("regretful", "😔", "#78909C"), ("gloomy", "☁️", "#90A4AE"),
    ("dark", "🌑", "#37474F"), ("brooding", "🌫️", "#546E7A"), ("anxious", "😰", "#80CBC4"),
    ("tense", "😬", "#4DB6AC"), ("suspenseful", "🕰️", "#00897B"), ("fearful", "😱", "#26A69A"),
    ("eerie", "👻", "#B2DFDB"), ("angry", "😠", "#E53935"), ("aggressive", "🔥", "#D32F2F"),
    ("rebellious", "🤘", "#C62828"), ("defiant", "✊", "#B71C1C"), ("frustrated", "😤", "#EF5350"),
    ("bitter", "🍵", "#8D6E63"), ("sarcastic", "🙄", "#BDBDBD"), ("humorous", "😂", "#FFEB3B"),
    ("silly", "🤪", "#FFF59D"), ("quirky", "🦄", "#CE93D8"), ("dramatic", "🎭", "#8E24AA"),
    ("epic", "🗡️", "#6A1B9A"), ("theatrical", "🎪", "#AB47BC"), ("majestic", "👑", "#7B1FA2"),
    ("spiritual", "🕊️", "#E3F2FD"), ("peaceful", "🌿", "#81C784"), ("calm", "🌊", "#4FC3F7"),
    ("relaxed", "🛋️", "#A5D6A7"), ("dreamy", "💭", "#B39DDB"), ("contemplative", "🤔", "#90CAF9"),
    ("introspective", "🪞", "#64B5F6"), ("mellow", "🍯", "#DCE775"), ("chill", "🧊", "#4DD0E1"),
    ("groovy", "🕺", "#BA68C8"), ("danceable", "💃", "#E040FB"), ("party", "🥳", "#FF4081"),
    ("intense", "💥", "#FF5722"), ("chaotic", "🌀", "#FF6E40"), ("mysterious", "🔮", "#5E35B1"),
    ("whimsical", "🧚", "#F48FB1"),
]
DEFAULT_MOODS = ["happy", "energetic", "romantic", "chill", "melancholic", "angry", "epic", "dreamy"]


def log(*a):
    print(*a, flush=True)


def sha1(p: Path) -> str:
    return hashlib.sha1(p.read_bytes()).hexdigest()


def load_json(p, default):
    return json.loads(p.read_text()) if p.exists() else default


# ---------------------------------------------------------------- metadata

def guess_title_artist(stem: str):
    t = re.sub(r"\s*\b(Official( Music)? (Video|Audio|MV|Lyric Video)|Lyric Video|Official|Audio|Visualizer|MV)\b.*$", "", stem, flags=re.I).strip()
    if " - " in t:
        a, b = t.split(" - ", 1)
        return b, a
    return t, ""


JUNK = re.compile(r"\s*[\(\[]?\b(official\s+(music\s+|lyric\s+)?(video|audio|visualizer|mv)|(music|lyric)\s+video|official|visualizer)\b[\)\]]?"
                  r"|\s*[\(\[]?\b(\d{4}\s+)?remaster(ed)?(\s+\d{4})?\b[\)\]]?", re.I)


def display_title(t: str) -> str:
    """'APT Official Music Video' -> 'APT', 'I Love a Rainy Night 2009 Remaster' -> 'I Love a Rainy Night'."""
    c = re.sub(r"\s{2,}", " ", JUNK.sub("", t)).strip(" -")
    return c or t


def import_old_db(meta: dict, files: dict):
    """One-time: take titles/artists/playlists/loudness from the old app's Room DB."""
    db = DATA / "olddb/music_player.db"
    if not db.exists():
        return
    import sqlite3
    con = sqlite3.connect(db)
    names = dict(con.execute("select id, name from playlists"))
    for pid, title, artist, path, loud in con.execute("select playlistId, title, artist, filePath, loudnessDb from songs"):
        rel = path.split("/files/music/", 1)[-1]
        h = files.get(rel)
        if not h:
            continue
        m = meta.setdefault(h, {})
        m.setdefault("title", title)
        m.setdefault("artist", artist)
        if loud is not None:
            m.setdefault("loudness", loud)
        pl = m.setdefault("playlists", [])
        if names[pid] not in pl:
            pl.append(names[pid])


def loudness(path: Path) -> float | None:
    r = subprocess.run(["ffmpeg", "-nostats", "-i", str(path), "-af", "ebur128", "-f", "null", "-"],
                       capture_output=True, text=True)
    m = re.findall(r"I:\s+(-?[\d.]+) LUFS", r.stderr)
    return float(m[-1]) if m else None


# ---------------------------------------------------------------- embedding

class Embedder:
    def __init__(self):
        os.environ.setdefault("TOKENIZERS_PARALLELISM", "false")
        os.environ.setdefault("HF_HUB_OFFLINE", "1")  # hub checks hang otherwise; drop if model isn't cached
        import torch
        from muq import MuQMuLan
        self.torch = torch
        self.dev = "mps" if torch.backends.mps.is_available() else "cpu"
        self.model = MuQMuLan.from_pretrained("OpenMuQ/MuQ-MuLan-large").eval().to(self.dev)

    def _run(self, **kw):
        with self.torch.no_grad():
            e = self.model(**kw).float().cpu().numpy()
        return e / np.linalg.norm(e, axis=-1, keepdims=True)

    def text(self, texts):
        return self._run(texts=texts)

    def song(self, path: Path):
        raw = subprocess.run(["ffmpeg", "-v", "error", "-i", str(path), "-ac", "1", "-ar", str(SR), "-f", "f32le", "-"],
                             capture_output=True, check=True).stdout
        wav = np.frombuffer(raw, dtype=np.float32)
        n = SR * CLIP
        if len(wav) < n:
            wav = np.pad(wav, (0, n - len(wav)))
        pad = min(SR * 2, max(0, (len(wav) - n) // 2))  # skip silence-ish first/last 2 s
        starts = np.linspace(0, len(wav) - n, N_MID + 2)[1:-1].astype(int)
        clips = [wav[pad:pad + n], *[wav[s:s + n] for s in starts], wav[len(wav) - pad - n:len(wav) - pad]]
        e = self._run(wavs=self.torch.from_numpy(np.stack(clips)).to(self.dev))
        mean = e[1:-1].mean(0)
        return mean / np.linalg.norm(mean), e[0], e[-1], len(wav) / SR


# ---------------------------------------------------------------- build

def build():
    files = {}  # relpath -> sha1
    for p in sorted(MUSIC.rglob("*")):
        if p.is_file() and p.suffix.lower() in AUDIO_EXT:
            files[str(p.relative_to(MUSIC))] = sha1(p)
    meta = load_json(META, {})
    import_old_db(meta, files)

    cache = dict(np.load(CACHE)) if CACHE.exists() else {}
    paths_by_hash = {}
    for rel, h in files.items():
        paths_by_hash.setdefault(h, []).append(rel)
    todo = [h for h in paths_by_hash if h + ".mean" not in cache]
    log(f"{len(files)} files, {len(paths_by_hash)} unique songs, {len(todo)} to embed")

    emb = None
    if todo or "_moods" not in cache:
        emb = Embedder()
    for i, h in enumerate(todo):
        p = MUSIC / paths_by_hash[h][0]
        try:
            mean, intro, outro, dur = emb.song(p)
        except subprocess.CalledProcessError as ex:
            log(f"  SKIP {p.name}: {ex.stderr.decode()[:200]}")
            continue
        cache[h + ".mean"], cache[h + ".intro"], cache[h + ".outro"] = mean, intro, outro
        meta.setdefault(h, {})["duration"] = round(dur, 1)
        log(f"  [{i + 1}/{len(todo)}] embedded {p.name}")
    names = [m[0] for m in MOODS]
    if emb is not None and ("_moods" not in cache or list(cache.get("_mood_names", [])) != names):
        cache["_moods"] = emb.text([f"a {w} song" for w in names])
        cache["_mood_names"] = np.array(names)
    np.savez(CACHE, **cache)

    songs, vecs = [], []
    for h, rels in paths_by_hash.items():
        if h + ".mean" not in cache:
            continue
        m = meta.setdefault(h, {})
        if "title" not in m:
            m["title"], m["artist"] = guess_title_artist(Path(rels[0]).stem)
        if "loudness" not in m:
            m["loudness"] = loudness(MUSIC / rels[0])
        if "duration" not in m:
            m["duration"] = None
        songs.append({"id": h, "title": display_title(m["title"]),
                      "artist": "" if m.get("artist", "").lower() in ("unknown", "unknown artist") else m.get("artist", ""),
                      "path": rels[0],
                      "duration": m["duration"], "loudness": m["loudness"],
                      "playlists": m.get("playlists", [])})
        vecs.append(np.stack([cache[h + ".mean"], cache[h + ".intro"], cache[h + ".outro"]]))
    META.write_text(json.dumps(meta, indent=1, ensure_ascii=False))

    V = np.stack(vecs).astype("<f4")  # N x 3 x 512
    moods = cache["_moods"]
    raw = V[:, 0] @ moods.T  # cosine sims; biased per prompt, so z-score each mood across the library
    Z = (raw - raw.mean(0)) / raw.std(0)
    # lay moods out round the dashboard circle by the angle of their first two principal components
    mc = moods - moods.mean(0)
    _, _, vt = np.linalg.svd(mc, full_matrices=False)
    xy = mc @ vt[:2].T
    angles = np.degrees(np.arctan2(xy[:, 1], xy[:, 0])) % 360
    flag_dupes(songs, V[:, 0])
    for s, z in zip(songs, Z):
        s["mood"] = [round(float(x), 2) for x in z]

    lib = {"version": int(time.time()), "dim": V.shape[2],
           "moods": [{"name": n, "emoji": e, "color": c, "angle": round(float(a), 1), "default": n in DEFAULT_MOODS}
                     for (n, e, c), a in zip(MOODS, angles)],
           "songs": songs}
    OUT.mkdir(exist_ok=True)
    (OUT / "library.json").write_text(json.dumps(lib, ensure_ascii=False, separators=(",", ":")))
    (OUT / "vectors.bin").write_bytes(V.tobytes())
    log(f"library: {len(songs)} songs, {len(MOODS)} moods -> {OUT}")


def flag_dupes(songs, mean):
    """Same song in two different files (e.g. 'vampire' and 'vampire Official Video')."""
    def norm(s):
        return re.sub(r"[^a-z]", "", re.sub(r"\(.*?\)|\[.*?\]", "", s.lower()))
    sim = mean @ mean.T
    for i in range(len(songs)):
        for j in range(i):
            if norm(songs[i]["title"]) == norm(songs[j]["title"]) and sim[i, j] > 0.6:
                songs[i]["dupeOf"] = songs[j]["id"]


# ---------------------------------------------------------------- phone

def adb(*args, check=True, **kw):
    return subprocess.run([ADB, *args], check=check, capture_output=True, **kw)


def runas(cmd: str, **kw):
    return adb("shell", f"run-as {PKG} sh -c {sh_quote(cmd)}", **kw)


def sh_quote(s):
    return "'" + s.replace("'", "'\\''") + "'"


def push_file(local: Path, remote_rel: str):
    """Copy a Mac file into the app's private files/ dir (debug build => run-as works)."""
    tmp = "/data/local/tmp/musiclib.tmp"
    adb("push", str(local), tmp)
    d = os.path.dirname(remote_rel)
    runas(f"mkdir -p {sh_quote('files/' + d)} && cp {tmp} {sh_quote('files/' + remote_rel)}")
    adb("shell", f"rm {tmp}")


def push():
    have = set(runas("cd files/music 2>/dev/null && find . -type f").stdout.decode().replace("\r", "").split("\n"))
    have = {h[2:] for h in have if h.startswith("./")}
    lib = json.loads((OUT / "library.json").read_text())
    missing = [s["path"] for s in lib["songs"] if s["path"] not in have]
    for i, rel in enumerate(missing):
        log(f"  [{i + 1}/{len(missing)}] pushing {rel}")
        push_file(MUSIC / rel, "music/" + rel)
    push_file(OUT / "vectors.bin", "library/vectors.bin")
    push_file(OUT / "library.json", "library/library.json")  # last: app treats it as the commit marker
    log(f"phone synced: {len(missing)} songs pushed, library v{lib['version']} installed. "
        "Open the app (or bring it to the front) to load it.")


def pull():
    """Copy back any audio that exists on the phone but not here."""
    lst = runas("cd files/music && find . -type f").stdout.decode().replace("\r", "").split("\n")
    n = 0
    for rel in (x[2:] for x in lst if x.startswith("./")):
        dst = MUSIC / rel
        if dst.exists() or Path(rel).suffix.lower() not in AUDIO_EXT:
            continue
        dst.parent.mkdir(parents=True, exist_ok=True)
        with open(dst, "wb") as f:
            subprocess.run([ADB, "exec-out", f"run-as {PKG} cat {sh_quote('files/music/' + rel)}"], stdout=f, check=True)
        n += 1
        log(f"  pulled {rel}")
    log(f"{n} files pulled")


# ---------------------------------------------------------------- add

def add(source: str, playlist: str | None):
    dest = MUSIC / "added"
    dest.mkdir(parents=True, exist_ok=True)
    before = set(dest.iterdir())
    src = Path(source).expanduser()
    if src.exists():
        targets = [src] if src.is_file() else [p for p in src.rglob("*") if p.suffix.lower() in AUDIO_EXT]
        for p in targets:
            shutil.copy2(p, dest / p.name)
    elif "open.spotify.com" in source:
        subprocess.run(["spotdl", "download", source, "--output", str(dest / "{artist} - {title}.{output-ext}")], check=True)
    else:
        url = source if re.match(r"https?://", source) else f"ytsearch1:{source}"
        subprocess.run(["yt-dlp", "-x", "--no-playlist" if "list=" not in url else "--yes-playlist",
                        "-o", str(dest / "%(artist,uploader)s - %(title)s.%(ext)s"), url], check=True)
    new = [p for p in dest.iterdir() if p not in before and p.suffix.lower() in AUDIO_EXT]
    if not new:
        sys.exit("nothing was added")
    meta = load_json(META, {})
    known = {sha1(p) for p in MUSIC.rglob("*") if p.is_file() and p.parent != dest}
    for p in new:
        h = sha1(p)
        if h in known:
            log(f"  already in library, skipping: {p.name}")
            p.unlink()
            continue
        m = meta.setdefault(h, {})
        m["title"], m["artist"] = guess_title_artist(p.stem)
        if playlist:
            m.setdefault("playlists", []).append(playlist)
        log(f"  added {m['artist']} - {m['title']}" + (f"  -> {playlist}" if playlist else ""))
    META.write_text(json.dumps(meta, indent=1, ensure_ascii=False))
    build()
    push()


# ---------------------------------------------------------------- apk

def apk(install: bool):
    ASSETS.mkdir(parents=True, exist_ok=True)
    shutil.copy2(OUT / "library.json", ASSETS / "library.json")
    shutil.copy2(OUT / "vectors.bin", ASSETS / "vectors.bin")
    env = dict(os.environ, JAVA_HOME="/Library/Java/JavaVirtualMachines/zulu-21.jdk/Contents/Home")
    subprocess.run(["./gradlew", "assembleDebug", "-q"], cwd=REPO, env=env, check=True)
    out = REPO / "app/build/outputs/apk/debug/app-debug.apk"
    log(f"built {out}")
    if install:
        adb("install", "-r", str(out))
        log("installed")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    a = sub.add_parser("add", help="download/copy a song, embed it, push it to the phone")
    a.add_argument("source", nargs="+", help="URL (YouTube, SoundCloud, Spotify, ...), search terms, or a local file/folder")
    a.add_argument("--playlist", "-p", help="also put it in this playlist (created if missing)")
    sub.add_parser("build", help="embed new files in music/ and rewrite the library")
    sub.add_parser("push", help="send missing audio + the library to the phone")
    sub.add_parser("pull", help="copy phone-only audio back to the Mac")
    k = sub.add_parser("apk", help="bundle the library into the APK and build it")
    k.add_argument("--install", action="store_true")
    args = ap.parse_args()
    if args.cmd == "add":
        add(" ".join(args.source), args.playlist)
    elif args.cmd == "build":
        build()
    elif args.cmd == "push":
        push()
    elif args.cmd == "pull":
        pull()
    elif args.cmd == "apk":
        apk(args.install)


if __name__ == "__main__":
    main()
