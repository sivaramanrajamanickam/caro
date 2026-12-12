#!/usr/bin/env bash
# Linux / Oracle Cloud version of update.bat. Cron example (Sunday 3 AM):
#   0 3 * * 0 cd /path/to/caro/server && ./update.sh >> update-log.txt 2>&1
set -euo pipefail
cd "$(dirname "$0")"
OSRM=ghcr.io/project-osrm/osrm-backend:v6.0.0
trap 'echo "*** Update FAILED, previous data still in use"; docker compose up -d >/dev/null 2>&1 || true' ERR
rm -rf data/osrm/new && mkdir -p data/osrm/new data/photon
curl -fL --retry 3 -o data/osrm/new/map.osm.pbf https://download.geofabrik.de/asia/malaysia-singapore-brunei-latest.osm.pbf
docker run --rm -v "$PWD/data/osrm:/data" $OSRM osrm-extract -p /opt/car.lua /data/new/map.osm.pbf
docker run --rm -v "$PWD/data/osrm:/data" $OSRM osrm-partition /data/new/map.osrm
docker run --rm -v "$PWD/data/osrm:/data" $OSRM osrm-customize /data/new/map.osrm
rm -f data/osrm/new/map.osm.pbf
docker compose --profile tools build builder
docker compose --profile tools run --rm builder
docker compose stop osrm photon || true
for s in osrm photon; do rm -rf data/$s/old; [ -d data/$s/current ] && mv data/$s/current data/$s/old; mv data/$s/new data/$s/current; done
[ -f data/photon/photon.jar.next ] && mv -f data/photon/photon.jar.next data/photon/photon.jar
docker compose up -d
rm -rf data/osrm/old data/photon/old
echo "$(date) update OK"
