# Maple Desktop bridge

Use Python 3.10 or newer and a Maple Desktop build with `current --json` and `queue --json`.
Open Maple Desktop under the same user account as the bridge.

```powershell
python -m venv .venv
.venv\Scripts\python -m pip install -r bridge/requirements.txt
.venv\Scripts\python bridge/server.py --maple 'F:\Maple\maple.exe'
```

The bridge prints a QR with a five-minute, single-use code. Scan it from Maple Connect with the
phone on the same network. The QR includes a fingerprint for the bridge's temporary TLS certificate.
Stop the bridge with Ctrl+C to revoke access. If the bridge restarts, remove the old pairing and scan
the new QR. Keep the terminal open, and keep the QR private while it is valid.

If automatic interface selection picks the wrong address, specify the PC's LAN IPv4 address with
`--ip`. The default port is TCP 8765. If the OS firewall prompts, allow traffic on the private
network. Keep the port local to that network.

The bridge forwards explicit play, pause, next, add, and play-next commands to Maple. For add and
play-next, Maple chooses the best song match from the active provider or the desktop's local library.
The status endpoint reads current playback and the queue from the desktop on each request.

Run the bridge tests from the repository root:

```powershell
.venv\Scripts\python -m unittest discover -s bridge -v
```
