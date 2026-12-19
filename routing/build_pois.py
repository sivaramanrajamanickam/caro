"""Places for CARO's "Nearby" button: petrol stations, EV chargers, big food / coffee / convenience brands, mosques and
surau, and highway rest areas (R&R) in Peninsular Malaysia, from OpenStreetMap.

Output: gzip'd TSV, one place per line:  category <TAB> brand id <TAB> name <TAB> lat <TAB> lon
(brand id is empty for unbranded places; the app has the brand names and colours). About 1 MB, ~0.4 MB zipped.
"""
from __future__ import annotations

import gzip
import re
import sys

SOUTH, WEST, NORTH, EAST = 1.15, 99.55, 6.75, 104.65

# category -> brand id -> aliases (lower case, letters and digits only). Longer aliases are tried first.
BRANDS = {
    "fuel": {
        "petronas": ["petronas"], "shell": ["shell"], "petron": ["petron"], "caltex": ["caltex"],
        "bhp": ["bhpetrol", "bhp"], "five": ["fivepetroleum"], "buraq": ["buraqoil"],
    },
    "food": {
        "mcd": ["mcdonalds", "mcdonald"], "kfc": ["kfc", "kentuckyfriedchicken"], "subway": ["subway"],
        "bk": ["burgerking"], "pizzahut": ["pizzahut"], "dominos": ["dominos"], "texas": ["texaschicken"],
        "aw": ["aw", "awrestaurant"], "marrybrown": ["marrybrown"], "secretrecipe": ["secretrecipe"],
        "nandos": ["nandos"], "sushiking": ["sushiking"], "sukiya": ["sukiya"], "wingstop": ["wingstop"],
        "4fingers": ["4fingers"], "kenny": ["kennyrogers"], "papparich": ["papparich"],
    },
    "coffee": {
        "zus": ["zuscoffee", "zus"], "starbucks": ["starbucks"], "tealive": ["tealive"], "gigi": ["gigicoffee"],
        "bask": ["baskbear"], "kenangan": ["kopikenangan", "kenangan"], "coffeebean": ["coffeebean"],
        "oldtown": ["oldtownwhitecoffee", "oldtown"], "chagee": ["chagee"], "mixue": ["mixue"],
        "richiamo": ["richiamo"], "luckin": ["luckin"], "timhortons": ["timhortons"], "chatime": ["chatime"],
    },
    "mart": {
        "familymart": ["familymart"], "7eleven": ["7eleven", "seveneleven"], "kkmart": ["kkmart", "kksupermart"],
        "99speedmart": ["99speedmart", "speedmart"], "mynews": ["mynews"], "cheers": ["cheers"],
        "mesra": ["kedaimesra", "mesra"],
    },
}
# Food, coffee and mart places are kept only when they are one of these brands (otherwise the file would be huge).
BRANDED_ONLY = {"food", "coffee", "mart"}


def norm(s: str) -> str:
    return re.sub(r"[^a-z0-9]", "", s.lower().replace("&", ""))


ALIASES = {cat: sorted(((a, b) for b, al in brands.items() for a in al), key=lambda x: -len(x[0])) for cat, brands in BRANDS.items()}


def brand_of(cat: str, tags) -> str:
    texts = [norm(tags.get(k, "")) for k in ("brand", "brand:en", "name", "name:en", "operator")]
    for alias, b in ALIASES.get(cat, []):
        for t in texts:
            if not t:
                continue
            # Short aliases ("aw", "bhp", "zus") must match the whole word, long ones may be inside a name.
            if (len(alias) <= 3 and t == alias) or (len(alias) > 3 and alias in t):
                return b
    return ""


def category_of(tags) -> str | None:
    a = tags.get("amenity"); hw = tags.get("highway"); shop = tags.get("shop")
    if a == "fuel":
        return "fuel"
    if a == "charging_station":
        return "ev"
    if a == "place_of_worship" and tags.get("religion") == "muslim":
        return "mosque"
    if hw in ("services", "rest_area"):
        return "rest"
    if a == "cafe" or (a in ("fast_food", "restaurant") and tags.get("cuisine", "") in ("coffee_shop", "bubble_tea", "tea", "coffee")):
        return "coffee"
    if a in ("fast_food", "restaurant", "food_court"):
        return "food"
    if shop in ("convenience", "supermarket"):
        return "mart"
    return None


def main(pbf: str, out: str) -> None:
    import osmium

    rows = []
    seen = set()

    def add(tags, lat, lon):
        if not (SOUTH <= lat <= NORTH and WEST <= lon <= EAST):
            return
        cat = category_of(tags)
        if cat is None:
            return
        brand = brand_of(cat, tags)
        # Some cafes are tagged fast_food and the other way round: try the other list before giving up.
        if not brand and cat in ("food", "coffee"):
            other = "coffee" if cat == "food" else "food"
            b2 = brand_of(other, tags)
            if b2:
                cat, brand = other, b2
        if cat in BRANDED_ONLY and not brand:
            return
        name = (tags.get("name") or tags.get("brand") or "").replace("\t", " ").replace("\n", " ").strip()
        if cat == "mosque" and not name:
            name = "Surau"
        key = (cat, brand, round(lat, 4), round(lon, 4))
        if key in seen:
            return
        seen.add(key)
        rows.append(f"{cat}\t{brand}\t{name[:80]}\t{lat:.5f}\t{lon:.5f}")

    class H(osmium.SimpleHandler):
        def node(self, n):
            if n.tags and n.location.valid():
                add(n.tags, n.location.lat, n.location.lon)

        def way(self, w):
            if not w.tags or category_of(w.tags) is None:
                return
            pts = [(nd.location.lat, nd.location.lon) for nd in w.nodes if nd.location.valid()]
            if pts:
                add(w.tags, sum(p[0] for p in pts) / len(pts), sum(p[1] for p in pts) / len(pts))

    H().apply_file(pbf, locations=True)
    rows.sort()
    with gzip.open(out, "wt", encoding="utf-8", compresslevel=9) as f:
        f.write("\n".join(rows) + "\n")
    counts = {}
    for r in rows:
        c = r.split("\t", 1)[0]; counts[c] = counts.get(c, 0) + 1
    print(f"{len(rows)} places: {counts}")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
