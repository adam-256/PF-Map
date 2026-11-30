#!/usr/bin/env python3
"""Build data/clubs.json: every Planet Fitness club in the U.S.

planetfitness.com sits behind a Cloudflare bot wall, so instead of scraping it
we use open datasets that already track the official club pages:

1. All the Places (CC0) - its `planet_fitness_us` spider crawls
   planetfitness.com/clubs weekly and publishes GeoJSON. That crawl is often
   partial (Cloudflare), so we union the last ~10 weeks of runs by club id,
   newest record winning, salvaging truncated files line by line.
2. Overture Maps places (CDLA-Permissive-2.0): every place tagged with the Planet Fitness brand
   (Wikidata Q7201095), read straight from the public GeoParquet release on S3 with pyarrow. It
   catches the clubs the planetfitness.com crawls miss.
3. OpenStreetMap (ODbL) via Overpass - every feature tagged with the Planet
   Fitness brand (Wikidata Q7201095). Later sources only add clubs the earlier ones don't have
   (same page id, within 600 m, or within 2 km in the same town; see same_club).

A run that would shrink the published list by more than 15% is refused.

Output (stable, sorted, so diffs are meaningful):
  data/clubs.json       {version, generated, source, count, clubs:[...]}
  data/clubs-meta.json  {version, generated, source, count}   (tiny; the app polls this)

`version` is a content hash of the club list, so it changes only when clubs change.
Standard library only, except pyarrow for the Overture source (skipped if missing).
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

ATP_LATEST = "https://data.alltheplaces.xyz/runs/latest.json"
ATP_HISTORY = "https://data.alltheplaces.xyz/runs/history.json"
ATP_SPIDER = "planet_fitness_us"
OVERPASS_MIRRORS = [
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
    "https://overpass.private.coffee/api/interpreter",
]
OVERPASS_QUERY = """[out:json][timeout:300];
area["ISO3166-1"="US"][admin_level=2]->.us;
nwr["brand:wikidata"="Q7201095"](area.us);
out center tags;"""

# There are ~2,700 U.S. clubs. Anything far below that means the sources are broken.
MIN_CLUBS = 1500
UA = "pf-map-data-updater/1.0 (+https://github.com/adam-256/pf-map)"

US_STATES = {
    "AL", "AK", "AZ", "AR", "CA", "CO", "CT", "DE", "DC", "FL", "GA", "HI", "ID", "IL", "IN", "IA",
    "KS", "KY", "LA", "ME", "MD", "MA", "MI", "MN", "MS", "MO", "MT", "NE", "NV", "NH", "NJ", "NM",
    "NY", "NC", "ND", "OH", "OK", "OR", "PA", "RI", "SC", "SD", "TN", "TX", "UT", "VT", "VA", "WA",
    "WV", "WI", "WY", "PR", "GU", "VI", "AS", "MP",
}


def fetch(url: str, data: bytes | None = None, timeout: int = 180) -> bytes:
    req = urllib.request.Request(url, data=data, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read()


def clean(s) -> str:
    if s is None:
        return ""
    return re.sub(r"\s+", " ", str(s)).strip()


def slug_from_url(url: str) -> str:
    m = re.search(r"/gyms/([-\w]+)", url or "")
    return m.group(1) if m else ""


def normalize_phone(p: str) -> str:
    digits = re.sub(r"\D", "", p or "")
    if len(digits) == 11 and digits.startswith("1"):
        digits = digits[1:]
    if len(digits) == 10:
        return f"({digits[:3]}) {digits[3:6]}-{digits[6:]}"
    return clean(p)


def make_club(props: dict, lat: float, lng: float) -> dict | None:
    state = clean(props.get("addr:state")).upper()
    country = clean(props.get("addr:country")).upper()
    if country and country not in ("US", "USA", "PR"):
        return None
    if state and state not in US_STATES:
        return None
    if not (-180 <= lng <= -60 and 13 <= lat <= 72):  # U.S. incl. AK/HI/PR/GU
        return None
    street = clean(props.get("addr:street_address"))
    if not street:
        street = " ".join(x for x in (clean(props.get("addr:housenumber")), clean(props.get("addr:street"))) if x)
    website = clean(props.get("website") or props.get("contact:website"))
    name = clean(props.get("branch") or props.get("name") or "Planet Fitness")
    if not name.lower().startswith("planet fitness"):
        name = f"Planet Fitness {name}".strip()
    club_id = clean(props.get("ref")) or slug_from_url(website) or f"{lat:.5f},{lng:.5f}"
    return {
        "id": club_id,
        "name": name,
        "street": street,
        "city": clean(props.get("addr:city")),
        "state": state,
        "zip": clean(props.get("addr:postcode"))[:10],
        "lat": round(lat, 6),
        "lng": round(lng, 6),
        "phone": normalize_phone(clean(props.get("phone") or props.get("contact:phone"))),
        "url": website,
        "hours": clean(props.get("opening_hours")),
    }


def parse_atp(geojson: dict) -> list[dict]:
    clubs = []
    for f in geojson.get("features", []):
        g = f.get("geometry") or {}
        if g.get("type") != "Point":
            continue
        lng, lat = g["coordinates"][:2]
        c = make_club(f.get("properties") or {}, float(lat), float(lng))
        if c:
            clubs.append(c)
    return clubs


def parse_overpass(data: dict) -> list[dict]:
    clubs = []
    for e in data.get("elements", []):
        if "lat" in e:
            lat, lng = e["lat"], e["lon"]
        elif "center" in e:
            lat, lng = e["center"]["lat"], e["center"]["lon"]
        else:
            continue
        tags = dict(e.get("tags") or {})
        tags.setdefault("ref", f"osm-{e['type'][0]}{e['id']}")
        c = make_club(tags, float(lat), float(lng))
        if c:
            clubs.append(c)
    return clubs


def load_geojson(raw: bytes) -> dict:
    """ATP writes one feature per line; crawls killed mid-write leave truncated files.
    Fall back to salvaging every complete feature line."""
    try:
        return json.loads(raw)
    except ValueError:
        feats = []
        for line in raw.decode("utf-8", "replace").splitlines():
            line = line.strip().rstrip(",")
            if line.startswith("{") and '"Feature"' in line:
                try:
                    feats.append(json.loads(line))
                except ValueError:
                    pass
        return {"features": feats}


def from_atp(max_runs: int = 12, max_age_days: int = 70) -> list[tuple[str, list[dict]]]:
    """Every readable recent ATP run, newest first. The PF crawl is often partial, so callers merge them."""
    runs = []
    try:
        runs.append(json.loads(fetch(ATP_LATEST)))
    except Exception as e:  # noqa: BLE001
        print(f"ATP latest.json failed: {e}", file=sys.stderr)
    try:
        hist = json.loads(fetch(ATP_HISTORY))
        hist = sorted(hist, key=lambda r: r.get("run_id", ""), reverse=True)
        seen = {x.get("run_id") for x in runs}
        runs += [r for r in hist if r.get("run_id") not in seen]
    except Exception as e:  # noqa: BLE001
        print(f"ATP history.json failed: {e}", file=sys.stderr)

    cutoff = (dt.datetime.now(dt.timezone.utc) - dt.timedelta(days=max_age_days)).strftime("%Y-%m-%d")
    results = []
    for run in runs[:max_runs]:
        run_id = run.get("run_id", "")
        if run_id[:10] < cutoff:
            break
        out = run.get("output_url", "")
        base = out.rsplit("/", 1)[0] if out else f"https://alltheplaces-data.openaddresses.io/runs/{run_id}"
        try:
            clubs = parse_atp(load_geojson(fetch(f"{base}/output/{ATP_SPIDER}.geojson")))
        except Exception as e:  # noqa: BLE001
            print(f"ATP run {run_id}: {e}", file=sys.stderr)
            continue
        print(f"ATP run {run_id}: {len(clubs)} clubs", file=sys.stderr)
        if clubs:
            results.append((run_id, clubs))
    return results


def from_osm() -> list[dict]:
    body = urllib.parse.urlencode({"data": OVERPASS_QUERY}).encode()
    for attempt in range(2):
        for url in OVERPASS_MIRRORS:
            try:
                clubs = parse_overpass(json.loads(fetch(url, data=body, timeout=360)))
                print(f"OpenStreetMap ({url}): {len(clubs)} clubs", file=sys.stderr)
                return clubs
            except Exception as e:  # noqa: BLE001
                print(f"Overpass {url} attempt {attempt + 1}: {e}", file=sys.stderr)
        time.sleep(20)
    return []


def merge_runs(runs: list[tuple[str, list[dict]]]) -> list[dict]:
    """Union of clubs across runs by id; the newest run's record wins."""
    merged: dict[str, dict] = {}
    for _, clubs in runs:  # newest first
        for c in clubs:
            merged.setdefault(c["id"], c)
    return list(merged.values())


def _dist_m(a: dict, b: dict) -> float:
    k = 111_320.0
    dx = (a["lng"] - b["lng"]) * k * math.cos(math.radians((a["lat"] + b["lat"]) / 2))
    dy = (a["lat"] - b["lat"]) * k
    return math.hypot(dx, dy)


def _norm_city(c: dict) -> str:
    """'City of Oswego' / 'Planet Fitness Oswego' -> 'oswego' (for matching the same club across sources)."""
    t = (c.get("city") or c.get("name", "").removeprefix("Planet Fitness")).lower()
    return " ".join(re.sub(r"\b(city|town|village|township|borough) of\b|[^a-z ]", " ", t).split()[:3])


def _street_no(c: dict) -> str:
    m = re.match(r"\s*(\d+)", c.get("street") or "")
    return m.group(1) if m else ""


def same_club(a: dict, b: dict) -> bool:
    """Two records of one club: same id, within 600 m, or within 2 km in the same city on a street
    number that doesn't contradict (OSM points often sit on a building or parking lot, not the door)."""
    if a["id"] == b["id"]:
        return True
    d = _dist_m(a, b)
    if d < 600:
        return True
    if d < 2000 and _norm_city(a) == _norm_city(b):
        na, nb = _street_no(a), _street_no(b)
        return not na or not nb or na == nb
    return False


def add_missing(base: list[dict], extra: list[dict], radius_m: float = 600) -> list[dict]:
    """Add clubs from `extra` that aren't already in `base` (see same_club)."""
    grid: dict[tuple[int, int], list[dict]] = {}
    ids = {c["id"] for c in base}
    cell = lambda c: (int(math.floor(c["lat"] * 100)), int(math.floor(c["lng"] * 100)))  # noqa: E731  ~1 km cells
    for c in base:
        grid.setdefault(cell(c), []).append(c)
    added = []
    for c in extra:
        if c["id"] in ids:
            continue
        cy, cx = cell(c)
        near = [o for dy in range(-2, 3) for dx in range(-2, 3) for o in grid.get((cy + dy, cx + dx), [])]
        if any(_dist_m(c, o) < radius_m or same_club(c, o) for o in near):
            continue
        added.append(c)
        ids.add(c["id"])
        grid.setdefault((cy, cx), []).append(c)
    return base + added


# ---------------------------------------------------------------------------- Overture Maps

OVERTURE_BUCKET = "overturemaps-us-west-2"
PF_WIKIDATA = "Q7201095"
NOT_A_CLUB = re.compile(r"(corporate|headquarters|\bhq\b|presale|pre-sale|coming soon|franchise|support center)", re.I)


def overture_release(fs) -> str:
    import pyarrow.fs as pfs
    infos = fs.get_file_info(pfs.FileSelector(f"{OVERTURE_BUCKET}/release/"))
    releases = sorted(i.base_name for i in infos if i.type == pfs.FileType.Directory and re.match(r"\d{4}-\d{2}-\d{2}", i.base_name))
    if not releases:
        raise RuntimeError("no Overture releases found")
    return releases[-1]


def overture_club(r: dict) -> dict | None:
    """One Overture place row -> club dict (same shape as make_club), or None if it isn't an open U.S. club."""
    name = clean((r.get("names") or {}).get("primary"))
    brand = r.get("brand") or {}
    if NOT_A_CLUB.search(name) or (r.get("operating_status") or "open") not in ("open", ""):
        return None
    a = (r.get("addresses") or [{}])[0] or {}
    country = clean(a.get("country")).upper()
    region = clean(a.get("region")).upper().removeprefix("US-")
    if country and country not in ("US", "PR"):
        return None
    bbox = r.get("bbox") or {}
    lat, lng = bbox.get("ymin"), bbox.get("xmin")
    if lat is None or lng is None:
        return None
    branded = brand.get("wikidata") == PF_WIKIDATA
    if not branded and (r.get("confidence") or 0) < 0.7:
        return None
    website = clean((r.get("websites") or [""])[0]).split("?")[0]
    slug = slug_from_url(website)
    props = {
        "ref": f"https://www.planetfitness.com/gyms/{slug}" if slug else f"ovt-{clean(r.get('id'))[:24]}",
        "name": f"Planet Fitness {clean(a.get('locality'))}".strip(),
        "addr:street_address": clean(a.get("freeform")),
        "addr:city": clean(a.get("locality")),
        "addr:state": region if region in US_STATES else "",
        "addr:postcode": clean(a.get("postcode")),
        "addr:country": country or "US",
        "phone": clean((r.get("phones") or [""])[0]),
        "website": f"https://www.planetfitness.com/gyms/{slug}" if slug else "",
    }
    return make_club(props, float(lat), float(lng))


def from_overture(workers: int = 8) -> tuple[str, list[dict]]:
    """Every Planet Fitness in the latest Overture Maps places release (CDLA-Permissive-2.0).

    Overture merges Meta and Microsoft place data and tags chain locations with their brand's
    Wikidata id, so it catches clubs the planetfitness.com crawls miss. Only row groups whose
    bounding box touches the Americas are read, first just the name/brand columns."""
    import concurrent.futures as cf
    import pyarrow.fs as pfs
    import pyarrow.parquet as pq

    kw = {"anonymous": True, "region": "us-west-2"}
    if os.environ.get("HTTPS_PROXY"):
        kw["proxy_options"] = os.environ["HTTPS_PROXY"]
    fs = pfs.S3FileSystem(**kw)
    release = overture_release(fs)
    files = [i.path for i in fs.get_file_info(pfs.FileSelector(f"{OVERTURE_BUCKET}/release/{release}/theme=places/type=place/"))
             if i.path.endswith(".parquet")]
    full_cols = ["id", "names", "brand", "addresses", "bbox", "confidence", "operating_status", "websites", "phones"]

    def scan(path: str) -> list[dict]:
        pf = pq.ParquetFile(path, filesystem=fs, pre_buffer=True)
        md = pf.metadata
        ix = {md.schema.column(i).path: i for i in range(md.num_columns)}

        def stat(g, col):
            return g.column(ix[col]).statistics

        groups = []
        for rg in range(md.num_row_groups):
            g = md.row_group(rg)
            if stat(g, "bbox.xmin").min <= -64 and stat(g, "bbox.ymin").min <= 72 and stat(g, "bbox.ymax").max >= 17:
                groups.append(rg)
        out = []
        for i in range(0, len(groups), 64):
            batch = groups[i:i + 64]
            hit_groups = []
            for rg in batch:
                t = pf.read_row_group(rg, columns=["names.primary", "brand.wikidata", "brand.names.primary"])
                names = t.column("names").combine_chunks().field("primary").to_pylist()
                br = t.column("brand").combine_chunks()
                wd = br.field("wikidata").to_pylist()
                bn = br.field("names").field("primary").to_pylist()
                rows = [k for k in range(t.num_rows)
                        if wd[k] == PF_WIKIDATA or (names[k] or "").lower().startswith("planet fitness")
                        or (bn[k] or "").lower().startswith("planet fitness")]
                if rows:
                    hit_groups.append((rg, rows))
            for rg, rows in hit_groups:
                t = pf.read_row_group(rg, columns=full_cols).take(rows)
                out += t.to_pylist()
        return out

    rows: list[dict] = []
    with cf.ThreadPoolExecutor(workers) as ex:
        for got in ex.map(scan, files):
            rows += got
    clubs = [c for c in (overture_club(r) for r in rows) if c]
    # Overture often has the same club from several of its sources; keep one, preferring the record
    # that links its planetfitness.com page (its id then matches the All the Places record).
    clubs.sort(key=lambda c: (not c["id"].startswith("https://"), c["id"]))
    unique = add_missing([], clubs)
    print(f"Overture {release}: {len(rows)} Planet Fitness places, {len(unique)} open U.S. clubs", file=sys.stderr)
    return release, unique


NOMINATIM = "https://nominatim.openstreetmap.org/reverse"


def fill_addresses(clubs: list[dict], previous: dict[str, dict], limit: int = 400) -> int:
    """Reverse-geocode clubs that have coordinates but no address (mostly OSM entries).

    Results are carried over from the previous published list by id, so each club is looked up
    once; new lookups are rate-limited to 1/s per the Nominatim usage policy."""
    looked_up = 0
    for c in clubs:
        if c["street"] and c["city"] and c["state"]:
            continue
        old = previous.get(c["id"])
        if old and old.get("city") and abs(old["lat"] - c["lat"]) < 1e-4 and abs(old["lng"] - c["lng"]) < 1e-4:
            for k in ("street", "city", "state", "zip", "name"):
                c[k] = c[k] or old.get(k, "")
            continue
        if looked_up >= limit:
            continue
        looked_up += 1
        q = urllib.parse.urlencode({"format": "jsonv2", "lat": c["lat"], "lon": c["lng"], "zoom": 18, "addressdetails": 1})
        try:
            a = json.loads(fetch(f"{NOMINATIM}?{q}", timeout=30)).get("address", {})
        except Exception as e:  # noqa: BLE001
            print(f"Nominatim {c['id']}: {e}", file=sys.stderr)
            time.sleep(1.1)
            continue
        time.sleep(1.1)
        street = " ".join(x for x in (a.get("house_number", ""), a.get("road", "")) if x)
        city = a.get("city") or a.get("town") or a.get("village") or a.get("hamlet") or a.get("suburb") or ""
        state = (a.get("ISO3166-2-lvl4") or "").removeprefix("US-")
        c["street"] = c["street"] or street
        c["city"] = c["city"] or city
        c["state"] = c["state"] or (state if state in US_STATES else "")
        c["zip"] = c["zip"] or (a.get("postcode") or "")[:10]
    for c in clubs:
        if c["name"] == "Planet Fitness" and c["city"]:
            c["name"] = f"Planet Fitness {c['city']}"
    return looked_up


def dedupe(clubs: list[dict]) -> list[dict]:
    seen: dict[str, dict] = {}
    for c in clubs:
        key = c["id"]
        # merge duplicate ids, preferring the record with more filled fields
        if key in seen and sum(bool(v) for v in seen[key].values()) >= sum(bool(v) for v in c.values()):
            continue
        seen[key] = c
    return sorted(seen.values(), key=lambda c: (c["state"], c["city"], c["name"], c["id"]))


def build(clubs: list[dict], source: str) -> tuple[dict, dict]:
    clubs = dedupe(clubs)
    canonical = json.dumps(clubs, sort_keys=True, separators=(",", ":")).encode()
    version = hashlib.sha256(canonical).hexdigest()[:16]
    generated = dt.datetime.now(dt.timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")
    meta = {"version": version, "generated": generated, "source": source, "count": len(clubs)}
    return {**meta, "clubs": clubs}, meta


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out-dir", default="data")
    ap.add_argument("--source", choices=["auto", "atp", "osm", "overture"], default="auto")
    ap.add_argument("--no-geocode", action="store_true", help="skip Nominatim address lookup")
    ap.add_argument("--force", action="store_true", help="publish even if the list shrank by >15%%")
    args = ap.parse_args()

    atp_runs = from_atp() if args.source in ("auto", "atp") else []
    clubs = merge_runs(atp_runs)
    parts = []
    if atp_runs:
        ids = [r for r, _ in atp_runs]
        parts.append(f"All the Places (CC0) crawls of planetfitness.com, {ids[-1][:10]} to {ids[0][:10]}: {len(clubs)}")
    if args.source in ("auto", "overture"):
        try:
            release, ovt = from_overture()
            before = len(clubs)
            clubs = add_missing(clubs, ovt)
            parts.append(f"Overture Maps {release} (CDLA-Permissive-2.0): +{len(clubs) - before}")
        except Exception as e:  # noqa: BLE001
            print(f"Overture failed: {e}", file=sys.stderr)
    if args.source in ("auto", "osm"):
        osm = from_osm()
        before = len(clubs)
        clubs = add_missing(clubs, osm)
        if osm:
            parts.append(f"OpenStreetMap (ODbL): +{len(clubs) - before}")
    source = "; ".join(parts)
    print(f"Merged: {len(clubs)} clubs ({source})", file=sys.stderr)

    previous, prev_clubs = 0, {}
    try:
        with open(f"{args.out_dir}/clubs-meta.json") as fh:
            previous = int(json.load(fh).get("count", 0))
        with open(f"{args.out_dir}/clubs.json") as fh:
            prev_clubs = {c["id"]: c for c in json.load(fh).get("clubs", [])}
    except (OSError, ValueError, KeyError):
        pass
    if not args.no_geocode:
        n = fill_addresses(clubs, prev_clubs)
        print(f"Reverse-geocoded {n} clubs without an address", file=sys.stderr)
    if len(clubs) < MIN_CLUBS or (not args.force and len(clubs) < previous * 0.85):
        print(f"Refusing to publish: {len(clubs)} clubs (previous {previous}, minimum {MIN_CLUBS})", file=sys.stderr)
        return 1

    full, meta = build(clubs, source)
    os.makedirs(args.out_dir, exist_ok=True)
    # Keep `generated` stable when the club list didn't change, so commits only happen on real changes.
    try:
        with open(f"{args.out_dir}/clubs-meta.json") as fh:
            old = json.load(fh)
        if old.get("version") == meta["version"]:
            full["generated"] = meta["generated"] = old["generated"]
    except (OSError, ValueError):
        pass

    with open(f"{args.out_dir}/clubs.json", "w") as fh:
        json.dump(full, fh, separators=(",", ":"), ensure_ascii=False)
    with open(f"{args.out_dir}/clubs-meta.json", "w") as fh:
        json.dump(meta, fh, indent=2)
        fh.write("\n")
    print(json.dumps(meta), file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
