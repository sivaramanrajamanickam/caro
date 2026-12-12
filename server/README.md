# CARO server kit (optional backup / own server)

CARO works without this kit. It uses free public servers by default. This kit lets you run
**your own routing (OSRM) and place search (Photon)** for Malaysia, Singapore and Brunei on a Windows PC
(or a Linux / Oracle Cloud server).

**How reliability works:** CARO tries servers in this order and switches automatically when one doesn't answer:
1. main server (free public OSRM / Photon by default), 2. **your PC (backup)**, 3. FOSSGIS OSRM (OpenStreetMap Germany).
A server that fails rests for 2 minutes, then CARO tries it first again.

## What you need
- Windows 10/11, **16 GB RAM** (8 GB works but building is slow), **30 GB free disk** (SSD best)
- [Docker Desktop](https://www.docker.com/products/docker-desktop/) (free), running
- [Tailscale](https://tailscale.com/download) (free), only if your phone must reach the PC outside your home Wi-Fi
- The PC stays on. Set *Windows Settings > System > Power > Sleep* to **Never** when plugged in.

## Steps (Windows)
1. Download this repository (green **Code > Download ZIP** on GitHub) and unzip it, e.g. to `C:\caro`.
2. Start Docker Desktop and wait until it says *running*.
3. Open `C:\caro\server` and double-click **`setup.bat`**.
   - It downloads the map (~250 MB), builds routing (15-30 min) and search (can take 1 hour+), starts everything,
     and schedules an **automatic map update every Sunday 3:00 AM**.
   - Check it: open <http://localhost:8080/health> in a browser and you should see *CARO server OK*.
4. Double-click **`remote-access.bat`** (after installing Tailscale and signing in). It prints an address like
   `https://my-pc.tail1234.ts.net`.
5. In CARO, go to **Settings > Servers**:
   - Backup routing server: `https://my-pc.tail1234.ts.net/osrm`
   - Backup place search: `https://my-pc.tail1234.ts.net/photon`
   - Leave the main servers as they are.
   - Tap **Save servers**. Settings shows which server is in use.
   (At home on the same Wi-Fi only, you can use `http://<PC's IP>:8080/osrm` instead.)

## Daily use
| File | What it does |
|---|---|
| `start.bat` | starts the server (Docker Desktop also restarts it automatically after reboot) |
| `stop.bat` | stops it. The app falls back to the public servers |
| `update.bat` | fetches the newest map and rebuilds now. The old data keeps serving until it's done. A failed update changes nothing |
| `update-log.txt` | one line per update: OK or FAILED |

Tip: in Docker Desktop settings, tick **Start Docker Desktop when you sign in**, so the server comes back after a restart.

## Linux / Oracle Cloud
Install Docker, then run `./update.sh` once in this folder. Add the cron line shown at the top of `update.sh`
for weekly updates. Open port 8080 or use Tailscale Funnel / a Caddy domain.

## What's inside
- `docker-compose.yml`: OSRM, Photon and a small proxy (Caddy) on port 8080 (`/osrm`, `/photon`, `/health`)
- `builder/`: downloads the newest Photon program + the weekly GraphHopper search dump, keeps only MY/SG/BN
- Map data © OpenStreetMap contributors (ODbL), via Geofabrik and GraphHopper.
