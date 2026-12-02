# CM5 companion

One small Python process per Raspberry Pi CM5, next to an unmodified Frigate.
Frigate still owns detection (Hailo-8L), recording, and go2rtc. This process:

- announces `_frigate-node._tcp` so the Android app can find the Pi
- copies files from Frigate's recordings directory to a second path
- runs `ffprobe` and a short ONVIF probe for customer cameras
- stores the camera config the phone proposes (it does not rewrite Frigate by itself)

```bash
python3 -m frigate_node_companion \
  --recordings /media/frigate/recordings \
  --mirror /mnt/nas/frigate \
  --name yard-cm5 \
  --port 8787
```

`GET /health` and `GET /api/mirror/status` are what the phone polls.
`POST /api/cameras/plan` builds a Frigate snippet. `POST /api/cameras/proposals` stores it.
Merge that snippet into Frigate's `config.yml`, or send it to Frigate's `PUT /api/config/set`, then restart Frigate.

Tests: `python3 -m unittest discover -s tests -t .` from this directory.
