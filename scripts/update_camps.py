#!/usr/bin/env python3
"""Build data/camps.json: drive-in dispersed camping areas in the contiguous U.S.

The trip planner needs one overnight spot per night that you can drive to and camp at for free
outside a developed campground. Sources, all open and key-less:

1. U.S. Forest Service recreation opportunities (public domain, EDW ArcGIS service): every rec
   area with the "Dispersed Camping" activity. Tier 1 (official).
2. U.S. Forest Service Motor Vehicle Use Map roads that allow dispersed camping alongside them,
   sampled to one point per road. Tier 1 (official).
3. OpenStreetMap (ODbL) via Overpass: tourism=camp_site / camp_pitch features that are
   explicitly dispersed / informal (tier 2) or free and primitive (tier 3). Hike-in, boat-in,
   backcountry, private, group-only and paid sites are dropped.

Output (stable, sorted, so diffs are meaningful):
  data/camps.json       {version, generated, source, count, camps:[...]}
  data/camps-meta.json  {version, generated, source, count}

Each camp: {id, name, lat, lng, tier, src, area, url, season, note}. Standard library only.
`--probe` prints the schema of every remote layer instead (used to keep field names honest).
"""
from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import math
import os
import re
import sys
import time
import urllib.parse
import urllib.request

UA = "pf-map-data-updater/1.0 (+https://github.com/adam-256/pf-map)"

FS_REC = "https://apps.fs.usda.gov/arcx/rest/services/EDW/EDW_RecreationOpportunities_01/MapServer"
FS_MVUM = "https://apps.fs.usda.gov/arcx/rest/services/EDW/EDW_MVUM_01/MapServer"
BLM_REC = "https://gis.blm.gov/arcgis/rest/services/recreation"

OVERPASS_MIRRORS = [
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
    "https://overpass.private.coffee/api/interpreter",
]
OVERPASS_QUERY = """[out:json][timeout:240];
(
  nwr["tourism"="camp_site"]({bbox});
  nwr["tourism"="camp_pitch"]["name"~"dispers|primitive|informal",i]({bbox});
  nwr["tourism"="camp_pitch"]["informal"="yes"]({bbox});
);
out center tags;"""


def us_tiles(lat_step: float = 6.5, lng_step: float = 7.5) -> list[str]:
    """South,west,north,east boxes covering the contiguous U.S. (small enough for public Overpass)."""
    tiles = []
    lat = LAT_RANGE[0]
    while lat < LAT_RANGE[1]:
        lng = LNG_RANGE[0]
        while lng < LNG_RANGE[1]:
            tiles.append(f"{lat:.2f},{lng:.2f},{min(lat + lat_step, LAT_RANGE[1]):.2f},{min(lng + lng_step, LNG_RANGE[1]):.2f}")
            lng += lng_step
        lat += lat_step
    return tiles

# Contiguous U.S. (the planner is a road-trip tool).
LAT_RANGE = (24.0, 49.6)
LNG_RANGE = (-125.0, -66.5)
MIN_CAMPS = 1000
# Bump when the filters change on purpose: the shrink guard only compares runs of the same pipeline.
PIPELINE = 6

# ---------------------------------------------------------------------------- helpers


def fetch(url: str, data: bytes | None = None, timeout: int = 180, retries: int = 3) -> bytes:
    last: Exception | None = None
    for i in range(retries):
        try:
            req = urllib.request.Request(url, data=data, headers={"User-Agent": UA})
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return r.read()
        except Exception as e:  # noqa: BLE001
            last = e
            time.sleep(3 * (i + 1))
    raise last  # type: ignore[misc]


def fetch_json(url: str, params: dict | None = None, timeout: int = 180) -> dict:
    if params:
        url = f"{url}?{urllib.parse.urlencode(params)}"
    return json.loads(fetch(url, timeout=timeout))


def clean(s) -> str:
    if s is None:
        return ""
    return re.sub(r"\s+", " ", str(s)).strip()


def title(s: str) -> str:
    """'FR 123 DISPERSED CAMPING' -> 'FR 123 Dispersed Camping' (keeps short all-caps tokens)."""
    s = clean(s)
    if s and s.upper() == s and any(c.isalpha() for c in s):
        return " ".join(w if (len(w) <= 3 and any(ch.isdigit() for ch in w)) or w in ("FR", "FS", "NF", "BLM", "OHV", "CR", "SR", "US")
                        else w.capitalize() for w in s.split(" "))
    return s


def in_bounds(lat: float, lng: float) -> bool:
    return LAT_RANGE[0] <= lat <= LAT_RANGE[1] and LNG_RANGE[0] <= lng <= LNG_RANGE[1]


def dist_m(lat1: float, lng1: float, lat2: float, lng2: float) -> float:
    k = 111_320.0
    dx = (lng2 - lng1) * k * math.cos(math.radians((lat1 + lat2) / 2))
    dy = (lat2 - lat1) * k
    return math.hypot(dx, dy)


def make_camp(cid: str, name: str, lat: float, lng: float, tier: int, src: str, area: str = "",
              url: str = "", season: str = "", note: str = "") -> dict | None:
    if not in_bounds(lat, lng):
        return None
    return {
        "id": cid,
        "name": clean(name)[:90] or "Dispersed camping",
        "lat": round(lat, 5),
        "lng": round(lng, 5),
        "tier": tier,
        "src": src,
        "area": clean(area)[:80],
        "url": clean(url),
        "season": clean(season)[:40],
        "note": clean(note)[:160],
        "land": "",
        "road": -1,
        # What the planner's filters need, "" where the source doesn't say:
        "fee": "",      # free | paid
        "vehicle": "",  # yes | no  (legal to sleep in a motor vehicle at the site)
        "access": "",   # drive | walk  (a car reaches the site itself)
    }


def set_facts(c: dict, fee: str = "", vehicle: str = "", access: str = "") -> dict:
    c["fee"], c["vehicle"], c["access"] = fee, vehicle, access
    return c


# ---------------------------------------------------------------------------- ArcGIS


def arcgis_layers(service: str) -> list[dict]:
    info = fetch_json(service, {"f": "json"})
    return info.get("layers") or []


def arcgis_fields(layer_url: str) -> tuple[list[str], dict]:
    info = fetch_json(layer_url, {"f": "json"})
    return [f["name"] for f in (info.get("fields") or [])], info


def arcgis_query_all(layer_url: str, where: str, out_fields: str = "*", geometry: bool = True,
                     batch: int = 500, extra: dict | None = None) -> list[dict]:
    """All features matching `where`, fetched in object-id batches (works without pagination support)."""
    ids = fetch_json(f"{layer_url}/query", {"where": where, "returnIdsOnly": "true", "f": "json"}).get("objectIds") or []
    ids.sort()
    feats: list[dict] = []
    for i in range(0, len(ids), batch):
        chunk = ids[i:i + batch]
        params = {
            "objectIds": ",".join(map(str, chunk)),
            "outFields": out_fields,
            "returnGeometry": "true" if geometry else "false",
            "outSR": "4326",
            "f": "json",
            **(extra or {}),
        }
        body = urllib.parse.urlencode(params).encode()
        data = json.loads(fetch(f"{layer_url}/query", data=body, timeout=240))
        feats += data.get("features", [])
    return feats


def pick(attrs: dict, *names: str) -> str:
    """First non-empty attribute among `names` (case-insensitive)."""
    lower = {k.lower(): v for k, v in attrs.items()}
    for n in names:
        v = lower.get(n.lower())
        if v not in (None, "", " ", "Null", "NULL"):
            return clean(v)
    return ""


def point_of(feature: dict, attrs: dict) -> tuple[float, float] | None:
    g = feature.get("geometry") or {}
    if "x" in g and "y" in g and g["x"] is not None:
        return float(g["y"]), float(g["x"])
    lat = pick(attrs, "LATITUDE", "LAT")
    lng = pick(attrs, "LONGITUDE", "LONG", "LON", "LNG")
    try:
        return float(lat), float(lng)
    except ValueError:
        return None


def path_point(feature: dict) -> tuple[float, float] | None:
    """A representative point of a polyline: the vertex halfway along its longest path."""
    paths = (feature.get("geometry") or {}).get("paths") or []
    if not paths:
        return None
    path = max(paths, key=len)
    if not path:
        return None
    x, y = path[len(path) // 2][:2]
    return float(y), float(x)


MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"]


def norm_day(s: str) -> str:
    """'05/01', '5/1/2024', '15 April', 'April 15' -> 'May 1' / 'Apr 15'; '' if unparseable."""
    s = clean(s).lstrip("*").strip()
    m = re.match(r"^(\d{1,2})/(\d{1,2})(?:/\d{2,4})?\b", s)
    if m:
        mo, d = int(m.group(1)), int(m.group(2))
    else:
        m = re.match(r"^(\d{1,2})\s+([A-Za-z]{3,})", s) or re.match(r"^([A-Za-z]{3,})\.?\s+(\d{1,2})\b", s)
        if not m:
            return ""
        a, b = m.group(1), m.group(2)
        day, name = (a, b) if a.isdigit() else (b, a)
        mo = next((i + 1 for i, n in enumerate(MONTHS) if name.lower().startswith(n.lower())), 0)
        d = int(day)
    if not (1 <= mo <= 12 and 1 <= d <= 31):
        return ""
    return f"{MONTHS[mo - 1]} {d}"


def season_text(attrs: dict) -> str:
    """Normalised 'May 1 – Oct 15', 'Year-round', or ''."""
    raw_end = pick(attrs, "OPEN_SEASON_END", "SEASONEND", "OPENSEASONEND")
    if "reduced service" in raw_end.lower():
        return "Year-round"
    a = norm_day(pick(attrs, "OPEN_SEASON_START", "SEASONSTART", "OPENSEASONSTART"))
    b = norm_day(raw_end)
    if a and b:
        if (a, b) in (("Jan 1", "Dec 31"),):
            return "Year-round"
        return f"{a} – {b}"
    return ""


def strip_html(s: str) -> str:
    return clean(re.sub(r"<[^>]+>", " ", s or "").replace("&nbsp;", " ").replace("&amp;", "&"))


def from_usfs_recreation() -> list[dict]:
    """USFS rec areas whose marker activity is dispersed camping."""
    camps: list[dict] = []
    for layer in arcgis_layers(FS_REC):
        url = f"{FS_REC}/{layer['id']}"
        fields, _ = arcgis_fields(url)
        upper = {f.upper(): f for f in fields}
        act = next((upper[f] for f in ("MARKERACTIVITY", "ACTIVITYNAME", "ACTIVITY") if f in upper), None)
        if not act:
            continue
        feats = arcgis_query_all(url, f"UPPER({act}) LIKE '%DISPERSED CAMP%'")
        print(f"USFS rec layer {layer['id']} ({layer.get('name')}): {len(feats)} dispersed-camping features", file=sys.stderr)
        for f in feats:
            a = f.get("attributes") or {}
            p = point_of(f, a)
            if not p:
                continue
            status = pick(a, "OPENSTATUS", "OPEN_STATUS").lower()
            if status and "closed" in status and "open" not in status:
                continue
            rid = pick(a, "RECAREAID", "RECAREA_ID", "OBJECTID")
            name = title(pick(a, "RECAREANAME", "RECAREA_NAME", "NAME"))
            area = title(pick(a, "FORESTNAME", "FOREST_NAME", "ADMINFORESTNAME"))
            desc = strip_html(pick(a, "MARKERACTIVITYDESCRIPTION", "ACTIVITYDESCRIPTION", "RECAREADESCRIPTION"))
            c = make_camp(f"fs-{rid}", name, p[0], p[1], 1, "usfs", area,
                          pick(a, "RECAREAURL", "URL"), season_text(a), desc)
            if c:
                paid = re.search(r"\$\s?\d|fee (is )?required|fees? (apply|charged)|per night", desc, re.I) and not re.search(r"no fee|free", desc, re.I)
                camps.append(set_facts(c, "paid" if paid else "free", "yes", ""))
        if feats:
            break  # the first layer with an activity field is the point layer
    return camps


BLM_GTLF = "https://gis.blm.gov/arcgis/rest/services/transportation/BLM_Natl_GTLF_Public_Display/MapServer"
ROUTE_SPACING_KM = 3.0      # one candidate spot every ~3 km along a road
ROUTE_CELL_DEG = 0.1        # at most one spot per ~10 km cell per source
CLUB_REACH_MILES = 75.0     # spots farther than this from any Planet Fitness can't start a morning


def load_club_points(path: str = "data/clubs.json") -> list[tuple[float, float]]:
    try:
        with open(path) as fh:
            return [(c["lat"], c["lng"]) for c in json.load(fh).get("clubs", [])]
    except (OSError, ValueError):
        return []


class NearClubs:
    """Is a point within CLUB_REACH_MILES of any club? (1° buckets)."""

    def __init__(self, pts: list[tuple[float, float]]):
        self.grid: dict[tuple[int, int], list[tuple[float, float]]] = {}
        for lat, lng in pts:
            self.grid.setdefault((int(math.floor(lat)), int(math.floor(lng))), []).append((lat, lng))

    def __call__(self, lat: float, lng: float) -> bool:
        if not self.grid:
            return True
        cy, cx = int(math.floor(lat)), int(math.floor(lng))
        lim = CLUB_REACH_MILES * 1609.344
        return any(dist_m(lat, lng, a, b) < lim for dy in (-2, -1, 0, 1, 2) for dx in (-2, -1, 0, 1, 2)
                   for a, b in self.grid.get((cy + dy, cx + dx), []))


def route_spots(paths: list[list], near_club, spacing_km: float = ROUTE_SPACING_KM) -> list[tuple[float, float]]:
    """Points every spacing_km along polylines ([[x, y], ...] in lng/lat), starting 0.5 km in from the
    first vertex (usually where the road leaves pavement), kept only within reach of a club."""
    out = []
    for path in paths:
        if len(path) < 2:
            continue
        next_at = 500.0
        walked = 0.0
        for (x1, y1), (x2, y2) in zip(path, path[1:]):
            seg = dist_m(y1, x1, y2, x2)
            while seg > 0 and walked + seg >= next_at:
                f = (next_at - walked) / seg
                lat, lng = y1 + (y2 - y1) * f, x1 + (x2 - x1) * f
                if in_bounds(lat, lng) and near_club(lat, lng):
                    out.append((lat, lng))
                next_at += spacing_km * 1000
            walked += seg
    return out


def thin_cells(items: list[tuple[float, float, dict]], cell: float = ROUTE_CELL_DEG) -> list[tuple[float, float, dict]]:
    """Keep the first (best-ranked) item in each cell."""
    seen, out = set(), []
    for lat, lng, info in items:
        k = (int(math.floor(lat / cell)), int(math.floor(lng / cell)))
        if k not in seen:
            seen.add(k)
            out.append((lat, lng, info))
    return out


def from_blm_routes(clubs: list[tuple[float, float]]) -> list[dict]:
    """Spots along BLM roads the field offices' travel management plans designate for public motorized
    use, on routes that lie entirely on BLM land. BLM allows dispersed camping on most of its land for
    up to 14 days, typically within about 300 ft of a designated route unless posted otherwise."""
    near = NearClubs(clubs)
    good = ("2wd low", "4wd low", "primitive road - 4wd low clearance", "unknown", "")
    found: list[tuple[float, float, dict]] = []
    for layer, limited in ((0, False), (1, True)):
        where = ("PLAN_ACCESS_RSTRCT IN ('All','None') AND BLM_MILES > 0.3 AND BLM_MILES >= 0.9 * GIS_MILES "
                 "AND (PLAN_OHV_ROUTE_DSGNTN IN ('Open','Limited') OR PLAN_OHV_ROUTE_DSGNTN IS NULL)")
        feats = arcgis_query_all(f"{BLM_GTLF}/{layer}", where,
                                 out_fields="ROUTE_PRMRY_NM,OBSRVE_ROUTE_USE_CLASS,OBSRVE_SRFCE_TYPE,ADMIN_ST,OHV_ROUTE_DSGNTN_LIM,TMP_ID",
                                 extra={"maxAllowableOffset": "0.0005"})
        kept = 0
        for f in feats:
            a = f.get("attributes") or {}
            use = clean(a.get("OBSRVE_ROUTE_USE_CLASS")).lower()
            if use not in good:
                continue
            surface = clean(a.get("OBSRVE_SRFCE_TYPE"))
            rank = 0 if surface in ("Solid Surface", "Aggregate", "Natural Improved") else 1
            info = {"road": title(clean(a.get("ROUTE_PRMRY_NM"))), "state": clean(a.get("ADMIN_ST")), "surface": surface,
                    "limit": clean(a.get("OHV_ROUTE_DSGNTN_LIM")) if limited else "", "tmp": clean(a.get("TMP_ID")),
                    "use": use, "rank": rank}
            for lat, lng in route_spots((f.get("geometry") or {}).get("paths") or [], near):
                found.append((lat, lng, info))
                kept += 1
        print(f"BLM GTLF layer {layer}: {len(feats)} public roads, {kept} candidate spots near clubs", file=sys.stderr)
    found.sort(key=lambda t: t[2]["rank"])
    camps = []
    for lat, lng, i in thin_cells(found):
        bits = [f"Designated {'(seasonal/limited) ' if i['limit'] else ''}BLM road" + (f" {i['road']}" if i["road"] else "")]
        if i["surface"]:
            bits.append(f"surface: {i['surface'].lower()}")
        if i["limit"]:
            bits.append(i["limit"].lower())
        if i["use"] in ("unknown", ""):
            bits.append("road condition not rated; check before driving in a car")
        bits.append("BLM allows dispersed camping up to 14 days, usually within ~300 ft of the road; check the field office's travel plan and posted closures")
        cid = f"blm-{lat:.3f}_{lng:.3f}"
        c = make_camp(cid, f"BLM land along {i['road'] or 'a designated road'}", lat, lng, 3, "blm",
                      f"BLM land, {i['state']}" if i["state"] else "BLM land", "", "", "; ".join(bits))
        if c:
            c["land"] = "Bureau of Land Management"
            camps.append(set_facts(c, "free", "yes", "drive"))
    print(f"BLM: {len(camps)} spots along designated roads", file=sys.stderr)
    return camps


def from_usfs_mvum(clubs: list[tuple[float, float]]) -> list[dict]:
    """Spots along national forest roads the Motor Vehicle Use Map opens to passenger cars (maintenance
    level 3+). Most national forests allow dispersed camping along such roads unless posted; the
    forest's printed MVUM marks any corridor limits."""
    near = NearClubs(clubs)
    layer = f"{FS_MVUM}/1"
    where = ("passengervehicle = 'open' AND (operationalmaintlevel LIKE '3%' OR operationalmaintlevel LIKE '4%') "
             "AND (jurisdiction LIKE 'FS%' OR jurisdiction LIKE 'FOREST SERVICE%')")
    feats = arcgis_query_all(layer, where, out_fields="name,id,forestname,districtname,surfacetype,seasonal,passengervehicle_datesopen",
                             extra={"maxAllowableOffset": "0.0005"})
    found = []
    for f in feats:
        a = f.get("attributes") or {}
        surface = clean(a.get("surfacetype"))
        info = {"road": title(clean(a.get("name")) or f"FR {clean(a.get('id'))}"), "forest": title(clean(a.get("forestname"))),
                "district": title(clean(a.get("districtname"))), "surface": surface.split(" - ")[-1].lower() if surface else "",
                "dates": clean(a.get("passengervehicle_datesopen")), "rank": 0 if surface.startswith(("AGG", "IMP", "P ", "AC")) else 1}
        for lat, lng in route_spots((f.get("geometry") or {}).get("paths") or [], near):
            found.append((lat, lng, info))
    print(f"USFS MVUM: {len(feats)} passenger-car roads, {len(found)} candidate spots near clubs", file=sys.stderr)
    found.sort(key=lambda t: t[2]["rank"])
    camps = []
    for lat, lng, i in thin_cells(found):
        bits = [f"National forest road open to passenger cars ({i['road']})"]
        if i["surface"]:
            bits.append(f"surface: {i['surface']}")
        season = season_from_dates(i["dates"])
        if season and season != "Year-round":
            bits.append(f"open to cars {season}")
        bits.append("dispersed camping is usually allowed along it unless posted; the forest's Motor Vehicle Use Map shows any corridor limits")
        c = make_camp(f"fsr-{lat:.3f}_{lng:.3f}", f"Along {i['road']}", lat, lng, 3, "fs-road",
                      i["forest"], "", season, "; ".join(bits))
        if c:
            c["land"] = i["forest"]
            camps.append(set_facts(c, "free", "yes", "drive"))
    print(f"USFS: {len(camps)} spots along passenger-car forest roads", file=sys.stderr)
    return camps


def season_from_dates(d: str) -> str:
    """MVUM 'MM/DD-MM/DD' open dates -> 'May 15 – Oct 31'."""
    m = re.match(r"^\s*(\d{1,2}/\d{1,2})\s*-\s*(\d{1,2}/\d{1,2})", d or "")
    if not m:
        return ""
    a, b = norm_day(m.group(1)), norm_day(m.group(2))
    if (a, b) == ("Jan 1", "Dec 31"):
        return "Year-round"
    return f"{a} – {b}" if a and b else ""


# ---------------------------------------------------------------------------- OpenStreetMap

NOT_DRIVE_IN = re.compile(r"\b(hike[- ]?in|walk[- ]?in|boat[- ]?in|paddle[- ]?in|canoe|kayak|backpack|backcountry|"
                          r"lean[- ]?to|shelter|hut|tent pad only|water access)\b", re.I)
DISPERSED = re.compile(r"\b(dispers\w*|informal|undeveloped|primitive camp\w*|primitive site|boondock\w*|roadside camp\w*)\b", re.I)
NOT_CAMPING = re.compile(r"(cabela|walmart|wal-mart|cracker barrel|bass pro|casino|truck stop|travel (center|plaza)|"
                         r"rest area|overnight parking|parking lot|harvest hosts|boondockers welcome|resort|\bkoa\b|rv park)", re.I)
PUBLIC_LAND = re.compile(r"(forest service|usfs|national forest|bureau of land management|\bblm\b|state forest|"
                         r"bureau of reclamation|army corps|"
                         r"wildlife management|\bwma\b|dcnr|\bdec\b|department of (natural resources|conservation)|"
                         r"national grassland|corps of engineers|state land|game commission|national recreation area)", re.I)


def classify_osm(tags: dict) -> tuple[int, str] | None:
    """(tier, reason) for an OSM camp feature, or None if it isn't a drive-in dispersed spot."""
    t = {k: clean(v) for k, v in tags.items()}
    low = {k: v.lower() for k, v in t.items()}
    text = " ".join(t.get(k, "") for k in ("name", "description", "note", "camp_site", "operator"))
    if low.get("backcountry") == "yes" or low.get("walk_in") == "yes" or low.get("boat") == "only":
        return None
    if low.get("motor_vehicle") in ("no", "private") or low.get("motorcar") == "no":
        return None
    if low.get("access") in ("no", "private", "customers", "members"):
        return None
    if low.get("group_only") == "yes" or low.get("scout") == "yes" or low.get("disused") == "yes":
        return None
    if any(k.startswith(("disused:", "abandoned:", "was:")) for k in t if k.endswith("tourism")):
        return None
    if NOT_DRIVE_IN.search(t.get("name", "")) or low.get("camp_site") in ("backcountry",):
        return None
    if low.get("reservation") in ("required", "only"):
        return None
    explicit = (low.get("camp_site") in ("dispersed", "informal") or low.get("informal") == "yes"
                or low.get("impromptu") == "yes" or bool(DISPERSED.search(text)))
    fee = low.get("fee", "")
    if fee.startswith("yes") or fee.startswith("$"):
        return None
    if explicit:
        return 2, "dispersed"
    developed = any(low.get(k) == "yes" for k in ("power_supply", "shower", "sanitary_dump_station", "internet_access"))
    if developed or low.get("camp_site", "") in ("standard", "serviced", "deluxe"):
        return None
    free = fee == "no" or low.get("charge") in ("0", "none", "free")
    if free and (low.get("camp_site", "") in ("basic", "") or PUBLIC_LAND.search(text)):
        return 3, "free primitive"
    # An unnamed, unpriced spot with no facilities, no operator and no booking details is how
    # OpenStreetMap mappers usually record a roadside dispersed site.
    commercial = any(t.get(k) for k in ("operator", "brand", "website", "contact:website", "phone", "contact:phone",
                                         "reservation", "opening_hours", "addr:street", "capacity"))
    facilities = any(low.get(k) in ("yes", "designated") for k in ("toilets", "drinking_water", "power_supply", "shower"))
    if not t.get("name") and not fee and not commercial and not facilities:
        return 3, "unnamed primitive"
    return None


def osm_facts(tags: dict) -> tuple[str, str, str]:
    """(fee, vehicle, access) from a camp site's tags; "" where the tags don't say."""
    low = {k: clean(v).lower() for k, v in tags.items()}
    fee = "free" if low.get("fee") == "no" or low.get("charge") in ("0", "none", "free") else (
        "paid" if low.get("fee", "").startswith(("yes", "$")) else "")
    yes = lambda k: low.get(k) in ("yes", "designated", "permissive")
    if any(yes(k) for k in ("caravans", "motorhome", "motor_vehicle", "motorcar", "car", "vehicle")):
        vehicle = "yes"
    elif low.get("tents") == "only" or (low.get("caravans") == "no" and low.get("motorhome") in ("no", "")):
        vehicle = "no"
    else:
        vehicle = ""
    if low.get("walk_in") == "yes" or low.get("backcountry") == "yes" or low.get("motor_vehicle") in ("no", "private"):
        access = "walk"
    elif vehicle == "yes" or low.get("parking") in ("yes", "street_side", "lane") or low.get("drive_in") == "yes":
        access = "drive"
    else:
        access = ""
    return fee, vehicle, access


def parse_overpass(data: dict) -> list[dict]:
    camps = []
    for e in data.get("elements", []):
        if "lat" in e:
            lat, lng = e["lat"], e["lon"]
        elif "center" in e:
            lat, lng = e["center"]["lat"], e["center"]["lon"]
        else:
            continue
        tags = e.get("tags") or {}
        cls = classify_osm(tags)
        if not cls:
            continue
        tier, why = cls
        name = clean(tags.get("name")) or {"dispersed": "Dispersed campsite", "free primitive": "Free primitive campsite"}.get(
            why, "Unnamed primitive campsite")
        area = clean(tags.get("operator") or tags.get("owner") or "")
        url = clean(tags.get("website") or tags.get("contact:website") or "")
        notes = []
        for k, label in (("toilets", "toilets"), ("drinking_water", "water"), ("fire", "fire ring"), ("tents", "tents"),
                         ("caravans", "RVs"), ("maxstay", "max stay")):
            v = clean(tags.get(k))
            if v:
                notes.append(f"{label}: {v}")
        if tags.get("description"):
            notes.insert(0, clean(tags["description"]))
        c = make_camp(f"osm-{e['type'][0]}{e['id']}", name, float(lat), float(lng), tier, "osm", area, url,
                      clean(tags.get("opening_hours") or tags.get("seasonal") or ""), "; ".join(notes))
        if c:
            camps.append(set_facts(c, *osm_facts(tags)))
    return camps


# Public land that bans camping outright: Pennsylvania's State Game Lands (Game Commission rules allow
# it only at a few designated trail shelters).
CAMPING_BANNED = re.compile(r"\bstate game lands?\b", re.I)


def camping_banned(land: str) -> bool:
    return bool(land) and bool(CAMPING_BANNED.search(land))


# Public land where dispersed camping is the norm (or commonly allowed). National parks and state
# parks are deliberately absent: camping there means a paid campground or a backcountry permit.
PUBLIC_AREA = re.compile(r"(national forest|national grassland|state forest|bureau of land management|\bblm\b|"
                         r"wildlife management area|game lands?\b|wildlife area|conservation area|state wildlife|"
                         r"national recreation area|public hunting|forest service|state game|state fishing lake|"
                         r"fishing lake and wildlife|corps of engineers|bureau of reclamation)", re.I)


def _rings_of(geom: dict) -> list[list[list[list[float]]]]:
    """[[outer, hole, ...], ...] for a Polygon / MultiPolygon, rings decimated to <= 1500 vertices."""
    t = geom.get("type")
    polys = [geom.get("coordinates") or []] if t == "Polygon" else geom.get("coordinates") or [] if t == "MultiPolygon" else []
    out = []
    for poly in polys:
        rings = []
        for ring in poly:
            step = max(1, len(ring) // 1500)
            rings.append(ring[::step] + ([ring[-1]] if step > 1 else []))
        if rings and len(rings[0]) >= 4:
            out.append(rings)
    return out


def read_geojsonseq(path: str) -> tuple[list[dict], list[dict]]:
    """(camp elements shaped like Overpass output, public-land areas) from `osmium export -f geojsonseq -a type,id`."""
    camps, lands = [], []
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.strip().lstrip("\x1e")
            if not line:
                continue
            is_camp = '"tourism":"camp_' in line.replace(" ", "")
            if not is_camp and not ('"boundary"' in line and PUBLIC_AREA.search(line)):
                continue
            try:
                f = json.loads(line)
            except ValueError:
                continue
            props = f.get("properties") or {}
            g = f.get("geometry") or {}
            if not is_camp:
                label = " ".join(str(props.get(k, "")) for k in ("name", "operator", "owner", "protection_title"))
                if PUBLIC_AREA.search(label):
                    polys = _rings_of(g)
                    if polys:
                        lands.append({"name": clean(props.get("name") or props.get("operator")), "polys": polys})
                continue
            pts: list = []

            def walk(c):
                if c and isinstance(c[0], (int, float)):
                    pts.append(c)
                else:
                    for x in c or []:
                        walk(x)
            walk(g.get("coordinates"))
            if not pts:
                continue
            lng = sum(p[0] for p in pts) / len(pts)
            lat = sum(p[1] for p in pts) / len(pts)
            typ = str(props.pop("@type", "node"))
            oid = props.pop("@id", None)
            if oid is None:
                continue
            camps.append({"type": typ, "id": int(oid), "lat": lat, "lon": lng, "tags": props})
    return camps, lands


def _in_ring(x: float, y: float, ring: list) -> bool:
    inside = False
    j = len(ring) - 1
    for i in range(len(ring)):
        xi, yi = ring[i][0], ring[i][1]
        xj, yj = ring[j][0], ring[j][1]
        if (yi > y) != (yj > y) and x < (xj - xi) * (y - yi) / ((yj - yi) or 1e-12) + xi:
            inside = not inside
        j = i
    return inside


class LandIndex:
    """Point-in-polygon lookup over public-land areas, bucketed by 0.5° bounding boxes."""

    def __init__(self, lands: list[dict]):
        self.items = []
        self.grid: dict[tuple[int, int], list[int]] = {}
        for land in lands:
            for rings in land["polys"]:
                xs = [p[0] for p in rings[0]]
                ys = [p[1] for p in rings[0]]
                k = len(self.items)
                self.items.append((land["name"], rings, min(xs), min(ys), max(xs), max(ys)))
                for gy in range(int(math.floor(min(ys) * 2)), int(math.floor(max(ys) * 2)) + 1):
                    for gx in range(int(math.floor(min(xs) * 2)), int(math.floor(max(xs) * 2)) + 1):
                        self.grid.setdefault((gy, gx), []).append(k)

    def __len__(self):
        return len(self.items)

    def find(self, lat: float, lng: float) -> str | None:
        for k in self.grid.get((int(math.floor(lat * 2)), int(math.floor(lng * 2))), []):
            name, rings, x0, y0, x1, y1 = self.items[k]
            if not (x0 <= lng <= x1 and y0 <= lat <= y1):
                continue
            if _in_ring(lng, lat, rings[0]) and not any(_in_ring(lng, lat, h) for h in rings[1:]):
                return name or "public land"
        return None


def from_osm_files(paths: list[str], previous: list[dict] | None = None) -> list[dict]:
    """Camps from the regional extracts. Where a region's extract is missing (a slow download that
    timed out), the previous list's OpenStreetMap camps for the uncovered area are kept."""
    elements: dict[str, dict] = {}
    lands: list[dict] = []
    for p in paths:
        els, ls = read_geojsonseq(p)
        print(f"OpenStreetMap extract {p}: {len(els)} camp features, {len(ls)} public-land areas", file=sys.stderr)
        for e in els:
            elements[f"{e['type']}{e['id']}"] = e
        lands += ls
    camps = parse_overpass({"elements": list(elements.values())})
    index = LandIndex(lands)
    developed = developed_grid(elements.values())
    kept, off_land, in_campground = [], 0, 0
    for c in camps:
        land = index.find(c["lat"], c["lng"]) if len(index) else None
        if land:
            c["land"] = land[:80]
        if camping_banned(c.get("land", "")) or camping_banned(c["area"]):
            off_land += 1
            continue
        if c["tier"] >= 2 and NOT_CAMPING.search(c["name"] + " " + c["area"]):
            in_campground += 1  # a store lot, resort or RV park, not dispersed camping
            continue
        if c["tier"] == 3 and not land and not PUBLIC_LAND.search(c["name"] + " " + c["area"]):
            off_land += 1  # free primitive sites count only on public land or run by a public agency
            continue
        if c["tier"] == 3 and c["name"].startswith("Unnamed"):
            # An unnamed spot only counts as dispersed camping on public land, and not when it's
            # really one site of a developed campground (many sites mapped together, or a named one).
            if len(index) and not land:
                off_land += 1
                continue
            if in_developed(c, developed):
                in_campground += 1
                continue
        kept.append(c)
    print(f"OpenStreetMap: {len(kept)} drive-in dispersed/free primitive of {len(elements)} "
          f"({off_land} unnamed sites off public land and {in_campground} inside campgrounds dropped)", file=sys.stderr)
    if previous and len(paths) < len(OSM_REGIONS):
        covered = {(int(math.floor(e["lat"] * 2)), int(math.floor(e["lon"] * 2))) for e in elements.values()}
        carried = [c for c in previous if c.get("src") == "osm"
                   and (int(math.floor(c["lat"] * 2)), int(math.floor(c["lng"] * 2))) not in covered]
        print(f"OpenStreetMap: {len(paths)} of {len(OSM_REGIONS)} regions extracted; kept {len(carried)} camps "
              f"from the previous list where no extract covers", file=sys.stderr)
        kept += carried
    return kept


OSM_REGIONS = ("us-northeast", "us-midwest", "us-south", "us-west")


def developed_grid(elements) -> dict[tuple[int, int], list[tuple[float, float, bool]]]:
    """Every mapped camp feature as (lat, lng, is_campground) in ~1 km cells."""
    grid: dict[tuple[int, int], list[tuple[float, float, bool]]] = {}
    for e in elements:
        tags = e.get("tags") or {}
        name = clean(tags.get("name")).lower()
        fee = clean(tags.get("fee")).lower()
        named_ground = bool(name) and not DISPERSED.search(name) and (
            "campground" in name or "rv" in name.split() or "koa" in name or "park" in name or fee.startswith("yes"))
        grid.setdefault((int(math.floor(e["lat"] * 100)), int(math.floor(e["lon"] * 100))), []).append(
            (e["lat"], e["lon"], named_ground))
    return grid


def in_developed(c: dict, grid) -> bool:
    cy, cx = int(math.floor(c["lat"] * 100)), int(math.floor(c["lng"] * 100))
    neighbours = 0
    for dy in (-1, 0, 1):
        for dx in (-1, 0, 1):
            for lat, lng, ground in grid.get((cy + dy, cx + dx), []):
                d = dist_m(c["lat"], c["lng"], lat, lng)
                if d < 1:
                    continue  # itself
                if ground and d < 400:
                    return True
                if d < 200:
                    neighbours += 1
    return neighbours >= 2


# ---------------------------------------------------------------------------- state agencies

PA_DCNR_CAMPING = "https://gis.dcnr.pa.gov/agsprod/rest/services/BOF/Camping/MapServer"
NY_DEC_PRIMITIVE = "https://gisservices.dec.ny.gov/arcgis/rest/services/dil/dil_land_assets_prm_cmp/MapServer"


def coded_values(info: dict, field: str) -> dict:
    """code -> label for a field with a coded-value domain (ArcGIS returns the codes)."""
    for f in info.get("fields") or []:
        if f.get("name") == field:
            dom = f.get("domain") or {}
            return {str(c.get("code")): str(c.get("name")) for c in dom.get("codedValues") or []}
    return {}


def point_layers(service: str) -> list[str]:
    out = []
    for layer in arcgis_layers(service):
        url = f"{service}/{layer['id']}"
        _, info = arcgis_fields(url)
        if info.get("geometryType") == "esriGeometryPoint":
            out.append(url)
    return out


def from_pa_dcnr() -> list[dict]:
    """Pennsylvania state forest designated campsites of type Motorized: official drive-in sites."""
    camps: list[dict] = []
    for url in point_layers(PA_DCNR_CAMPING):
        fields, info = arcgis_fields(url)
        upper = {f.upper(): f for f in fields}
        typ = next((upper[f] for f in ("TYPE", "SITE_TYPE", "CAMP_TYPE", "CAMPTYPE", "CAMPSITE_TYPE") if f in upper), None)
        if not typ:
            continue
        labels = coded_values(info, typ)
        feats = arcgis_query_all(url, "1=1")
        kept = 0
        for f in feats:
            a = f.get("attributes") or {}
            raw = str(a.get(typ, ""))
            if "motor" not in labels.get(raw, raw).lower():
                continue
            if pick(a, "ShowOnPublicMap").lower() in ("n", "no", "0", "false"):
                continue
            p = point_of(f, a)
            if not p:
                continue
            raw_forest = pick(a, "ParkResForestName", "FOREST", "FOREST_NAME", "SF_NAME").replace("-", " ").replace("_", " ")
            forest = " ".join(w if w.isupper() and len(w) <= 4 else w.capitalize() for w in raw_forest.split())
            if forest and "forest" not in forest.lower():
                forest += " State Forest"
            district = pick(a, "DistrictNumber")
            land = forest or (f"PA state forest district {district}" if district else "Pennsylvania state forest")
            site = pick(a, "Name", "SITE_NAME", "NAME")
            area = pick(a, "CampingArea")
            area = "" if area.lower() in ("none", "null") else title(area)
            short = land.replace(" State Forest", " SF")
            name = f"{area} · site {site}" if area and site else area or (f"{short} site {site}" if site else f"{short} motorized site")
            extras = []
            if pick(a, "TrailerAccess").lower() in ("y", "yes", "1", "true"):
                extras.append("trailer access")
            n = pick(a, "NumberVehicles")
            if n and n not in ("0", "None"):
                extras.append(f"{n} vehicles")
            note = ("PA state forest motorized roadside site: reserve through DCNR, $10/night for PA residents, $15 for non-residents"
                    + (f" ({', '.join(extras)})" if extras else "") + ".")
            c = make_camp(f"pa-{pick(a, 'OBJECTID') or site}", name, p[0], p[1], 1, "pa-sf", land,
                          "https://www.dcnr.pa.gov/StateForests/ThingsToDo/Camping/Pages/default.aspx", "", note)
            if c:
                c["land"] = land
                camps.append(set_facts(c, "paid", "yes", "drive"))
                kept += 1
        print(f"PA DCNR {url}: {kept} motorized of {len(feats)} designated campsites", file=sys.stderr)
    return camps


def from_ny_dec() -> list[dict]:
    """New York DEC primitive campsites; the road check keeps only the ones you can drive to."""
    camps: list[dict] = []
    for url in point_layers(NY_DEC_PRIMITIVE):
        feats = arcgis_query_all(url, "1=1")
        for f in feats:
            a = f.get("attributes") or {}
            if pick(a, "PUBLICUSE").lower() in ("n", "no", "0", "false"):
                continue
            p = point_of(f, a)
            if not p:
                continue
            unit = title(pick(a, "FACILITY", "UNIT_NAME", "STATE_LAND", "LAND_NAME", "PROPERTY"))
            name = title(pick(a, "NAME", "ASSET_NAME", "SITE_NAME", "LABEL"))
            num = pick(a, "ASSET_NUM", "FACILITY_NO")
            if not name or name.lower() in ("primitive campsite", "campsite", "none"):
                name = f"Campsite {num}".strip() if num else "Primitive campsite"
            if NOT_CAMPING.search(name) or re.search(r"lean[- ]?to|shelter", name, re.I):
                continue
            c = make_camp(f"ny-{pick(a, 'ASSET_UID', 'OBJECTID')}", f"{unit} · {name}" if unit else name, p[0], p[1], 2, "ny-dec", unit,
                          "https://dec.ny.gov/things-to-do/camping-primitive", "",
                          "NYS DEC designated site: free, no permit up to 3 nights; camp at the yellow 'Camp Here' disk.")
            if c:
                c["land"] = unit
                text = " ".join(pick(a, k) for k in ("NAME", "DESCRIP", "NOTES", "ASSET"))
                roadside = bool(re.search(r"roadside|drive[- ]?(in|up)|car camp|vehicle", text, re.I))
                camps.append(set_facts(c, "free", "yes" if roadside else "", "drive" if roadside else ""))
        print(f"NY DEC {url}: {len(feats)} primitive campsites", file=sys.stderr)
    return camps


# A designated roadside site sits next to the road; anything farther is a walk-in site.
STATE_SITE_MAX_M = {"ny-dec": 200, "pa-sf": 1500}


OSRM = "https://router.project-osrm.org"
# Spots on a designated dirt road: the road itself is the way in, so allow a longer stretch of it.
ROUTE_SPOT_MAX_M = 5000


def road_check(camps: list[dict], max_m: dict[int, float], batch: int = 100) -> tuple[list[dict], str]:
    """Distance from each camp to the nearest road a car can route on (OSRM snapping), dropping
    camps that are too far to count as drive-in. Leaves camps unchecked if the router is down."""
    checked = dropped = 0
    out = []
    for i in range(0, len(camps), batch):
        chunk = camps[i:i + batch]
        coords = ";".join(f"{c['lng']:.5f},{c['lat']:.5f}" for c in chunk)
        url = f"{OSRM}/table/v1/driving/{coords}?destinations=0"
        try:
            data = json.loads(fetch(url, timeout=60, retries=2))
            snaps = [w.get("distance") for w in data.get("sources", [])]
            if len(snaps) != len(chunk):
                raise ValueError("bad response")
        except Exception as e:  # noqa: BLE001
            print(f"road check batch {i}: {e}", file=sys.stderr)
            out += chunk
            continue
        time.sleep(1.0)  # OSRM demo server: at most one request a second
        for c, d in zip(chunk, snaps):
            if d is None:
                out.append(c)
                continue
            checked += 1
            c["road"] = int(round(d))
            limit = (ROUTE_SPOT_MAX_M if c.get("src") in ("blm", "fs-road")
                     else STATE_SITE_MAX_M.get(c.get("src"), max_m.get(c["tier"], 1e9)))
            if d > limit:
                dropped += 1
                continue
            out.append(c)
    note = f"road-checked {checked}, dropped {dropped} not drive-in"
    print(note, file=sys.stderr)
    return out, note


def in_tile(c: dict, tile: str) -> bool:
    s_, w, n, e = map(float, tile.split(","))
    return s_ <= c["lat"] < n and w <= c["lng"] < e


def from_osm(previous: list[dict] | None = None, deadline_s: float = 1800) -> list[dict]:
    """Every tile of the U.S., trying each mirror in turn. A tile that fails everywhere keeps the
    OpenStreetMap camps the previous published list had there, so a bad Overpass day can't erase them."""
    t0 = time.time()
    elements: dict[str, dict] = {}
    failed: list[str] = []
    for tile in us_tiles():
        if time.time() - t0 > deadline_s:
            failed.append(tile)
            continue
        body = urllib.parse.urlencode({"data": OVERPASS_QUERY.replace("{bbox}", tile)}).encode()
        got = None
        for attempt in range(2):
            for url in OVERPASS_MIRRORS:
                if time.time() - t0 > deadline_s:
                    break
                try:
                    data = json.loads(fetch(url, data=body, timeout=200, retries=1))
                    if "remark" in data and "error" in str(data.get("remark", "")).lower():
                        raise RuntimeError(data["remark"][:200])
                    got = data
                    break
                except Exception as e:  # noqa: BLE001
                    print(f"Overpass {url} tile {tile} attempt {attempt + 1}: {e}", file=sys.stderr)
            if got is not None or time.time() - t0 > deadline_s:
                break
            time.sleep(15)
        if got is None:
            failed.append(tile)
            continue
        for e in got.get("elements", []):
            elements[f"{e['type']}{e['id']}"] = e
        print(f"OpenStreetMap tile {tile}: {len(got.get('elements', []))} features", file=sys.stderr)
    camps = parse_overpass({"elements": list(elements.values())})
    kept = [c for c in (previous or []) if c.get("src") == "osm" and any(in_tile(c, t) for t in failed)]
    print(f"OpenStreetMap: {len(elements)} camp features, {len(camps)} drive-in dispersed/free primitive, "
          f"{len(failed)} tiles failed (kept {len(kept)} camps from the previous list there)", file=sys.stderr)
    return camps + kept


# ---------------------------------------------------------------------------- merge + output


def dedupe(camps: list[dict], radius_m: float = 150) -> list[dict]:
    """Drop near-duplicates (the same spot from two sources), keeping the best tier / richest record."""
    camps = sorted(camps, key=lambda c: (c["tier"], -len(c["note"]) - len(c["url"]), c["id"]))
    grid: dict[tuple[int, int], list[dict]] = {}
    out = []
    for c in camps:
        cy, cx = int(math.floor(c["lat"] * 200)), int(math.floor(c["lng"] * 200))  # ~500 m cells
        near = any(dist_m(c["lat"], c["lng"], o["lat"], o["lng"]) < radius_m
                   for dy in (-1, 0, 1) for dx in (-1, 0, 1) for o in grid.get((cy + dy, cx + dx), []))
        if near:
            continue
        grid.setdefault((cy, cx), []).append(c)
        out.append(c)
    ids: dict[str, int] = {}
    for c in out:  # ids must be unique for pins/avoid lists in saved trips
        n = ids.get(c["id"], 0)
        ids[c["id"]] = n + 1
        if n:
            c["id"] = f"{c['id']}-{n}"
    return sorted(out, key=lambda c: (round(c["lat"], 1), round(c["lng"], 1), c["id"]))


def build(camps: list[dict], source: str) -> tuple[dict, dict]:
    camps = dedupe(camps)
    canonical = json.dumps(camps, sort_keys=True, separators=(",", ":")).encode()
    version = hashlib.sha256(canonical).hexdigest()[:16]
    generated = dt.datetime.now(dt.timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")
    meta = {"version": version, "generated": generated, "source": source, "count": len(camps), "pipeline": PIPELINE}
    return {**meta, "camps": camps}, meta


def probe() -> None:
    for service in (FS_MVUM, f"{BLM_REC}/BLM_Natl_Recs_pts/MapServer", f"{BLM_REC}/BLM_Natl_Recreation_Sites_Facilities/MapServer",
                    PA_DCNR_CAMPING, NY_DEC_PRIMITIVE):
        try:
            for layer in arcgis_layers(service):
                url = f"{service}/{layer['id']}"
                fields, info = arcgis_fields(url)
                print(f"\n== {url} '{layer.get('name')}' geom={info.get('geometryType')} max={info.get('maxRecordCount')}")
                print("   fields:", ", ".join(fields))
                for f in fields:
                    if any(s in f.upper() for s in ("ACTIVITY", "DISPERS", "CAMP", "TYPE", "SYMBOL", "STATUS")):
                        try:
                            vals = fetch_json(f"{url}/query", {"where": "1=1", "outFields": f, "returnDistinctValues": "true",
                                                                "returnGeometry": "false", "f": "json"})
                            seen = sorted({str((x.get("attributes") or {}).get(f)) for x in vals.get("features", [])})
                            print(f"   {f} values ({len(seen)}): {seen[:60]}")
                        except Exception as e:  # noqa: BLE001
                            print(f"   {f}: {e}")
        except Exception as e:  # noqa: BLE001
            print(f"{service}: {e}")
    for d in ("https://apps.fs.usda.gov/arcx/rest/services/EDW", BLM_REC):
        try:
            info = fetch_json(d, {"f": "json"})
            print(f"\n== {d}:", [s.get("name") for s in info.get("services", [])])
        except Exception as e:  # noqa: BLE001
            print(f"{d}: {e}")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out-dir", default="data")
    ap.add_argument("--probe", action="store_true", help="print remote schemas and exit")
    ap.add_argument("--no-road-check", action="store_true", help="skip the OSRM drive-in check")
    ap.add_argument("--osm-geojsonseq", nargs="*", default=[],
                    help="camp features exported with osmium (Geofabrik extracts) instead of querying Overpass")
    ap.add_argument("--force", action="store_true", help="publish even if the list shrank by >20%%")
    args = ap.parse_args()
    if args.probe:
        probe()
        return 0

    prev_camps: list[dict] = []
    try:
        with open(f"{args.out_dir}/camps.json") as fh:
            prev_camps = json.load(fh).get("camps", [])
    except (OSError, ValueError):
        pass
    clubs = load_club_points(os.path.join(args.out_dir, "clubs.json"))
    parts, camps = [], []
    for label, fn in (("USFS dispersed camping areas", from_usfs_recreation),
                      ("BLM designated roads", lambda: from_blm_routes(clubs)),
                      ("USFS passenger-car roads (MVUM)", lambda: from_usfs_mvum(clubs)),
                      ("PA state forest motorized sites (DCNR)", from_pa_dcnr),
                      ("NY DEC roadside primitive sites", from_ny_dec),
                      ("OpenStreetMap (ODbL)", lambda: from_osm_files(args.osm_geojsonseq, prev_camps) if args.osm_geojsonseq
                       else from_osm(prev_camps))):
        try:
            got = fn()
        except Exception as e:  # noqa: BLE001
            print(f"{label}: failed: {e}", file=sys.stderr)
            got = []
        if got:
            parts.append(f"{label}: {len(got)}")
        camps += got
    if not args.no_road_check and camps:
        camps, note = road_check(camps, {1: 1e9, 2: 3000, 3: 800})
        parts.append(note)
    source = "; ".join(parts)
    print(f"Collected {len(camps)} ({source})", file=sys.stderr)

    previous = 0
    try:
        with open(f"{args.out_dir}/camps-meta.json") as fh:
            prev_meta = json.load(fh)
        if prev_meta.get("pipeline") == PIPELINE:
            previous = int(prev_meta.get("count", 0))
    except (OSError, ValueError):
        pass
    full, meta = build(camps, source)
    if meta["count"] < MIN_CAMPS or (not args.force and meta["count"] < previous * 0.8):
        print(f"Refusing to publish: {meta['count']} camps (previous {previous}, minimum {MIN_CAMPS})", file=sys.stderr)
        return 1
    os.makedirs(args.out_dir, exist_ok=True)
    try:
        with open(f"{args.out_dir}/camps-meta.json") as fh:
            old = json.load(fh)
        if old.get("version") == meta["version"]:
            full["generated"] = meta["generated"] = old["generated"]
    except (OSError, ValueError):
        pass
    with open(f"{args.out_dir}/camps.json", "w") as fh:
        json.dump(full, fh, separators=(",", ":"), ensure_ascii=False)
    with open(f"{args.out_dir}/camps-meta.json", "w") as fh:
        json.dump(meta, fh, indent=2)
        fh.write("\n")
    by_tier = {t: sum(1 for c in full["camps"] if c["tier"] == t) for t in (1, 2, 3)}
    print(json.dumps({**meta, "by_tier": by_tier}), file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
