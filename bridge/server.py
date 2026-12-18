import argparse
import hmac
import ipaddress
import json
import os
import secrets
import shutil
import socket
import ssl
import subprocess
import tempfile
import threading
import time
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import qrcode
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID


class RequestError(Exception):
    def __init__(self, status, message):
        super().__init__(message)
        self.status = status


class Sonora:
    def __init__(self, cli):
        self.cli = cli
        self.lock = threading.Lock()

    def run(self, *arguments):
        try:
            result = subprocess.run(
                [self.cli, *arguments], capture_output=True, encoding="utf-8",
                timeout=8, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
        except (OSError, subprocess.TimeoutExpired, UnicodeError) as error:
            raise RequestError(503, "Sonora CLI did not answer.") from error
        if result.returncode == 3:
            raise RequestError(503, "Open Sonora to continue.")
        if result.returncode:
            if arguments[0] in ("add", "play-next"):
                raise RequestError(422, "Sonora could not queue that song.")
            if arguments[:2] in (("queue", "select"), ("queue", "seek")):
                raise RequestError(422, "Sonora could not control that queue entry.")
            raise RequestError(503, "Sonora CLI refused the request.")
        return result.stdout

    def state(self):
        with self.lock:
            try:
                current = json.loads(self.run("current", "--json"))
                queue = json.loads(self.run("queue", "--json"))
                row = queue.get("current") or {}
                if (current or {}).get("track") != row.get("track"):
                    # Playback may have advanced between the two CLI calls.
                    current = json.loads(self.run("current", "--json"))
                    if (current or {}).get("track") != row.get("track"):
                        raise RequestError(503, "Playback changed during refresh.")
                upcoming = queue["upcoming"]
                previous = queue["previous"]
                return {
                    "current": None if current is None else {
                        "state": current["state"],
                        "uid": row.get("uid"),
                        "position": current.get("position", 0),
                        "duration": current["track"].get("duration", 0),
                        "track": track(current["track"]),
                    },
                    "upcoming": [queue_row(entry) for entry in upcoming],
                    "previous": [queue_row(entry) for entry in previous],
                    "truncated": queue["truncated"],
                }
            except (ValueError, KeyError, TypeError, AttributeError) as error:
                raise RequestError(503, "Sonora CLI returned an unsupported response.") from error

    def command(self, body):
        name = body.get("name")
        if name in ("play", "pause", "next"):
            arguments = (name,)
        elif name == "previous":
            arguments = ("prev",)
        elif name in ("select", "seek"):
            uid = body.get("uid")
            if not isinstance(uid, str) or not uid.isprintable() or not 1 <= len(uid) <= 128:
                raise RequestError(400, "Invalid queue entry.")
            arguments = ("queue", name, "--", uid)
            if name == "seek":
                position = body.get("position")
                if type(position) is not int or not 0 <= position <= 2**31 - 1:
                    raise RequestError(400, "Invalid playback position.")
                arguments += (str(position),)
        elif name in ("add", "play-next"):
            query = body.get("query")
            local = body.get("local", False)
            if (not isinstance(query, str) or not 1 <= len(query.strip()) <= 160
                    or not query.isprintable() or not isinstance(local, bool)):
                raise RequestError(400, "Enter a song title (1–160 characters).")
            arguments = (name, f"--search={query.strip()}")
            if local:
                arguments += ("--local",)
        else:
            raise RequestError(400, "Unknown command.")
        with self.lock:
            self.run(*arguments)


def track(item):
    return {"title": item["title"], "artists": item["artists"]}


def queue_row(entry):
    return {**track(entry["track"]), "uid": entry.get("uid")}


class Bridge(ThreadingHTTPServer):
    def __init__(self, address, sonora, context):
        super().__init__(address, Handler)
        self.socket = context.wrap_socket(self.socket, server_side=True, do_handshake_on_connect=False)
        self.sonora = sonora
        self.pair_code = secrets.token_urlsafe(32)
        self.pair_deadline = time.monotonic() + 300
        self.token = None
        self.pair_lock = threading.Lock()

    def get_request(self):
        connection, address = super().get_request()
        connection.settimeout(10)
        return connection, address

    def pair(self, code):
        with self.pair_lock:
            if (self.token is not None or time.monotonic() >= self.pair_deadline
                    or not isinstance(code, str) or len(code) != 43 or not code.isascii()
                    or not hmac.compare_digest(code.encode(), self.pair_code.encode())):
                raise RequestError(403, "Pairing code expired, used, or invalid. Restart the bridge for a new QR.")
            self.token = secrets.token_urlsafe(32)
            return self.token


class Handler(BaseHTTPRequestHandler):
    def handle(self):
        try:
            super().handle()
        except (ssl.SSLError, ConnectionError):
            pass

    def log_message(self, *_):
        pass

    def read_body(self):
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 1 <= size <= 4096 or self.headers.get("Transfer-Encoding"):
                raise ValueError
            body = json.loads(self.rfile.read(size))
            if not isinstance(body, dict):
                raise ValueError
            return body
        except (ValueError, UnicodeError) as error:
            raise RequestError(400, "Invalid JSON request.") from error

    def reply(self, status, body):
        response = json.dumps(body, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(response)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(response)

    def authorized(self):
        token = self.server.token
        return token is not None and hmac.compare_digest(
            self.headers.get("Authorization", "").encode(), f"Bearer {token}".encode(),
        )

    def handle_api(self):
        try:
            route = (self.command, self.path)
            if route == ("POST", "/v1/pair"):
                body = {"token": self.server.pair(self.read_body().get("code"))}
            elif not self.authorized():
                raise RequestError(401, "Pair with Sonora again.")
            elif route == ("GET", "/v1/state"):
                body = self.server.sonora.state()
            elif route == ("POST", "/v1/command"):
                self.server.sonora.command(self.read_body())
                body = {}
            else:
                raise RequestError(404, "Unknown route.")
            self.reply(200, body)
        except RequestError as error:
            self.reply(error.status, {"error": str(error)})

    do_GET = do_POST = handle_api


def tls_identity(ip):
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Jackfruit")])
    now = datetime.now(timezone.utc)
    certificate = (
        x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(minutes=10)).not_valid_after(now + timedelta(days=7))
        .add_extension(x509.SubjectAlternativeName([x509.IPAddress(ip)]), critical=False)
        .sign(key, hashes.SHA256())
    )
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    # Load the temporary key without leaving credentials in the repository.
    with tempfile.TemporaryDirectory() as directory:
        cert_file = Path(directory) / "cert.pem"
        key_file = Path(directory) / "key.pem"
        cert_file.write_bytes(certificate.public_bytes(serialization.Encoding.PEM))
        with os.fdopen(os.open(key_file, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as file:
            file.write(key.private_bytes(
                serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption(),
            ))
        context.load_cert_chain(cert_file, key_file)
    return context, certificate


def lan_ip():
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
        probe.connect(("192.0.2.1", 9))
        return probe.getsockname()[0]


def main():
    parser = argparse.ArgumentParser(description="Pair an Android phone with Sonora over the LAN.")
    parser.add_argument("--sonora", default="sonora", help="Path to the Sonora CLI")
    parser.add_argument("--ip", type=ipaddress.IPv4Address, help="Bind to this LAN IPv4 address")
    parser.add_argument("--port", default=8765, type=int)
    args = parser.parse_args()
    cli = shutil.which(args.sonora)
    if cli is None or Path(cli).suffix.lower() in (".cmd", ".bat"):
        parser.error("Pass the Sonora CLI executable with --sonora.")
    try:
        ip = args.ip or ipaddress.IPv4Address(lan_ip())
        if ip.is_unspecified or ip.is_multicast or not 1 <= args.port <= 65535:
            parser.error("Choose a concrete LAN IPv4 address and a port from 1 to 65535.")
        context, certificate = tls_identity(ip)
        with Bridge((str(ip), args.port), Sonora(cli), context) as bridge:
            fingerprint = certificate.fingerprint(hashes.SHA256()).hex()
            qr = qrcode.QRCode(border=4)
            qr.add_data(f"jackfruit:1:{ip}:{args.port}:{fingerprint}:{bridge.pair_code}")
            print(f"Jackfruit bridge is listening on {ip}:{args.port}. Scan within 5 minutes.")
            qr.print_ascii(invert=True)
            print("Ctrl+C stops the bridge and revokes access.", flush=True)
            bridge.serve_forever()
    except KeyboardInterrupt:
        pass
    except OSError as error:
        parser.exit(1, f"Cannot start the bridge: {error}\n")


if __name__ == "__main__":
    main()
