#!/usr/bin/env bash
# Downloads the latest Photon release + the GraphHopper weekly Photon dump and imports only
# Malaysia, Singapore and Brunei into /data/photon/new. The update script swaps it in afterwards.
set -euo pipefail
OUT=/data/photon
mkdir -p "$OUT"
rm -rf "$OUT/new"

echo "== Finding the latest Photon release"
JAR_URL=$(curl -fsSL https://api.github.com/repos/komoot/photon/releases/latest \
  | jq -r '.assets[] | select(.name | test("^photon-[0-9.]+\\.jar$")) | .browser_download_url' | head -1)
[ -n "$JAR_URL" ] || { echo "Could not find the Photon jar on GitHub"; exit 1; }
VERSION=$(basename "$JAR_URL" | sed -E 's/photon-([0-9]+\.[0-9]+).*/\1/')
echo "   $JAR_URL (dump series $VERSION)"
curl -fsSL -o "$OUT/photon.jar.new" "$JAR_URL"

echo "== Finding the newest Photon dump that covers Malaysia"
BASE=https://download1.graphhopper.com/public
DUMP=""
for dir in asia/malaysia-singapore-brunei asia/malaysia asia ""; do
  idx="$BASE/${dir:+$dir/}"
  name=$(curl -fsSL "$idx" 2>/dev/null | grep -oE "photon-dump-[A-Za-z0-9_-]*${VERSION}[A-Za-z0-9._-]*latest\.jsonl\.zst" | head -1 || true)
  if [ -n "$name" ]; then DUMP="$idx$name"; break; fi
done
[ -n "$DUMP" ] || { echo "No Photon dump found for version $VERSION at $BASE"; exit 1; }
echo "   $DUMP"

echo "== Importing (only my, sg, bn). This can take a while for big dumps."
mkdir -p "$OUT/new"
curl -fsSL "$DUMP" | zstd -d --stdout \
  | java -Xmx6g -jar "$OUT/photon.jar.new" import -import-file - -data-dir "$OUT/new" \
      -country-codes my,sg,bn -languages en,ms,zh
mv -f "$OUT/photon.jar.new" "$OUT/photon.jar.next"
echo "== Photon index ready"
