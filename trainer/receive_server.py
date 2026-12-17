"""LAN HTTP receiver for syncing .wav samples from VoiceSampleRecorderActivity without USB."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import re
import socket

DATA_ROOT = Path(__file__).resolve().parent / "data"
SAFE_NAME_RE = re.compile(r"^[a-zA-Z0-9_.-]+$")


def get_local_ip() -> str:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect(("8.8.8.8", 80))
        return sock.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        sock.close()


class SampleUploadHandler(BaseHTTPRequestHandler):
    def do_POST(self):
        parts = self.path.strip("/").split("/")
        if len(parts) != 3 or parts[0] != "upload":
            self.send_error(404, "Expected /upload/<label>/<filename>.wav")
            return

        _, label, filename = parts
        if not SAFE_NAME_RE.match(label) or not SAFE_NAME_RE.match(filename) or not filename.lower().endswith(".wav"):
            self.send_error(400, "Invalid label or wav filename")
            return

        length = int(self.headers.get("Content-Length", "0"))
        if length <= 44 or length > 20 * 1024 * 1024:
            self.send_error(400, "Invalid payload size")
            return

        payload = self.rfile.read(length)
        target_dir = DATA_ROOT / label
        target_dir.mkdir(parents=True, exist_ok=True)
        out_path = target_dir / filename
        out_path.write_bytes(payload)

        count = len(list(target_dir.glob("*.wav")))
        print(f"[OK] {label}/{filename} ({length / 1024:.1f} KB) -> {count} files in {label}")
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b"ok")

    def log_message(self, format, *args):
        return


def main():
    port = 5050
    DATA_ROOT.mkdir(parents=True, exist_ok=True)
    ip = get_local_ip()
    print("=" * 60)
    print(f"Wi-Fi Sample Receiver running at: {ip}:{port}")
    print(f"In TroLyAo -> VOICE DATASET RECORDER -> GUI WI-FI -> enter: {ip}:{port}")
    print(f"Saving into: {DATA_ROOT}")
    print("=" * 60)
    server = ThreadingHTTPServer(("0.0.0.0", port), SampleUploadHandler)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nStopped.")


if __name__ == "__main__":
    main()
