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
import argparse, hashlib, json, os, re, shutil, subprocess, sys, tempfile, time, urllib.parse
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


BRACKET_JUNK = re.compile(r"\s*[\(\[][^\(\)\[\]]*\b(official|video|audio|lyrics?|visuali[sz]er|remaster(ed)?|4k|hd|hq|mv)\b[^\(\)\[\]]*[\)\]]", re.I)


def display_title(t: str) -> str:
    """'APT Official Music Video' -> 'APT', 'I Love a Rainy Night 2009 Remaster' -> 'I Love a Rainy Night',
    'Never Gonna Give You Up (Official Video) (4K Remaster)' -> 'Never Gonna Give You Up'."""
    c = re.sub(r"\s{2,}", " ", JUNK.sub("", BRACKET_JUNK.sub("", t))).strip(" -")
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

def is_playlist_url(url: str) -> bool:
    """Only explicit playlist pages count. A watch link that merely carries &list= (e.g. opened
    from inside a mix) is treated as that one video, not the whole list."""
    return bool(re.search(r"[/.]youtube\.com/playlist\?|/sets/|/album/", url))


def clean_artist(a: str) -> str:
    a = re.sub(r"\s*-\s*Topic$", "", a or "").strip()
    return re.sub(r"(?i)\s*(VEVO|Official)$", "", a).strip()


def yt_metadata(info: dict) -> tuple[str, str]:
    """Title/artist from yt-dlp's metadata: music tags if YouTube has them, else 'Artist - Song' in the title, else the channel."""
    if info.get("track") and info.get("artist"):
        return info["track"], ", ".join(a.strip() for a in info["artist"].split(",") if a.strip())
    title = info.get("title") or ""
    parts = re.split(r"\s+[-–—]\s+", title, maxsplit=1)
    if len(parts) == 2:
        return parts[1].strip(), parts[0].strip()
    return title, clean_artist(info.get("artist") or info.get("uploader") or "")


def fetch_url(source: str, dest: Path) -> dict[Path, tuple[str, str]]:
    """Download a URL (or search terms) straight with yt-dlp. Returns {file: (title, artist)}."""
    url = source if re.match(r"https?://", source) else f"ytsearch1:{source}"
    r = subprocess.run(["yt-dlp", "-x", "--yes-playlist" if is_playlist_url(url) else "--no-playlist",
                        "-o", str(dest / "%(uploader)s - %(title)s [%(id)s].%(ext)s"),
                        "--print", "after_move:%(.{filepath,title,track,artist,uploader})j", url],
                       stdout=subprocess.PIPE, text=True)
    out = {}
    for line in r.stdout.splitlines():
        try:
            info = json.loads(line)
        except json.JSONDecodeError:
            continue
        if info.get("filepath"):
            out[Path(info["filepath"])] = yt_metadata(info)
    if r.returncode and not out:
        sys.exit(f"yt-dlp failed for {source}")
    return out


def _norm(t: str) -> str:
    t = re.sub(r"\(.*?\)|\[.*?\]", "", t.lower().replace("’", "'"))
    return re.sub(r"[^a-z0-9\u00c0-\uffff]", "", t)


BAD_VERSION = re.compile(r"(?i)karaoke|cover|instrumental|tribute|made popular|in the style of|8d audio|sped up|slowed|nightcore|reverb"
                         r"|[\(\[]\s*live\b|\blive (from|at|in|on)\b|\s-\s+live\b|en vivo")


def find_song(title: str, artist: str) -> tuple[str, str] | None:
    """Find the official recording of title/artist. Returns (url, where) or None.

    Tries YouTube Music's song search first (official audio, with track/artist tags), then
    ordinary YouTube search. A hit must name the artist and contain the title, and must not be a
    karaoke/cover/sped-up version unless the wanted title says so."""
    want_t = _norm(title)
    want_a = [_norm(x) for x in re.split(r"\s*(?:&|,|\band\b|feat\.?|ft\.?|x)\s*", re.sub(r"\(.*?\)", "", artist), flags=re.I) if _norm(x)]
    q = f"{artist} {title}"
    for where, url, n in [("YT Music", "https://music.youtube.com/search?q=" + urllib.parse.quote_plus(q) + "#songs", 5),
                          ("YouTube", f"ytsearch5:{q}", 5)]:
        r = subprocess.run(["yt-dlp", "--skip-download", "--no-warnings", "-I", f"1:{n}", "--print",
                            "%(.{id,title,track,artist,uploader,duration,webpage_url})j", url],
                           capture_output=True, text=True)
        for line in r.stdout.splitlines():
            try:
                c = json.loads(line)
            except json.JSONDecodeError:
                continue
            name = c.get("track") or c.get("title") or ""
            who = _norm(" ".join(filter(None, [c.get("artist"), c.get("uploader"), c.get("title")])))
            if not want_t or want_t not in _norm(name) and _norm(name) not in want_t and want_t not in _norm(c.get("title") or ""):
                continue
            if want_a and not any(a in who for a in want_a):
                continue
            if BAD_VERSION.search(name + " " + (c.get("title") or "")) and not BAD_VERSION.search(title):
                continue
            if not 60 <= (c.get("duration") or 0) <= 15 * 60:  # no teasers/snippets or hour-long mixes
                continue
            return c.get("webpage_url") or f"https://www.youtube.com/watch?v={c['id']}", where
    return None


def collect(source: str, dest: Path) -> dict[Path, tuple[str, str]]:
    """Get one source (file/folder, Spotify link, other URL, or search terms) into dest."""
    src = Path(source).expanduser()
    if src.exists():
        targets = [src] if src.is_file() else [p for p in src.rglob("*") if p.suffix.lower() in AUDIO_EXT]
        for p in targets:
            shutil.copy2(p, dest / p.name)
        return {}
    if "open.spotify.com" in source:
        subprocess.run(["spotdl", "download", source, "--output", str(dest / "{artist} - {title}.{output-ext}")], check=True)
        return {}
    return fetch_url(source, dest)


def register(new: list[Path], tags: dict, playlist: str | None):
    meta = load_json(META, {})
    known = {sha1(p) for p in MUSIC.rglob("*") if p.is_file() and p.parent != new[0].parent} if new else set()
    for p in new:
        h = sha1(p)
        if h in known:
            log(f"  already in library, skipping: {p.name}")
            p.unlink()
            continue
        m = meta.setdefault(h, {})
        m["title"], m["artist"] = tags.get(p) or guess_title_artist(p.stem)
        if playlist and playlist not in m.setdefault("playlists", []):
            m["playlists"].append(playlist)
        log(f"  added {m['artist']} - {m['title']}" + (f"  -> {playlist}" if playlist else ""))
    META.write_text(json.dumps(meta, indent=1, ensure_ascii=False))


def add(sources: list[str], playlist: str | None, sync: bool = True):
    dest = MUSIC / "added"
    dest.mkdir(parents=True, exist_ok=True)
    before = set(dest.iterdir())
    tags: dict[Path, tuple[str, str]] = {}
    for src in sources:
        tags |= collect(src, dest)
    new = [p for p in dest.iterdir() if p not in before and p.suffix.lower() in AUDIO_EXT]
    if not new:
        sys.exit("nothing was added")
    register(new, tags, playlist)
    if sync:
        build()
        push()


def add_list(listfile: Path, playlist: str | None):
    """Each line: a URL, or 'Title - Artist'. Lines it can't confidently match are reported, not guessed."""
    sources, missing = [], []
    lines = [l.strip() for l in listfile.read_text().splitlines() if l.strip() and not l.startswith("#")]
    for i, line in enumerate(lines):
        if re.match(r"https?://", line):
            sources.append(line)
            continue
        title, _, artist = line.rpartition(" - ") if " - " in line else (line, "", "")
        hit = find_song(title, artist)
        log(f"  [{i + 1}/{len(lines)}] {line}  ->  " + (f"{hit[1]} {hit[0]}" if hit else "NOT FOUND"))
        (sources.append(hit[0]) if hit else missing.append(line))
    if sources:
        add(sources, playlist)
    if missing:
        log(f"\n{len(missing)} not found (add these by URL):\n  " + "\n  ".join(missing))


def remove(paths: list[str]):
    """Delete songs (paths under music/) from the Mac and the phone, then push the new library."""
    for rel in paths:
        p = MUSIC / rel
        if p.exists():
            p.unlink()
        runas(f"rm -f {sh_quote('files/music/' + rel)}", check=False)
        log(f"  removed {rel}")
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
    a = sub.add_parser("add", help="download/copy songs, embed them, push them to the phone")
    a.add_argument("source", nargs="*", help="URL (YouTube, SoundCloud, Spotify, ...), search terms, or a local file/folder")
    a.add_argument("--list", "-l", type=Path, help="text file, one 'Title - Artist' or URL per line")
    a.add_argument("--playlist", "-p", help="also put them in this playlist (created if missing)")
    r = sub.add_parser("remove", help="delete songs (paths under music/) from the Mac and the phone")
    r.add_argument("paths", nargs="+")
    sub.add_parser("build", help="embed new files in music/ and rewrite the library")
    sub.add_parser("push", help="send missing audio + the library to the phone")
    sub.add_parser("pull", help="copy phone-only audio back to the Mac")
    k = sub.add_parser("apk", help="bundle the library into the APK and build it")
    k.add_argument("--install", action="store_true")
    args = ap.parse_args()
    if args.cmd == "add":
        if args.list:
            add_list(args.list, args.playlist)
        elif args.source:
            add([" ".join(args.source)], args.playlist)
        else:
            ap.error("add needs a source or --list")
    elif args.cmd == "remove":
        remove(args.paths)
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
