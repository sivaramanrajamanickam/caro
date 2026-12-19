"""Places for CARO's "Nearby" button: petrol stations, EV chargers, big food / coffee / convenience brands, mosques and
surau, and highway rest areas (R&R) in Peninsular Malaysia, from OpenStreetMap.

Output: gzip'd TSV, one place per line:  category <TAB> brand id <TAB> name <TAB> lat <TAB> lon <TAB> brand name
(brand id is empty for unbranded places; the app has colours for the known brands).

Food, coffee and shops are kept only for chains, so the file stays small (a few hundred KB):
  1. the hand-picked big brands below, and
  2. chains found in the data itself: any brand with 10+ outlets in the Peninsula, plus the 3 biggest chains (4+ outlets)
     in each ~55 km square, so strong local chains (e.g. a Kelantan or Penang favourite) show up in their area too.
Generic names ("Restoran", "Kedai Makan", "Food Court"...) never count as chains.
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
        "pelita": ["nasikandarpelita", "pelitanasikandar", "restoranpelita"], "kayu": ["nasikandarkayu", "restorankayu"],
        "alimaju": ["alimaju"], "syedbistro": ["syedbistro"], "chickenrice": ["thechickenriceshop", "chickenriceshop"],
        "shihlin": ["shihlin"], "sushimentai": ["sushimentai"], "dome": ["domecafe"], "sugarbun": ["sugarbun"],
        "kyochon": ["kyochon"], "yoshinoya": ["yoshinoya"], "absolutethai": ["absolutethai"], "manhattanfish": ["manhattanfishmarket"],
        "pakli": ["pakli"], "hameed": ["hameedpatasha"], "nzcurry": ["nzcurryhouse"],
        "dunkin": ["dunkin"], "bigapple": ["bigappledonuts"], "auntieannes": ["auntieannes"], "baskinrobbins": ["baskinrobbins"],
        "llaollao": ["llaollao"], "sushizanmai": ["sushizanmai"], "genki": ["genkisushi"], "fullerton": ["fullertonfoodcourt"],
    },
    "coffee": {
        "zus": ["zuscoffee", "zus"], "starbucks": ["starbucks"], "tealive": ["tealive"], "gigi": ["gigicoffee"],
        "bask": ["baskbear"], "kenangan": ["kopikenangan", "kenangan"], "coffeebean": ["coffeebean"],
        "oldtown": ["oldtownwhitecoffee", "oldtown"], "chagee": ["chagee"], "mixue": ["mixue"],
        "richiamo": ["richiamo"], "luckin": ["luckin"], "timhortons": ["timhortons"], "chatime": ["chatime"],
        "hwc": ["hwccoffee"], "alley": ["thealley"], "koi": ["koithe", "koicafe"], "daboba": ["daboba"],
        "inside": ["insidescoop"], "secretrecipecafe": ["secretrecipecafe"], "family": ["familycoffee"],
    },
    "mart": {
        "familymart": ["familymart"], "7eleven": ["7eleven", "seveneleven"], "kkmart": ["kkmart", "kksupermart"],
        "99speedmart": ["99speedmart", "speedmart"], "mynews": ["mynews"], "cheers": ["cheers"],
        "mesra": ["kedaimesra", "mesra"], "mydin": ["mydin"], "lotuss": ["lotuss", "lotus", "tescolotus"],
        "jayagrocer": ["jayagrocer"], "aeon": ["aeonbig", "aeonmaxvalu", "aeon"], "giant": ["giant"],
        "econsave": ["econsave"], "nsk": ["nsk"], "village": ["villagegrocer"], "cold": ["coldstorage"],
        "dailyfresh": ["dailyfresh"],
    },
}
# Food, coffee and mart places are kept only when they are one of these brands (otherwise the file would be huge).
BRANDED_ONLY = {"food", "coffee", "mart"}
AUTO_NATIONAL = 10       # outlets in the Peninsula for an unknown name to count as a chain
AUTO_LOCAL = 4           # outlets in one ~55 km square for the local top 3
LOCAL_TOP = 3
CELL_DEG = 0.5


def norm(s: str) -> str:
    return re.sub(r"[^a-z0-9]", "", s.lower().replace("&", ""))


GENERIC = {norm(x) for x in [
    "restoran", "restaurant", "kedai makan", "warung", "cafe", "kafe", "mamak", "food court", "medan selera", "kopitiam",
    "gerai", "kantin", "canteen", "nasi lemak", "roti canai", "kedai kopi", "coffee shop", "kedai runcit", "mini market",
    "minimarket", "pasar mini", "supermarket", "kedai", "grocery", "convenience store", "foodcourt", "stall", "food",
    "bakery", "dapur", "tomyam", "tom yam", "burger", "burger stall", "ayam penyet", "nasi kandar", "char kuey teow",
    "kopi", "teh", "dim sum", "seafood", "steamboat", "bbq", "noodle", "mee", "rojak", "cendol", "satay", "pizza",
    "dewan makan", "dining hall", "cafeteria", "kafeteria", "the store", "mart", "kedai serbaneka", "pasaraya",
]}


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


def clean(s: str) -> str:
    return s.replace("\t", " ").replace("\n", " ").strip()[:80]


def main(pbf: str, out: str) -> None:
    import osmium

    rows = []
    seen = set()
    pending = []   # (cat, key, display, name, lat, lon): food/coffee/mart places of no known brand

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
            raw = tags.get("brand") or tags.get("name") or ""
            key = norm(raw)
            if len(key) >= 3 and key not in GENERIC:
                pending.append((cat, key, raw.strip(), (tags.get("name") or raw).strip(), lat, lon))
            return
        name = (tags.get("name") or tags.get("brand") or "").strip()
        if cat == "mosque" and not name:
            name = "Surau"
        key = (cat, brand, round(lat, 4), round(lon, 4))
        if key in seen:
            return
        seen.add(key)
        rows.append(f"{cat}\t{brand}\t{clean(name)}\t{lat:.5f}\t{lon:.5f}\t")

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

    # Chains found in the data: national ones, and the biggest few in each area.
    # Outlets are counted once per ~1 km spot, so one place mapped many times is not a "chain".
    spots: dict[str, set] = {}
    for cat, key, _, _, lat, lon in pending:
        spots.setdefault(key, set()).add((round(lat, 2), round(lon, 2)))
    total = {k: len(v) for k, v in spots.items()}
    by_cell: dict[tuple[int, int], dict[str, int]] = {}
    for key, ss in spots.items():
        for la, lo in ss:
            cell = by_cell.setdefault((int(la // CELL_DEG), int(lo // CELL_DEG)), {})
            cell[key] = cell.get(key, 0) + 1
    chains = {k for k, n in total.items() if n >= AUTO_NATIONAL}
    for cell in by_cell.values():
        chains |= {k for k, n in sorted(cell.items(), key=lambda kv: -kv[1])[:LOCAL_TOP] if n >= AUTO_LOCAL}
    display: dict[str, dict[str, int]] = {}
    for cat, key, raw, *_ in pending:
        if key in chains:
            d = display.setdefault(key, {}); d[raw] = d.get(raw, 0) + 1
    for cat, key, raw, name, lat, lon in pending:
        if key not in chains:
            continue
        shown = max(display[key].items(), key=lambda kv: kv[1])[0]
        k2 = (cat, key, round(lat, 4), round(lon, 4))
        if k2 in seen:
            continue
        seen.add(k2)
        rows.append(f"{cat}\t{'x' + key[:24]}\t{clean(name)}\t{lat:.5f}\t{lon:.5f}\t{clean(shown)}")
    print(f"{len(chains)} chains found in the data: " + ", ".join(sorted(
        (max(display[k].items(), key=lambda kv: kv[1])[0] for k in chains), key=lambda x: -total[norm(x)] if norm(x) in total else 0)[:60]))
    rows.sort()
    with gzip.open(out, "wt", encoding="utf-8", compresslevel=9) as f:
        f.write("\n".join(rows) + "\n")
    counts = {}
    for r in rows:
        c = r.split("\t", 1)[0]; counts[c] = counts.get(c, 0) + 1
    print(f"{len(rows)} places: {counts}")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
