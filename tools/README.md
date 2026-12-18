# musiclib — adding songs to the mood player

The app no longer downloads or analyses anything. Songs are added on the Mac, embedded with
MuQ-MuLan (music↔text model), and pushed to the phone over adb together with the updated library.

## Everyday use

```sh
tools/musiclib add "https://www.youtube.com/watch?v=..."          # YouTube / SoundCloud / anything yt-dlp handles
tools/musiclib add "https://open.spotify.com/track/..." -p Good   # Spotify (via spotdl), also put it in playlist "Good"
tools/musiclib add "the cure friday i'm in love"                  # search YouTube, take the first hit
tools/musiclib add ~/Downloads/song.mp3                           # local file or folder
```

`add` downloads, embeds only the new songs (~4 s each on the M3), rebuilds the library and pushes
it with the audio to the phone. The app picks it up the next time it comes to the front. New songs
always go in **All**; `-p NAME` also adds them to that playlist (created if needed).

The phone must be reachable by adb (USB is far more reliable than wireless debugging).

## Other commands

| command | does |
|---|---|
| `musiclib build` | embed anything new under `music/` and rewrite `out/library.json` + `out/vectors.bin` |
| `musiclib push` | copy missing audio + the library into the app's private storage (via `run-as`, debug builds only) |
| `musiclib pull` | copy audio that's only on the phone back to the Mac |
| `musiclib apk [--install]` | bundle the current library into the APK's assets and build it (do this before publishing to F-Droid, so a fresh install has the vectors) |

## Where things live

`$MUSICLIB_DATA` (default `~/claude/workspace/music-embed`):

- `music/` — mirror of the app's `files/music/` (`1/`, `2/`, `3/` are the old app's playlist folders, `sd/` came from `/sdcard/Music`, `added/` is new)
- `meta.json` — per-song title/artist/loudness/initial playlists, keyed by sha1 (edit to fix a title, then `build` + `push`)
- `cache.npz` — embeddings by sha1, so nothing is re-embedded
- `.venv/` — Python 3.12 with `muq`, `torch`, `transformers<4.50` (newer transformers breaks MuQ)

## Library format (what the app reads)

`library.json`: `version` (unix time, must be the first key), `dim`, `moods[]` (name, emoji, colour,
`angle` for the dashboard circle, `default`), `songs[]` (sha1 `id`, `title`, `artist`, `path` under
`files/music/`, `duration`, `loudness` LUFS, initial `playlists`, `mood` = z-scored similarity to each
mood, optional `dupeOf`). `vectors.bin`: N × 3 × 512 little-endian float32 per song (mean, intro, outro).

To add or change moods, edit `MOODS` in `musiclib.py` and run `build` + `push`.
