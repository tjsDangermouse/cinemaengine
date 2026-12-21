#!/usr/bin/env python3
"""Minimal DLNA/UPnP MediaServer for testing CinemaEngine without a real server.

Serves a device description, a ContentDirectory (SOAP Browse + DIDL-Lite) and the media files
with HTTP range support. It deliberately includes awkward cases:

  * every film offers a transcoded resource (DLNA.ORG_CI=1, /transcode/ URL) before the original
  * "Only transcoded"       - no original resource at all (must be rejected)
  * "No DLNA flags"         - original without CI flag (must play, marked UNVERIFIED)
  * "Mislabelled (TS)"      - advertised as Matroska, delivers MPEG-TS (must be flagged SUSPECT)
  * "Server says converted" - resource claims CI=0 but the HTTP response says CI=1 (must be refused)
  * 100 filler items        - pagination

Any request for a /transcode/ URL is logged as an ERROR: CinemaEngine must never ask for one.
No SSDP responder: add the server by address (http://<host>:<port>/DeviceDescription.xml).

Usage: tools/mock_dlna_server.py <media-dir> [--port 32469] [--bind 127.0.0.1]
Local testing only; binds to localhost by default.
"""
import argparse
import html
import os
import re
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

CD = "urn:schemas-upnp-org:service:ContentDirectory:1"
FILLER = 100


def build_library(media):
    films = sorted(f for f in os.listdir(media) if f.endswith(".mkv"))
    items = []
    for f in films:
        size = os.path.getsize(os.path.join(media, f))
        items.append((f"film-{f}", f.rsplit(".", 1)[0], [
            ("http-get:*:video/mpeg:DLNA.ORG_PN=MPEG_TS_HD_NA;DLNA.ORG_OP=10;DLNA.ORG_CI=1", f"/transcode/{f}", None),
            ("http-get:*:video/x-matroska:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000", f"/media/{f}", size),
            ("http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_TN", f"/thumb/{f}.jpg", 1000),
        ]))
    if films:
        first = films[0]
        size = os.path.getsize(os.path.join(media, first))
        items.append(("only-transcoded", "Only transcoded", [
            ("http-get:*:video/mpeg:DLNA.ORG_CI=1", f"/transcode/{first}", None)]))
        items.append(("no-flags", "No DLNA flags", [
            ("http-get:*:video/x-matroska:*", f"/media/{first}", size)]))
        ts = next((f for f in os.listdir(media) if f.endswith(".ts")), None)
        if ts:
            items.append(("mislabelled", "Mislabelled (TS)", [
                ("http-get:*:video/x-matroska:DLNA.ORG_CI=0", f"/media/{ts}", size)]))
        items.append(("hdr-converted", "Server says converted", [
            ("http-get:*:video/x-matroska:DLNA.ORG_CI=0", f"/converted/{first}", size)]))
        for i in range(FILLER):
            items.append((f"filler-{i:03d}", f"Filler {i:03d}", [
                ("http-get:*:video/x-matroska:DLNA.ORG_CI=0", f"/media/{first}", size)]))
    return items


def didl(entries):
    return ('<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" '
            'xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">'
            + "".join(entries) + "</DIDL-Lite>")


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def base(self):
        return f"http://{self.headers.get('Host')}"

    def send_xml(self, body, code=200):
        data = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", 'text/xml; charset="utf-8"')
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        path = self.path.split("?")[0]
        if path == "/DeviceDescription.xml":
            return self.send_xml(f"""<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0"><specVersion><major>1</major><minor>0</minor></specVersion>
<device><deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>
<friendlyName>Mock DLNA (CinemaEngine test)</friendlyName><manufacturer>CinemaEngine tools</manufacturer>
<modelName>mock_dlna_server.py</modelName><modelNumber>1</modelNumber><UDN>uuid:cinemaengine-mock-0001</UDN>
<serviceList><service><serviceType>{CD}</serviceType><serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
<controlURL>/ContentDirectory/control.xml</controlURL><eventSubURL>/ContentDirectory/event.xml</eventSubURL>
<SCPDURL>/ContentDirectory/scpd.xml</SCPDURL></service></serviceList></device></root>""")
        if path.startswith("/transcode/"):
            sys.stderr.write(f"ERROR: client requested a transcode URL: {self.path}\n")
            self.send_error(410, "transcode requested")
            return
        for prefix, ci in (("/media/", 0), ("/converted/", 1)):
            if path.startswith(prefix):
                return self.serve_file(os.path.basename(path), ci)
        self.send_error(404)

    def serve_file(self, name, ci):
        full = os.path.join(self.server.media, name)
        if not os.path.isfile(full):
            return self.send_error(404)
        size = os.path.getsize(full)
        start, end = 0, size - 1
        m = re.match(r"bytes=(\d+)-(\d*)", self.headers.get("Range", ""))
        if m:
            start = int(m.group(1))
            end = int(m.group(2)) if m.group(2) else end
            self.send_response(206)
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        else:
            self.send_response(200)
        ctype = "video/mp2t" if name.endswith(".ts") else "video/x-matroska"
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(end - start + 1))
        self.send_header("Accept-Ranges", "bytes")
        if self.headers.get("getcontentFeatures.dlna.org") == "1":
            self.send_header("contentFeatures.dlna.org", f"DLNA.ORG_OP=01;DLNA.ORG_CI={ci}")
        self.end_headers()
        with open(full, "rb") as f:
            f.seek(start)
            left = end - start + 1
            while left > 0:
                chunk = f.read(min(262144, left))
                if not chunk:
                    break
                try:
                    self.wfile.write(chunk)
                except (BrokenPipeError, ConnectionResetError):
                    return
                left -= len(chunk)

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode()
        if not self.path.startswith("/ContentDirectory/control"):
            return self.send_error(404)

        def field(name):
            m = re.search(rf"<{name}>(.*?)</{name}>", body, re.S)
            return html.unescape(m.group(1)) if m else ""

        oid, start, count = field("ObjectID"), int(field("StartingIndex") or 0), int(field("RequestedCount") or 0)
        lib = self.server.library
        if oid == "0":
            children = [f'<container id="1" parentID="0" childCount="1" restricted="1"><dc:title>Video</dc:title>'
                        f'<upnp:class>object.container.storageFolder</upnp:class></container>']
        elif oid == "1":
            children = [f'<container id="2" parentID="1" childCount="{len(lib)}" restricted="1"><dc:title>Movies</dc:title>'
                        f'<upnp:class>object.container.storageFolder</upnp:class></container>']
        elif oid == "2":
            children = []
            for iid, title, res in lib:
                rs = ""
                for pi, url, size in res:
                    size_attr = f' size="{size}"' if size else ""
                    rs += (f'<res protocolInfo="{html.escape(pi)}"{size_attr} duration="0:00:20.000">'
                           f'{html.escape(self.base() + url)}</res>')
                children.append(f'<item id="{iid}" parentID="2" restricted="1"><dc:title>{html.escape(title)}</dc:title>'
                                f'<upnp:class>object.item.videoItem.movie</upnp:class>{rs}</item>')
        else:
            return self.send_xml('<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>'
                                 '<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>'
                                 '<UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>701</errorCode>'
                                 '<errorDescription>No such object</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>', 500)
        page = children[start:start + count] if count > 0 else children[start:]
        result = html.escape(didl(page))
        self.send_xml(f'<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
                      f's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:BrowseResponse xmlns:u="{CD}">'
                      f'<Result>{result}</Result><NumberReturned>{len(page)}</NumberReturned>'
                      f'<TotalMatches>{len(children)}</TotalMatches><UpdateID>1</UpdateID></u:BrowseResponse></s:Body></s:Envelope>')

    def log_message(self, fmt, *args):
        sys.stderr.write("%s\n" % (fmt % args))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("media")
    ap.add_argument("--port", type=int, default=32469)
    ap.add_argument("--bind", default="127.0.0.1")
    a = ap.parse_args()
    srv = ThreadingHTTPServer((a.bind, a.port), Handler)
    srv.media = os.path.abspath(a.media)
    srv.library = build_library(srv.media)
    sys.stderr.write(f"Mock DLNA server on http://{a.bind}:{a.port}/DeviceDescription.xml with {len(srv.library)} items\n")
    srv.serve_forever()


if __name__ == "__main__":
    main()
