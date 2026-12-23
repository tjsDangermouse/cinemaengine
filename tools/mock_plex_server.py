#!/usr/bin/env python3
"""Minimal Plex Media Server stand-in for testing CinemaEngine's Phase 4 Plex client.

Serves the PMS endpoints CinemaEngine uses, from the MKV files in a folder (tools/make_test_media.sh
makes suitable ones), plus a GDM responder so the app can discover it on the LAN:

  /identity, /                     server identity (/ needs the token when --token is given)
  /library/sections                Films, TV and a Music library (must be hidden by the app)
  /library/sections/1/all          the films plus FILLER items (paging: X-Plex-Container-Start/Size)
  /library/sections/1/collections  one collection -> /library/collections/500/children
  /library/sections/2/all          one show -> two seasons -> two episodes each (season 1's episodes carry a
                                   credits marker 20 s before the end; season 2's have none, for the fallback)
  /library/metadata/300/allLeaves  every episode of the show, in order (the app finds the next episode here)
  /library/metadata/<id>           full metadata, streams from ffprobe; multi-audio.mkv gets two versions,
                                   and <name>.version-<label>.mkv beside <name>.mkv is another version of it
  /hubs/continueWatching/items, /library/recentlyAdded, /hubs/search
  /:/timeline, /:/scrobble, /:/unscrobble, PUT /library/parts/<id>   recorded and logged
  /library/parts/<id>/<stamp>/file.<ext>   the file itself, with HTTP range support
  /library/metadata/<id>/thumb|art/<n>     <name>-poster / <name>-fanart image beside the file, else generated PNG
  /library/metadata/<id>/clearLogo/<n>     the title logo (transparent PNG): <name>-logo.png beside the file, else
                                           drawn in Poppins with Pillow; real films only, none without either
  /library/metadata/<id>/related           "More like this" hubs: films sharing a genre, then the same studio
  /people/<slug>.png                       cast headshots (absolute URLs in Role, as Plex gives them)
  /photo/:/transcode?url=<artwork>&width=W  that artwork shrunk to W px wide (needs ffmpeg); logged as IMAGE SHRINK

Real films: a <name>.json beside <name>.mkv (title, year, summary, tagline, genres, directors,
writers, cast [{"name", "role", "photo": false for none}], contentRating, studio) makes the film "real":
listed first and alone in Recently added. tools/fetch_sample_media.sh builds such a folder from the
Blender Foundation's open movies. Every film gets made-up ratings (IMDb, Rotten Tomatoes critics and
audience) in the current `Rating` list form; "Trap: size mismatch" uses the older top-level fields.

Awkward cases, which the app must handle:
  * "Trap: transcode-only"  its part key is a /video/:/transcode/ URL: must be refused, never requested
  * "Trap: size mismatch"   the advertised size differs from the file: delivery check must say SUSPECT

Any other request whose path contains "transcode" is logged as an ERROR: CinemaEngine must never ask
for one. The image shrinker is the single exception, and only for the server's own artwork. With --token, a request without the X-Plex-Token header gets 401, and a token found in a URL
query string is logged as an ERROR (the app must send it as a header).

Usage: tools/mock_plex_server.py <media-dir> [--port 32400] [--bind 127.0.0.1] [--token T] [--gdm]
Local testing only; binds to localhost by default. Use --bind 0.0.0.0 --gdm to test from a Fire TV.
"""
import argparse
import json
import os
import re
import socket
import struct
import subprocess
import sys
import threading
import time
import zlib
from functools import lru_cache
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

MACHINE_ID = "mock-pms-0001"
NAME = "Mock PMS"
VERSION = "1.41.0.0000-mock"
FILLER = 80
STAMP = 1700000000

state_lock = threading.Lock()
progress = {}      # ratingKey -> viewOffset ms
viewcount = {}     # ratingKey -> count
selected = {}      # part id -> {"audio": stream id, "subtitle": stream id}


def log(level, msg):
    print(f"{time.strftime('%H:%M:%S')} {level:5} {msg}", flush=True)


def png(w, h, rgb):
    raw = b"".join(b"\x00" + bytes(rgb) * w for _ in range(h))
    def chunk(t, d):
        return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)) + \
        chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b"")


FONT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "res", "font", "poppins_bold.ttf")


def slug(name):
    return re.sub(r"[^a-z0-9]+", "-", name.lower()).strip("-")


def made_up_ratings(rk):
    """Test values only, the same every run: IMDb out of 10, Rotten Tomatoes as tenths of a percent."""
    h = int(rk) * 2654435761 & 0xFFFFFFFF
    return [{"image": "imdb://image.rating", "value": round(5.5 + (h % 35) / 10, 1), "type": "audience"},
            {"image": "rottentomatoes://image.rating.ripe", "value": round(6 + (h >> 8) % 39 / 10, 1), "type": "critic"},
            {"image": "rottentomatoes://image.rating.upright", "value": round(6 + (h >> 16) % 37 / 10, 1), "type": "audience"}]


@lru_cache(maxsize=64)
def drawn_png(text, w, h, transparent):
    """A title logo (gold text on transparency, so it can't be mistaken for the app's text title) or a
    headshot (initials on a colour), or None without Pillow."""
    try:
        from PIL import Image, ImageDraw, ImageFont
    except ImportError:
        return None
    import io
    font = ImageFont.truetype(FONT, 140 if transparent else 110) if os.path.exists(FONT) else ImageFont.load_default()
    if transparent:
        probe_img = ImageDraw.Draw(Image.new("RGBA", (1, 1)))
        l, t, r, b = probe_img.textbbox((0, 0), text, font=font)
        img = Image.new("RGBA", (r - l + 20, b - t + 20), (0, 0, 0, 0))
        ImageDraw.Draw(img).text((10 - l, 10 - t), text, font=font, fill=(232, 178, 84, 255), stroke_width=3, stroke_fill=(90, 50, 10, 255))
    else:
        hsh = zlib.crc32(text.encode())
        img = Image.new("RGB", (w, h), (60 + hsh % 90, 50 + (hsh >> 8) % 80, 40 + (hsh >> 16) % 70))
        ImageDraw.Draw(img).text((w / 2, h / 2), text, font=font, fill=(248, 242, 230), anchor="mm")
    out = io.BytesIO()
    img.save(out, "PNG")
    return out.getvalue()


def plex_resolution(w, h):
    """Plex's label goes by width, so a 1280x544 scope film is "720", not "544"."""
    if not w or not h:
        return ""
    for min_w, min_h, label in ((3200, 1500, "4k"), (1700, 800, "1080"), (1200, 500, "720"), (700, 380, "480")):
        if w >= min_w or h >= min_h:
            return label
    return "sd"


def probe(path):
    try:
        out = subprocess.run(["ffprobe", "-v", "error", "-show_streams", "-show_format", "-of", "json", path],
                             capture_output=True, text=True, timeout=20).stdout
        return json.loads(out)
    except Exception as e:  # noqa: BLE001
        log("WARN", f"ffprobe failed for {path}: {e}")
        return {"streams": [], "format": {}}


class Library:
    def __init__(self, media, demo=False):
        self.media = media
        # <name>.version-<label>.mkv beside <name>.mkv is another version of that film, not a film of its own.
        all_mkv = sorted(f for f in os.listdir(media) if f.endswith(".mkv"))
        files = [f for f in all_mkv if ".version-" not in f]
        extra_versions = {f: [v for v in all_mkv if v.startswith(f.rsplit(".", 1)[0] + ".version-")] for f in files}
        # Films with a <name>.json sidecar (tools/fetch_sample_media.sh) are "real": they come first.
        files.sort(key=lambda f: not os.path.exists(os.path.join(media, f.rsplit(".", 1)[0] + ".json")))
        self.art = {}     # ratingKey -> {"thumb": path, "art": path} for real artwork files
        self.real = []    # ratingKeys of films with sidecar metadata
        self.items = {}   # ratingKey -> metadata dict (full)
        self.parts = {}   # part id -> (path, advertised size)
        self.sub_files = {}  # stream id -> path of a subtitle file beside the film
        self.films, self.episodes = [], []
        self.children = {}  # show or season ratingKey -> its children's ratingKeys, in order
        next_part = 9000
        for i, f in enumerate(files):
            rk = str(1000 + i)
            title = f.rsplit(".", 1)[0]
            versions = [f] + (["ac3_5.1.mkv"] if f == "multi-audio.mkv" and "ac3_5.1.mkv" in files else []) + extra_versions[f]
            media_list = []
            for v in versions:
                next_part += 1
                media_list.append(self.media_entry(rk, next_part, v))
            side = self.sidecar(f)
            if side:
                title = side.pop("title", title)
                self.real.append(rk)
                stem = f.rsplit(".", 1)[0]
                self.art[rk] = {k: p for k, p in (("thumb", self.find_image(stem, "poster")), ("art", self.find_image(stem, "fanart"))) if p}
            extra = {"year": 2000 + i, "Rating": made_up_ratings(rk)} | (side or {})
            if side:
                logo = self.find_image(f.rsplit(".", 1)[0], "logo")
                if logo or drawn_png(title, 0, 0, True):
                    self.art[rk]["clearLogo"] = logo or ("draw", title)
                    extra["Image"] = [{"type": "coverPoster", "url": f"/library/metadata/{rk}/thumb/1"},
                                      {"type": "background", "url": f"/library/metadata/{rk}/art/1"},
                                      {"type": "clearLogo", "url": f"/library/metadata/{rk}/clearLogo/{STAMP + 1}"}]
            self.items[rk] = self.meta(rk, "movie", title, media_list, **extra)
            self.films.append(rk)
        if files and not demo:
            first = files[0]
            # Traps.
            next_part += 1
            m = self.media_entry("1900", next_part, first)
            m["Part"][0]["key"] = f"/video/:/transcode/universal/start.m3u8?path=/library/metadata/1900"
            self.items["1900"] = self.meta("1900", "movie", "Trap: transcode-only", [m], year=1999)
            next_part += 1
            m = self.media_entry("1901", next_part, first, size_delta=12345)
            # Older servers: one critic and one audience score as top-level fields, no Rating list.
            self.items["1901"] = self.meta("1901", "movie", "Trap: size mismatch", [m], year=1999,
                                           rating=8.1, ratingImage="rottentomatoes://image.rating.ripe",
                                           audienceRating=7.6, audienceRatingImage="rottentomatoes://image.rating.upright")
            self.films += ["1900", "1901"]
            # A show with two seasons of two episodes (the same files again in season 2). Watched
            # counts of the show and seasons follow the episodes' (see view()).
            self.items["300"] = self.meta("300", "show", "Mock Show", [], key="/library/metadata/300/children", childCount=2, leafCount=4)
            self.children["300"] = []
            for sn in (1, 2):
                srk = str(300 + sn)
                self.items[srk] = self.meta(srk, "season", f"Season {sn}", [], key=f"/library/metadata/{srk}/children",
                                            parentTitle="Mock Show", index=sn, leafCount=2, parentRatingKey="300")
                self.children["300"].append(srk)
                self.children[srk] = []
                for n, f2 in enumerate(files[:2], start=1):
                    next_part += 1
                    rk = str(3000 + sn * 10 + n)
                    media = [self.media_entry(rk, next_part, f2)]
                    extra = {}
                    dur = media[0].get("duration") or 0
                    if sn == 1 and dur > 40_000:
                        # As PMS gives them with includeMarkers=1 (credit detection on).
                        extra["Marker"] = [{"id": int(rk), "type": "credits", "startTimeOffset": dur - 20_000, "endTimeOffset": dur, "final": True}]
                    # Season 1 has episode names; season 2's titles are the bare file names, as Plex
                    # gives for unmatched files (the app must show "Episode N" instead).
                    title = ["The Signal", "Crossing Over"][n - 1] if sn == 1 else f2
                    self.items[rk] = self.meta(rk, "episode", title, media,
                                               grandparentTitle="Mock Show", parentTitle=f"Season {sn}", index=n, parentIndex=sn,
                                               parentRatingKey=srk, grandparentRatingKey="300",
                                               grandparentThumb="/library/metadata/300/thumb/1", **extra)
                    self.children[srk].append(rk)
                    self.episodes.append(rk)
        for i in range(0 if demo else FILLER):
            rk = str(5000 + i)
            self.items[rk] = self.meta(rk, "movie", f"Filler {i:03d}", [], year=1990)
            self.films.append(rk)
        log("INFO", f"Library: {len(files)} file(s), {len(self.films)} films (incl. traps and filler), {len(self.episodes)} episodes")

    def sidecar(self, fname):
        """Real metadata from <name>.json: title, year, summary, tagline, genres, directors, contentRating, studio."""
        path = os.path.join(self.media, fname.rsplit(".", 1)[0] + ".json")
        if not os.path.exists(path):
            return None
        with open(path, encoding="utf-8") as fh:
            d = json.load(fh)
        out = {k: d[k] for k in ("title", "year", "summary", "tagline", "contentRating", "studio", "originallyAvailableAt") if k in d}
        if "genres" in d:
            out["Genre"] = [{"tag": g} for g in d["genres"]]
        if "directors" in d:
            out["Director"] = [{"tag": g} for g in d["directors"]]
        if "writers" in d:
            out["Writer"] = [{"tag": g} for g in d["writers"]]
        if "cast" in d:
            # The thumb is filled in per request (an absolute URL on this server, see view()).
            out["Role"] = [{"tag": c["name"], "role": c.get("role", ""), "photo": c.get("photo", True)} for c in d["cast"]]
        return out

    def find_image(self, stem, kind):
        for ext in ("jpg", "jpeg", "png"):
            p = os.path.join(self.media, f"{stem}-{kind}.{ext}")
            if os.path.exists(p):
                return p
        return None

    def media_entry(self, rk, part_id, fname, size_delta=0):
        path = os.path.join(self.media, fname)
        size = os.path.getsize(path)
        info = probe(path)
        fmt = info.get("format", {})
        dur = int(float(fmt.get("duration", 0)) * 1000)
        streams, vcodec, acodec, ach, w, h = [], "", "", None, None, None
        sid = part_id * 10
        for s in info.get("streams", []):
            t = s.get("codec_type")
            tags = s.get("tags", {})
            sid += 1
            base = {"id": sid, "index": s.get("index"), "codec": "dca" if s.get("codec_name") == "dts" else s.get("codec_name"),
                    "language": tags.get("language", ""), "languageCode": tags.get("language", ""), "title": tags.get("title", "")}
            if t == "video" and s.get("disposition", {}).get("attached_pic") != 1 and s.get("codec_name") not in ("png", "mjpeg"):
                num, den = (s.get("r_frame_rate", "0/1").split("/") + ["1"])[:2]
                base.update(streamType=1, width=s.get("width"), height=s.get("height"), profile=(s.get("profile") or "").lower(),
                            frameRate=round(int(num) / max(int(den), 1), 3), bitDepth=8)
                vcodec, w, h = s.get("codec_name"), s.get("width"), s.get("height")
            elif t == "audio":
                ch = s.get("channels")
                lay = s.get("channel_layout", "")
                base.update(streamType=2, channels=ch, audioChannelLayout=lay, samplingRate=int(s.get("sample_rate", 0)),
                            displayTitle=f"{tags.get('language', 'Unknown')} ({base['codec'].upper()} {lay})",
                            default=s.get("disposition", {}).get("default") == 1)
                if not acodec:
                    acodec, ach = base["codec"], ch
            elif t == "subtitle":
                base.update(streamType=3, displayTitle=f"{tags.get('language', 'Unknown')} ({s.get('codec_name')})")
            else:
                continue
            streams.append(base)
        # Subtitle files beside the film (<name>.<lang>.srt|vtt|ass), as Plex lists them: no index,
        # a key under /library/streams.
        stem = fname.rsplit(".", 1)[0]
        for side in sorted(os.listdir(self.media)):
            parts = side.split(".")
            if len(parts) == 3 and parts[0] == stem and parts[2] in ("srt", "vtt", "ass", "ssa"):
                sid += 1
                lang, ext = parts[1], parts[2]
                streams.append({"id": sid, "streamType": 3, "codec": ext, "key": f"/library/streams/{sid}",
                                "language": lang, "languageCode": lang, "title": "",
                                "displayTitle": f"{lang} ({ext.upper()} External)", "extendedDisplayTitle": f"{lang} ({ext.upper()} External)"})
                self.sub_files[sid] = os.path.join(self.media, side)
        audio = [s for s in streams if s["streamType"] == 2]
        if audio:
            (next((s for s in audio if s.get("default")), audio[0]))["selected"] = True
        ext = fname.rsplit(".", 1)[-1]
        self.parts[part_id] = (path, size + size_delta)
        return {"id": part_id, "duration": dur, "bitrate": int(int(fmt.get("bit_rate", 0)) / 1000), "width": w, "height": h,
                "videoResolution": plex_resolution(w, h), "videoCodec": vcodec, "audioCodec": acodec, "audioChannels": ach,
                "container": ext, "Part": [{"id": part_id, "key": f"/library/parts/{part_id}/{STAMP}/file.{ext}",
                                            "file": f"/mock/{fname}", "size": size + size_delta, "container": ext,
                                            "duration": dur, "Stream": streams}]}

    def meta(self, rk, typ, title, media, key=None, **extra):
        d = {"ratingKey": rk, "key": key or f"/library/metadata/{rk}", "type": typ, "title": title,
             "summary": f"Synthetic test item {rk} served by tools/mock_plex_server.py.",
             "thumb": f"/library/metadata/{rk}/thumb/1", "art": f"/library/metadata/{rk}/art/1", "Media": media}
        if media:
            d["duration"] = media[0]["duration"]
        d.update(extra)
        return d

    def related(self, rk):
        """Hubs as PMS gives them for /related: films sharing a genre, then more from the studio."""
        me = self.items[rk]
        pool = [r for r in (self.real or self.films[:6]) if r != rk]
        genres = {g["tag"] for g in me.get("Genre", [])}
        similar = [r for r in pool if genres & {g["tag"] for g in self.items[r].get("Genre", [])}]
        studio = [r for r in pool if me.get("studio") and self.items[r].get("studio") == me.get("studio") and r not in similar]
        hubs = [("Similar films", similar), (f"More from {me.get('studio', '')}", studio)]
        return [{"title": t, "type": "movie", "hubIdentifier": f"movie.related.{n}", "size": len(rks),
                 "Metadata": [self.view(r, False) for r in rks]} for n, (t, rks) in enumerate(hubs) if rks]

    def view(self, rk, full, base=""):
        d = dict(self.items[rk])
        if "Role" in d:
            if full:
                d["Role"] = [{"tag": c["tag"], "role": c["role"]} | ({"thumb": f"{base}/people/{slug(c['tag'])}.png"} if c["photo"] else {})
                             for c in d["Role"]]
            else:
                d.pop("Role")
        if not full:
            for k in ("Writer", "Image", "Marker"):
                d.pop(k, None)
        with state_lock:
            if d.get("type") in ("show", "season"):
                leaves = [e for c in self.children.get(rk, []) for e in (self.children.get(c) or [c])]
                d["viewedLeafCount"] = sum(1 for e in leaves if viewcount.get(e))
            if rk in progress:
                d["viewOffset"] = progress[rk]
            if viewcount.get(rk):
                d["viewCount"] = viewcount[rk]
            sel = {pid: dict(v) for pid, v in selected.items()}
        if not full:
            d["Media"] = [{k: v for k, v in m.items() if k != "Part"} | {"Part": [{k: v for k, v in p.items() if k != "Stream"} for p in m["Part"]]}
                          for m in d.get("Media", [])]
        else:
            d["Media"] = json.loads(json.dumps(d.get("Media", [])))
            for m in d["Media"]:
                for p in m["Part"]:
                    s = sel.get(p["id"], {})
                    for st in p["Stream"]:
                        if st["streamType"] == 2 and "audio" in s:
                            st["selected"] = st["id"] == s["audio"]
                        if st["streamType"] == 3 and "subtitle" in s:
                            st["selected"] = st["id"] == s["subtitle"]
        return d


def make_handler(lib, token):
    class H(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            pass

        def send_json(self, obj, code=200):
            body = json.dumps(obj).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)

        def container(self, items, total=None, start=0, **extra):
            mc = {"size": len(items), "offset": start, "Metadata": items}
            if total is not None:
                mc["totalSize"] = total
            mc.update(extra)
            return {"MediaContainer": mc}

        def paged(self, rks, q, full=False):
            start = int(q.get("X-Plex-Container-Start", [self.headers.get("X-Plex-Container-Start", "0")])[0])
            size = int(q.get("X-Plex-Container-Size", [self.headers.get("X-Plex-Container-Size", "50")])[0])
            chunk = rks[start:start + size]
            return self.container([lib.view(rk, full) for rk in chunk], total=len(rks), start=start)

        def authorised(self, path, q):
            if any(k.lower() == "x-plex-token" for k in q):
                log("ERROR", f"Token sent in the URL query of {path}: it must be a header")
            if not token or path == "/identity":
                return True
            if self.headers.get("X-Plex-Token") != token:
                log("WARN", f"401 {self.command} {path} (no or wrong X-Plex-Token header)")
                self.send_json({"error": "unauthorized"}, 401)
                return False
            return True

        def do_HEAD(self):
            self.do_GET()

        def do_PUT(self):
            u = urlparse(self.path)
            q = parse_qs(u.query)
            n = int(self.headers.get("Content-Length", 0) or 0)
            if n:
                self.rfile.read(n)
            if not self.authorised(u.path, q):
                return
            m = re.match(r"^/library/parts/(\d+)$", u.path)
            if m:
                pid = int(m.group(1))
                with state_lock:
                    s = selected.setdefault(pid, {})
                    if "audioStreamID" in q:
                        s["audio"] = int(q["audioStreamID"][0])
                    if "subtitleStreamID" in q:
                        s["subtitle"] = int(q["subtitleStreamID"][0])
                log("INFO", f"STREAMS part {pid}: {selected[pid]}")
                return self.send_json({})
            self.send_json({"error": "not found"}, 404)

        def do_POST(self):
            self.do_PUT()

        def artwork(self, path):
            """(bytes, content type) of /library/metadata/<id>/thumb|art/<n>, or None."""
            m = re.match(r"^/library/metadata/(\d+)/(thumb|art|clearLogo)/\d+$", path)
            if not m:
                return None
            img = lib.art.get(m.group(1), {}).get(m.group(2))
            if isinstance(img, tuple):
                return drawn_png(img[1], 0, 0, True), "image/png"
            if m.group(2) == "clearLogo" and not img:
                return None
            if img:
                with open(img, "rb") as fh:
                    return fh.read(), "image/png" if img.endswith(".png") else "image/jpeg"
            h = int(m.group(1)) * 2654435761 & 0xFFFFFF
            rgb = ((h >> 16) & 0x7F, (h >> 8) & 0x7F, h & 0x7F)
            return (png(200, 300, rgb) if m.group(2) == "thumb" else png(320, 180, rgb)), "image/png"

        def send_image(self, body, ctype):
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            return self.wfile.write(body)

        def photo_transcode(self, q):
            """Plex's image shrinker, the one transcode endpoint the app may call (artwork only)."""
            if not self.authorised("/photo/:/transcode", q):
                return
            src = q.get("url", [""])[0]
            try:
                width = int(q.get("width", ["0"])[0])
            except ValueError:
                width = 0
            art = self.artwork(src)
            if not art or width <= 0:
                log("ERROR", f"IMAGE SHRINK asked for something other than artwork (url={src!r}, width={width})")
                return self.send_json({"error": "bad photo transcode"}, 400)
            if q.get("upscale", ["1"])[0] != "0":
                log("WARN", f"IMAGE SHRINK without upscale=0 for {src}")
            body, _ = art
            try:
                out = subprocess.run(
                    ["ffmpeg", "-v", "error", "-i", "pipe:0", "-vf", f"scale='min({width},iw)':-2",
                     "-frames:v", "1", "-f", "image2", "-c:v", "mjpeg", "-q:v", "3", "pipe:1"],
                    input=body, capture_output=True, timeout=20)
                if out.returncode != 0 or not out.stdout:
                    raise RuntimeError(out.stderr.decode(errors="replace").strip() or f"exit {out.returncode}")
            except Exception as e:  # noqa: BLE001
                log("WARN", f"IMAGE SHRINK failed for {src}: {e}")
                return self.send_json({"error": "shrink failed"}, 500)
            log("INFO", f"IMAGE SHRINK {src} -> {width} px wide ({len(body)} -> {len(out.stdout)} bytes)")
            return self.send_image(out.stdout, "image/jpeg")

        def do_GET(self):
            u = urlparse(self.path)
            path, q = u.path, parse_qs(u.query)
            if path == "/photo/:/transcode":
                return self.photo_transcode(q)
            if "transcode" in self.path.lower():
                log("ERROR", f"TRANSCODE REQUEST {self.command} {path}: CinemaEngine must never ask for this")
                return self.send_json({"error": "transcode requested"}, 400)
            if not self.authorised(path, q):
                return
            if path == "/identity":
                return self.send_json({"MediaContainer": {"size": 0, "claimed": True, "machineIdentifier": MACHINE_ID, "version": VERSION}})
            if path == "/":
                return self.send_json({"MediaContainer": {"machineIdentifier": MACHINE_ID, "version": VERSION, "friendlyName": NAME}})
            if path == "/library/sections":
                return self.send_json({"MediaContainer": {"size": 3, "Directory": [
                    {"key": "1", "type": "movie", "title": "Films"}, {"key": "2", "type": "show", "title": "TV Shows"},
                    {"key": "3", "type": "artist", "title": "Music"}]}})
            if path == "/library/sections/1/all":
                return self.send_json(self.paged(lib.films, q))
            if path == "/library/sections/2/all":
                return self.send_json(self.paged([rk for rk in ["300"] if rk in lib.items], q))
            if path == "/library/sections/1/collections":
                c = lib.meta("500", "collection", "Test collection", [], key="/library/collections/500/children", childCount=2)
                return self.send_json(self.container([c], total=1))
            if path == "/library/collections/500/children":
                return self.send_json(self.paged(lib.films[:2], q))
            m = re.match(r"^/library/metadata/(\d+)/children$", path)
            if m and m.group(1) in lib.children:
                return self.send_json(self.paged(lib.children[m.group(1)], q))
            if path == "/library/metadata/300/allLeaves" and "300" in lib.items:
                return self.send_json(self.paged(lib.episodes, q))
            m = re.match(r"^/library/metadata/(\d+)$", path)
            if m and m.group(1) in lib.items:
                if lib.items[m.group(1)].get("Marker") and q.get("includeMarkers", ["0"])[0] != "1":
                    log("WARN", f"METADATA {m.group(1)} asked without includeMarkers=1: the app gets no credits marker")
                return self.send_json(self.container([lib.view(m.group(1), True, base=f"http://{self.headers.get('Host', 'localhost')}")]))
            m = re.match(r"^/library/metadata/(\d+)/related$", path)
            if m and m.group(1) in lib.items:
                hubs = lib.related(m.group(1))
                log("INFO", f"RELATED {m.group(1)}: {sum(len(h['Metadata']) for h in hubs)} film(s)")
                return self.send_json({"MediaContainer": {"size": len(hubs), "Hub": hubs}})
            m = re.match(r"^/people/([a-z0-9-]+)\.png$", path)
            if m:
                initials = "".join(w[:1].upper() for w in m.group(1).split("-")[:1] + m.group(1).split("-")[1:][-1:])
                h = zlib.crc32(m.group(1).encode())
                return self.send_image(drawn_png(initials, 300, 300, False) or png(300, 300, (60 + h % 90, 50 + (h >> 8) % 80, 40 + (h >> 16) % 70)), "image/png")
            art = self.artwork(path)
            if art:
                return self.send_image(*art)
            if path in ("/hubs/continueWatching/items", "/library/onDeck"):
                with state_lock:
                    rks = [rk for rk, off in progress.items() if off > 0 and rk in lib.items]
                return self.send_json(self.container([lib.view(rk, False) for rk in rks], total=len(rks)))
            if path == "/library/recentlyAdded":
                # With real films present, only they are "recently added" (the synthetic ones stay in the library).
                recent = lib.real or [rk for rk in reversed(lib.films) if not rk.startswith("5")]
                return self.send_json(self.paged(recent + lib.episodes, q))
            if path == "/hubs/search":
                term = q.get("query", [""])[0].lower()
                hits = [rk for rk in lib.films + [r for r in ["300"] if r in lib.items] + lib.episodes if term in lib.items[rk]["title"].lower()]
                hub = lambda t, typ: {"title": t, "type": typ, "size": 0, "Metadata": [lib.view(rk, False) for rk in hits if lib.items[rk]["type"] == typ]}
                return self.send_json({"MediaContainer": {"Hub": [hub("Movies", "movie"), hub("Shows", "show"), hub("Episodes", "episode")]}})
            if path == "/:/timeline":
                rk, st, t = q.get("ratingKey", ["?"])[0], q.get("state", ["?"])[0], int(q.get("time", ["0"])[0])
                with state_lock:
                    progress[rk] = t
                    dur = lib.items.get(rk, {}).get("duration") or 0
                    if st == "stopped" and dur and t > 0.9 * dur:
                        viewcount[rk] = viewcount.get(rk, 0) + 1
                        progress.pop(rk, None)
                log("INFO", f"TIMELINE {rk} {st} {t / 1000:.1f}s")
                return self.send_json({})
            if path in ("/:/scrobble", "/:/unscrobble"):
                rk = q.get("key", ["?"])[0]
                with state_lock:
                    viewcount[rk] = 1 if path == "/:/scrobble" else 0
                    progress.pop(rk, None)
                log("INFO", f"{path[3:].upper()} {rk}")
                return self.send_json({})
            m = re.match(r"^/library/streams/(\d+)$", path)
            if m and int(m.group(1)) in lib.sub_files:
                if u.query:
                    log("ERROR", f"SUBTITLE FILE asked with parameters ({u.query}): the app must fetch the file as stored")
                with open(lib.sub_files[int(m.group(1))], "rb") as fh:
                    body = fh.read()
                log("INFO", f"SUBTITLE FILE {os.path.basename(lib.sub_files[int(m.group(1))])} ({len(body)} bytes)")
                self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            m = re.match(r"^/library/parts/(\d+)/\d+/file\.\w+$", path)
            if m and int(m.group(1)) in lib.parts:
                return self.serve_file(*lib.parts[int(m.group(1))])
            log("WARN", f"404 {self.command} {path}")
            self.send_json({"error": "not found"}, 404)

        def serve_file(self, fpath, _advertised):
            size = os.path.getsize(fpath)
            start, end = 0, size - 1
            rng = self.headers.get("Range")
            if rng:
                m = re.match(r"bytes=(\d+)-(\d*)", rng)
                if m:
                    start = int(m.group(1))
                    if m.group(2):
                        end = min(int(m.group(2)), size - 1)
            if start >= size:
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{size}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self.send_response(206 if rng else 200)
            self.send_header("Content-Type", "video/x-matroska")
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(end - start + 1))
            if rng:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            self.end_headers()
            if self.command == "HEAD":
                return
            log("INFO", f"FILE {os.path.basename(fpath)} bytes {start}-{end}")
            with open(fpath, "rb") as f:
                f.seek(start)
                left = end - start + 1
                try:
                    while left > 0:
                        b = f.read(min(256 * 1024, left))
                        if not b:
                            break
                        self.wfile.write(b)
                        left -= len(b)
                except (BrokenPipeError, ConnectionResetError):
                    pass
    return H


def gdm_responder(port):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    if hasattr(socket, "SO_REUSEPORT"):
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
    s.bind(("", 32414))
    try:
        mreq = struct.pack("4sl", socket.inet_aton("239.0.0.250"), socket.INADDR_ANY)
        s.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)
    except OSError as e:
        log("WARN", f"GDM: could not join 239.0.0.250 ({e}); broadcast only")
    reply = (f"HTTP/1.0 200 OK\r\nContent-Type: plex/media-server\r\nResource-Identifier: {MACHINE_ID}\r\n"
             f"Name: {NAME}\r\nPort: {port}\r\nVersion: {VERSION}\r\nUpdated-At: {STAMP}\r\n").encode()
    log("INFO", "GDM responder on UDP 32414")
    while True:
        data, addr = s.recvfrom(2048)
        if data.startswith(b"M-SEARCH"):
            s.sendto(reply, addr)
            log("INFO", f"GDM search from {addr[0]}:{addr[1]} answered")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("media")
    ap.add_argument("--port", type=int, default=32400)
    ap.add_argument("--bind", default="127.0.0.1")
    ap.add_argument("--token", default=None, help="require this X-Plex-Token header")
    ap.add_argument("--gdm", action="store_true", help="answer GDM discovery on UDP 32414")
    ap.add_argument("--demo", action="store_true", help="only the films in the folder: no traps, filler or mock show (for judging the UI)")
    ap.add_argument("--machine-id", default=None, help="server identity, to run a second mock beside the first (the app merges servers with the same id)")
    ap.add_argument("--name", default=None, help="server name shown in the app")
    a = ap.parse_args()
    global MACHINE_ID, NAME
    MACHINE_ID = a.machine_id or MACHINE_ID
    NAME = a.name or NAME
    lib = Library(a.media, demo=a.demo)
    if a.gdm:
        threading.Thread(target=gdm_responder, args=(a.port,), daemon=True).start()
    class Server(ThreadingHTTPServer):
        def handle_error(self, request, client_address):
            # The app drops range connections on every seek: not an error.
            if not isinstance(sys.exc_info()[1], (ConnectionResetError, BrokenPipeError)):
                super().handle_error(request, client_address)
    srv = Server((a.bind, a.port), make_handler(lib, a.token))
    log("INFO", f"Mock PMS on http://{a.bind}:{a.port} (token {'required' if a.token else 'not required'})")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    sys.exit(main())
