import http.client
import ipaddress
import json
import ssl
import subprocess
import threading
import time
import unittest
from unittest.mock import patch

from cryptography.hazmat.primitives.serialization import Encoding

from server import Bridge, Sonora, tls_identity


class BridgeTest(unittest.TestCase):
    def setUp(self):
        ip = ipaddress.IPv4Address("127.0.0.1")
        context, certificate = tls_identity(ip)
        self.client_tls = ssl.create_default_context(cadata=certificate.public_bytes(Encoding.PEM).decode())
        self.server = Bridge((str(ip), 0), Sonora("fake-sonora"), context)
        thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(thread.join)
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        self.track = {"id": "private", "cover": "C:/private", "title": "First", "artists": ["Sonora"]}
        self.current = {"state": "playing", "track": self.track}
        self.queue = {
            "previous": [], "current": {"track": self.track},
            "upcoming": [{"track": {"title": "Second", "artists": []}}], "truncated": False,
        }
        self.arguments = []
        runner = patch("server.subprocess.run", side_effect=self.sonora_cli)
        runner.start()
        self.addCleanup(runner.stop)

    def sonora_cli(self, args, **kwargs):
        self.arguments.append(args[1:])
        current, queue = self.current, self.queue
        if args[1] == "next":
            queue["current"] = queue["upcoming"].pop(0)
            current["track"] = queue["current"]["track"]
        if args[1] in ("play", "pause"):
            current["state"] = "playing" if args[1] == "play" else "paused"
        value = {"current": current, "queue": queue}.get(args[1])
        return subprocess.CompletedProcess(args, 0, json.dumps(value), "")

    def request(self, route, body=None, token=None, context=None):
        client = http.client.HTTPSConnection(*self.server.server_address, timeout=2,
                                             context=context or self.client_tls)
        headers = {} if token is None else {"Authorization": "Bearer " + token}
        try:
            client.request("GET" if body is None else "POST", route,
                           None if body is None else json.dumps(body), headers)
            response = client.getresponse()
            return response.status, json.loads(response.read())
        finally:
            client.close()

    def test_pair_controls_and_updates_from_desktop(self):
        self.assertEqual(401, self.request("/v1/state")[0])
        self.assertFalse(self.arguments)
        self.assertEqual(403, self.request("/v1/pair", {"code": "wrong"})[0])
        valid = {"code": self.server.pair_code}
        with self.assertRaises(ssl.SSLCertVerificationError):
            self.request("/v1/pair", valid, context=ssl.create_default_context())
        status, result = self.request("/v1/pair", valid)
        self.assertEqual(200, status)
        token = result["token"]
        self.assertEqual(403, self.request("/v1/pair", valid)[0])
        _, state = self.request("/v1/state", token=token)
        self.assertEqual(["title", "artists"], list(state["current"]["track"]))
        self.assertEqual("First", state["current"]["track"]["title"])
        self.assertEqual("Second", state["upcoming"][0]["title"])
        for command, expected in (("pause", "paused"), ("play", "playing"), ("next", "playing")):
            self.assertEqual(200, self.request("/v1/command", {"name": command}, token)[0])
            self.assertEqual(expected, self.current["state"])
        self.current["state"] = "paused"
        _, state = self.request("/v1/state", token=token)
        self.assertEqual("paused", state["current"]["state"])
        self.assertEqual("Second", state["current"]["track"]["title"])
        self.assertEqual([], state["upcoming"])
        for name in ("add", "play-next"):
            query = {"name": name, "query": "--title & artist", "local": True}
            self.assertEqual(200, self.request("/v1/command", query, token)[0])
            self.assertEqual([name, "--search=--title & artist", "--local"], self.arguments[-1])
        self.assertEqual(400, self.request("/v1/command", {"name": "seek"}, token)[0])
        self.assertEqual(400, self.request("/v1/command", {"name": "add", "query": True}, token)[0])

    def test_queue_selection_uses_occurrences_even_for_duplicate_tracks(self):
        _, result = self.request("/v1/pair", {"code": self.server.pair_code})
        token = result["token"]
        for section, uid in (("previous", "row-1"), ("upcoming", "row-3")):
            self.queue[section] = [{"uid": uid, "track": self.track}]
            _, state = self.request("/v1/state", token=token)
            self.assertEqual(uid, state[section][0]["uid"])
            command = {"name": "select", "uid": uid}
            self.assertEqual(200, self.request("/v1/command", command, token)[0])
            self.assertEqual(["queue", "select", "--", uid], self.arguments[-1])
        self.assertEqual(400, self.request("/v1/command", {"name": "select"}, token)[0])
        self.assertEqual(200, self.request("/v1/command", {"name": "previous"}, token)[0])
        self.assertEqual(["prev"], self.arguments[-1])

    def test_seek_is_bound_to_current_row_and_uses_seconds(self):
        self.queue["current"]["uid"] = "row-2"
        self.track["duration"] = 123
        self.current.update(position=11, state="paused")
        remote = self.server.sonora
        current = remote.state()["current"]
        self.assertEqual(("row-2", 11, 123), (current["uid"], current["position"], current["duration"]))
        for seconds in (0, 65, 123):
            remote.command({"name": "seek", "uid": current["uid"], "position": seconds})
            self.assertEqual(["queue", "seek", "--", "row-2", str(seconds)], self.arguments[-1])
        _, result = self.request("/v1/pair", {"code": self.server.pair_code})
        for invalid in (True, -1, 2.5, "3", None, 2**31):
            body = {"name": "seek", "uid": "row-2", "position": invalid}
            self.assertEqual(400, self.request("/v1/command", body, result["token"])[0])

    def test_expired_code_cannot_pair(self):
        self.server.pair_deadline = time.monotonic() - 1
        self.assertEqual(403, self.request("/v1/pair", {"code": self.server.pair_code})[0])


if __name__ == "__main__":
    unittest.main()
