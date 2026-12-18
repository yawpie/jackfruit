# Sonora CLI bridge

Optional standalone LAN bridge for Jackfruit when you want to pair from the terminal instead of
Sonora's built-in **Settings → Playback → Jackfruit** pairing UI.

Use Python 3.10 or newer and a Sonora build with `current --json`, `queue --json`,
`queue select` and `queue seek`.
Open Sonora under the same user account as the bridge.

```powershell
python -m venv .venv
.venv\Scripts\python -m pip install -r bridge/requirements.txt
.venv\Scripts\python bridge/server.py --sonora 'F:\Sonora\sonora.exe'
```

The bridge prints a QR with a five-minute, single-use code. Scan it from Jackfruit with the
phone on the same network. The QR includes a fingerprint for the bridge's temporary TLS certificate.
Stop the bridge with Ctrl+C to revoke access. If the bridge restarts, remove the old pairing and scan
the new QR. Keep the terminal open, and keep the QR private while it is valid.

If automatic interface selection picks the wrong address, specify the PC's LAN IPv4 address with
`--ip`. The default port is TCP 8765. If the OS firewall prompts, allow traffic on the private
network. Keep the port local to that network.

The bridge forwards playback, queue selection and seek commands to Sonora. For add and
play-next, Sonora chooses the best song match from the active provider or the desktop's local library.
The status endpoint reads current playback and the queue from Sonora on each request.

Run the bridge tests from the repository root:

```powershell
.venv\Scripts\python -m unittest discover -s bridge -v
```
