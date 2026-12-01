"""Offline tests for update_camps.py (python3 -m unittest discover scripts)."""
import os
import sys
import json
import unittest

sys.path.insert(0, os.path.dirname(__file__))
import update_camps as u  # noqa: E402


class ClassifyOsmTest(unittest.TestCase):
    def test_explicit_dispersed(self):
        self.assertEqual(u.classify_osm({"tourism": "camp_site", "name": "FR 42 Dispersed Site"})[0], 2)
        self.assertEqual(u.classify_osm({"tourism": "camp_site", "informal": "yes"})[0], 2)
        self.assertEqual(u.classify_osm({"tourism": "camp_site", "camp_site": "dispersed"})[0], 2)

    def test_free_primitive(self):
        self.assertEqual(u.classify_osm({"tourism": "camp_site", "fee": "no", "camp_site": "basic"})[0], 3)
        self.assertEqual(u.classify_osm({"tourism": "camp_site", "fee": "no", "operator": "Sproul State Forest"})[0], 3)

    def test_rejects(self):
        for tags in (
            {"tourism": "camp_site", "name": "Dispersed site", "backcountry": "yes"},
            {"tourism": "camp_site", "name": "Hike-in Dispersed Site 3"},
            {"tourism": "camp_site", "name": "Lean-to #2", "fee": "no"},
            {"tourism": "camp_site", "fee": "yes", "name": "Pine Campground"},
            {"tourism": "camp_site", "name": "KOA"},  # fee unknown, not dispersed
            {"tourism": "camp_site", "operator": "Acme RV"},  # unnamed but commercial
            {"tourism": "camp_site", "toilets": "yes"},  # unnamed but has facilities
            {"tourism": "camp_site", "fee": "no", "access": "private"},
            {"tourism": "camp_site", "fee": "no", "shower": "yes", "power_supply": "yes"},
            {"tourism": "camp_site", "fee": "no", "group_only": "yes"},
            {"tourism": "camp_site", "name": "Dispersed", "reservation": "required"},
        ):
            self.assertIsNone(u.classify_osm(tags), tags)

    def test_unnamed_primitive(self):
        self.assertEqual(u.classify_osm({"tourism": "camp_site"}), (3, "unnamed primitive"))
        self.assertEqual(u.classify_osm({"tourism": "camp_site", "fire": "yes"}), (3, "unnamed primitive"))

    def test_geojsonseq(self):
        import tempfile
        lines = [
            '\x1e{"type":"Feature","geometry":{"type":"Point","coordinates":[-106.4,35.2]},"properties":{"@type":"node","@id":7,"tourism":"camp_site","name":"Dispersed"}}',
            '\x1e{"type":"Feature","geometry":{"type":"Polygon","coordinates":[[[-79,41],[-79.002,41],[-79.002,41.002],[-79,41]]]},"properties":{"@type":"way","@id":8,"tourism":"camp_site","fee":"no","operator":"US Forest Service"}}',
        ]
        with tempfile.NamedTemporaryFile("w", suffix=".geojsonseq", delete=False) as fh:
            fh.write("\n".join(lines))
        camps = u.from_osm_files([fh.name])
        self.assertEqual(sorted(c["id"] for c in camps), ["osm-n7", "osm-w8"])

    def test_parse_overpass(self):
        camps = u.parse_overpass({"elements": [
            {"type": "node", "id": 1, "lat": 35.2, "lon": -106.4, "tags": {"tourism": "camp_site", "name": "Dispersed camping"}},
            {"type": "way", "id": 2, "center": {"lat": 41.6, "lon": -79.0}, "tags": {"tourism": "camp_site", "fee": "no"}},
            {"type": "node", "id": 3, "lat": 61.2, "lon": -149.9, "tags": {"tourism": "camp_site", "informal": "yes"}},  # Alaska
            {"type": "node", "id": 4, "lat": 40.0, "lon": -80.0, "tags": {"tourism": "camp_site", "fee": "yes"}},
            {"type": "node", "id": 5, "lat": 40.0, "lon": -80.0, "tags": {"tourism": "camp_site", "name": "Pine Campground"}},
        ]})
        self.assertEqual([c["id"] for c in camps], ["osm-n1", "osm-w2"])
        self.assertEqual(camps[1]["name"], "Free primitive campsite")


class MergeTest(unittest.TestCase):
    def test_dedupe_keeps_best_tier_and_unique_ids(self):
        a = u.make_camp("fs-1", "A", 40.0, -80.0, 1, "usfs")
        b = u.make_camp("osm-n1", "B", 40.0005, -80.0005, 2, "osm")  # ~70 m away
        c = u.make_camp("osm-n2", "C", 40.1, -80.0, 3, "osm")
        d = u.make_camp("osm-n2", "D", 40.3, -80.0, 3, "osm")
        out = u.dedupe([b, a, c, d])
        self.assertEqual(sorted(x["name"] for x in out), ["A", "C", "D"])
        self.assertEqual(len({x["id"] for x in out}), 3)

    def test_title(self):
        self.assertEqual(u.title("FR 123 DISPERSED CAMPING"), "FR 123 Dispersed Camping")
        self.assertEqual(u.title("Mixed Case"), "Mixed Case")

    def test_bounds(self):
        self.assertIsNone(u.make_camp("x", "x", 21.3, -157.8, 1, "osm"))  # Hawaii


class CampingBannedTest(unittest.TestCase):
    def test_pennsylvania_game_lands_are_out(self):
        self.assertTrue(u.camping_banned("State Game Lands 217"))
        self.assertTrue(u.camping_banned("Pennsylvania State Game Land 12"))
        self.assertFalse(u.camping_banned("Tiadaghton State Forest"))
        self.assertFalse(u.camping_banned(""))


class StateSourcesTest(unittest.TestCase):
    def test_coded_values_resolve_labels(self):
        info = {"fields": [{"name": "TYPE", "domain": {"codedValues": [{"code": 1, "name": "Motorized"}, {"code": 2, "name": "Primitive"}]}}]}
        self.assertEqual(u.coded_values(info, "TYPE"), {"1": "Motorized", "2": "Primitive"})
        self.assertEqual(u.coded_values(info, "OTHER"), {})

    def test_state_sites_have_tight_road_limits(self):
        self.assertLessEqual(u.STATE_SITE_MAX_M["ny-dec"], 300)


class CampFactsTest(unittest.TestCase):
    def test_osm_tags_give_fee_vehicle_access(self):
        self.assertEqual(u.osm_facts({"fee": "no", "caravans": "yes"}), ("free", "yes", "drive"))
        self.assertEqual(u.osm_facts({"tents": "only"}), ("", "no", ""))
        self.assertEqual(u.osm_facts({"walk_in": "yes"}), ("", "", "walk"))
        self.assertEqual(u.osm_facts({}), ("", "", ""))

    def test_every_camp_has_fact_fields(self):
        c = u.make_camp("x", "X", 41.0, -78.0, 3, "osm")
        self.assertEqual((c["fee"], c["vehicle"], c["access"]), ("", "", ""))



if __name__ == "__main__":
    unittest.main()


class SeasonTest(unittest.TestCase):
    def test_norm_day(self):
        self.assertEqual(u.norm_day("05/01"), "May 1")
        self.assertEqual(u.norm_day("15 April"), "Apr 15")
        self.assertEqual(u.norm_day("**April 15 - Nov 30"), "Apr 15")
        self.assertEqual(u.norm_day("."), "")
        self.assertEqual(u.season_text({"open_season_start": "01/01", "open_season_end": "12/31"}), "Year-round")


class LandAndRoadTest(unittest.TestCase):
    def _write(self, lines):
        import tempfile
        with tempfile.NamedTemporaryFile("w", suffix=".geojsonseq", delete=False) as fh:
            fh.write("\n".join(lines))
        return fh.name

    def test_unnamed_needs_public_land(self):
        forest = ('\x1e{"type":"Feature","geometry":{"type":"Polygon","coordinates":[[[-80,41],[-79,41],[-79,42],[-80,42],[-80,41]]]},'
                  '"properties":{"@type":"relation","@id":1,"boundary":"protected_area","name":"Allegheny National Forest"}}')
        inside = ('\x1e{"type":"Feature","geometry":{"type":"Point","coordinates":[-79.5,41.5]},'
                  '"properties":{"@type":"node","@id":2,"tourism":"camp_site"}}')
        town = ('\x1e{"type":"Feature","geometry":{"type":"Point","coordinates":[-81.5,41.45]},'
                '"properties":{"@type":"node","@id":3,"tourism":"camp_site"}}')
        named = ('\x1e{"type":"Feature","geometry":{"type":"Point","coordinates":[-81.4,41.45]},'
                 '"properties":{"@type":"node","@id":4,"tourism":"camp_site","name":"FR 9 Dispersed Site"}}')
        camps = u.from_osm_files([self._write([forest, inside, town, named])])
        by_id = {c["id"]: c for c in camps}
        self.assertIn("osm-n2", by_id)
        self.assertEqual(by_id["osm-n2"]["land"], "Allegheny National Forest")
        self.assertNotIn("osm-n3", by_id)  # unnamed and not on public land
        self.assertIn("osm-n4", by_id)  # explicitly dispersed, kept anywhere

    def test_store_lots_and_private_dropped(self):
        pt = lambda i, lng, lat, tags: ('\x1e{"type":"Feature","geometry":{"type":"Point","coordinates":[%s,%s]},'
                                        '"properties":{"@type":"node","@id":%d,"tourism":"camp_site"%s}}' % (lng, lat, i, tags))
        lines = [pt(1, -99.0, 40.7, ',"name":"Cabelas Overnight","fee":"no"'),
                 pt(2, -81.2, 40.9, ',"name":"Cutty\'s Sunset","fee":"no"'),
                 pt(3, -104.2, 32.5, ',"name":"Avalon Reservoir","fee":"no","operator":"Bureau of Reclamation"')]
        camps = u.from_osm_files([self._write(lines)])
        self.assertEqual([c["id"] for c in camps], ["osm-n3"])

    def test_campground_sites_dropped(self):
        forest = ('\x1e{"type":"Feature","geometry":{"type":"Polygon","coordinates":[[[-80,41],[-79,41],[-79,42],[-80,42],[-80,41]]]},'
                  '"properties":{"@type":"relation","@id":1,"boundary":"protected_area","name":"Allegheny National Forest"}}')
        site = lambda i, lng, lat, extra="": ('\x1e{"type":"Feature","geometry":{"type":"Point","coordinates":[%s,%s]},'
                                             '"properties":{"@type":"node","@id":%d,"tourism":"camp_site"%s}}' % (lng, lat, i, extra))
        lines = [forest,
                 site(10, -79.5, 41.5), site(11, -79.5005, 41.5), site(12, -79.501, 41.5),  # three sites together
                 site(20, -79.3, 41.3),  # alone
                 site(30, -79.1, 41.1), site(31, -79.1, 41.102, ',"name":"Pine Campground","fee":"yes"')]
        camps = u.from_osm_files([self._write(lines)])
        self.assertEqual([c["id"] for c in camps if c["name"].startswith("Unnamed")], ["osm-n20"])

    def test_road_check(self):
        camps = [u.make_camp(f"c{i}", "x", 40 + i * 0.01, -80, tier, "osm") for i, tier in enumerate((3, 3, 1))]
        orig = u.fetch
        u.fetch = lambda url, **kw: json.dumps({"code": "Ok", "sources": [{"distance": 50}, {"distance": 2500}, {"distance": 9000}]}).encode()
        orig_sleep = u.time.sleep
        u.time.sleep = lambda s: None
        try:
            kept, note = u.road_check(camps, {1: 1e9, 2: 3000, 3: 800})
        finally:
            u.fetch = orig
            u.time.sleep = orig_sleep
        self.assertEqual([c["id"] for c in kept], ["c0", "c2"])
        self.assertEqual(kept[0]["road"], 50)
        self.assertIn("dropped 1", note)


class RouteSpotsTest(unittest.TestCase):
    def test_spacing_and_club_reach(self):
        # a 20 km east-west road at 40N; spots every 3 km starting 0.5 km in
        path = [[-105.0, 40.0], [-105.0 + 20 / 85.0, 40.0]]
        pts = u.route_spots([path], lambda lat, lng: True)
        self.assertEqual(len(pts), 7)
        self.assertEqual(u.route_spots([path], lambda lat, lng: False), [])

    def test_season_from_dates(self):
        self.assertEqual(u.season_from_dates("05/15-10/31"), "May 15 – Oct 31")
        self.assertEqual(u.season_from_dates("01/01-12/31"), "Year-round")
        self.assertEqual(u.season_from_dates(""), "")


class CarryOverTest(unittest.TestCase):
    def test_missing_region_keeps_previous_osm_camps(self):
        import tempfile
        line = ('\x1e{"type":"Feature","geometry":{"type":"Point","coordinates":[-79.5,41.5]},'
                '"properties":{"@type":"node","@id":1,"tourism":"camp_site","name":"Dispersed site"}}')
        with tempfile.NamedTemporaryFile("w", suffix=".geojsonseq", delete=False) as fh:
            fh.write(line)
        prev = [u.make_camp("osm-n9", "West spot", 35.06, -106.37, 2, "osm"),   # region not extracted: kept
                u.make_camp("osm-n8", "East old", 41.7, -79.3, 2, "osm"),     # covered by the new extract: replaced
                u.make_camp("fs-1", "USFS", 35.0, -106.0, 1, "usfs")]         # other sources are rebuilt anyway
        camps = u.from_osm_files([fh.name], prev)
        self.assertEqual(sorted(c["id"] for c in camps), ["osm-n1", "osm-n9"])
