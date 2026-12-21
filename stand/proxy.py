"""A throwaway Jellyfin with a subtitle fetcher: forwards everything to the real server, but lists an "Open Subtitles"
fetcher and answers subtitle searches with fixed sample rows, so the screenshots need no OpenSubtitles account.
Usage: proxy.py <listen port> <server port>"""
import http.client, json, re, socket, sys, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT, UP = int(sys.argv[1]), int(sys.argv[2])
NAMES = [("Sintel.2010.1080p.BluRay.x264", False), ("Sintel.2010.720p.BluRay.x264", False), ("Sintel.2010.1080p.WEB-DL.SDH", True),
         ("Sintel.2010.4K.DCP", False), ("Sintel.2010.DVDRip.XviD", False)]
ROWS = [{"ThreeLetterISOLanguageName": "eng", "Id": f"sample_srt-eng-{i}", "ProviderName": "Open Subtitles", "Name": n, "Format": "srt",
         "HearingImpaired": h, "Forced": False, "DownloadCount": 1000 - i} for i, (n, h) in enumerate(NAMES)]

class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def answer(self, body):
        data = json.dumps(body).encode()
        self.send_response(200); self.send_header("Content-Type", "application/json"); self.send_header("Content-Length", str(len(data)))
        self.end_headers(); self.wfile.write(data)
    def handle_any(self):
        path = self.path.split("?")[0]
        if self.headers.get("Upgrade"): return self.tunnel()
        if self.command == "GET" and re.search(r"/RemoteSearch/Subtitles/[^/]+$", path):
            print("search", path, flush=True); return self.answer(ROWS)
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0)) or None
        up = http.client.HTTPConnection("127.0.0.1", UP, timeout=120)
        heads = {k: v for k, v in self.headers.items() if k.lower() not in ("accept-encoding", "connection")}
        up.request(self.command, self.path, body, heads)
        r = up.getresponse()
        if path.lower().endswith("/libraries/availableoptions") and r.status == 200:
            data = json.loads(r.read()); data["SubtitleFetchers"] = [{"Name": "Open Subtitles", "DefaultEnabled": True}]
            print("options", flush=True); return self.answer(data)
        self.send_response(r.status)
        length = r.getheader("Content-Length")
        for k, v in r.getheaders():
            if k.lower() not in ("transfer-encoding", "connection", "date", "server"): self.send_header(k, v)
        bodyless = self.command == "HEAD" or r.status in (204, 304)
        if length is None and not bodyless: self.send_header("Transfer-Encoding", "chunked")
        self.end_headers()
        if bodyless: return
        while chunk := r.read(65536):
            self.wfile.write(chunk if length else b"%x\r\n%s\r\n" % (len(chunk), chunk))
        if length is None: self.wfile.write(b"0\r\n\r\n")
    def tunnel(self):
        up = socket.create_connection(("127.0.0.1", UP))
        up.sendall((self.requestline + "\r\n" + "".join(f"{k}: {v}\r\n" for k, v in self.headers.items()) + "\r\n").encode())
        def pump(a, b):
            try:
                while d := a.recv(65536): b.sendall(d)
            except OSError: pass
            for s in (a, b):
                try: s.shutdown(socket.SHUT_RDWR)
                except OSError: pass
        t = threading.Thread(target=pump, args=(up, self.connection), daemon=True); t.start()
        pump(self.connection, up); self.close_connection = True
    do_GET = do_POST = do_DELETE = do_PUT = do_HEAD = do_OPTIONS = handle_any

class S(ThreadingHTTPServer):
    daemon_threads = True
    def handle_error(self, *a): pass
S(("0.0.0.0", PORT), H).serve_forever(poll_interval=0.05)
