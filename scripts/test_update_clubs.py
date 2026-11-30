"""Offline tests for update_clubs.py (python3 -m unittest discover scripts)."""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(__file__))
import update_clubs as u  # noqa: E402


class UpdateClubsTest(unittest.TestCase):
    def test_parse_atp(self):
        clubs = u.parse_atp({"features": [
            {"geometry": {"type": "Point", "coordinates": [-73.98, 40.74]},
             "properties": {"ref": "1", "name": "Planet Fitness", "branch": "Midtown", "addr:state": "NY",
                            "addr:city": "New York", "phone": "12125550100", "addr:country": "US"}},
            {"geometry": {"type": "Point", "coordinates": [-79.38, 43.65]},
             "properties": {"ref": "2", "addr:state": "ON", "addr:country": "CA"}},
            {"geometry": None, "properties": {"ref": "3"}},
        ]})
        self.assertEqual(len(clubs), 1)
        self.assertEqual(clubs[0]["name"], "Planet Fitness Midtown")
        self.assertEqual(clubs[0]["phone"], "(212) 555-0100")

    def test_parse_overpass(self):
        clubs = u.parse_overpass({"elements": [
            {"type": "node", "id": 5, "lat": 41.88, "lon": -87.62, "tags": {"name": "Planet Fitness", "addr:state": "IL"}},
            {"type": "way", "id": 9, "center": {"lat": 33.75, "lon": -84.39}, "tags": {"name": "Planet Fitness"}},
            {"type": "relation", "id": 1, "tags": {}},
        ]})
        self.assertEqual([c["id"] for c in clubs], ["osm-n5", "osm-w9"])

    def test_build_is_stable_and_dedupes(self):
        a = {"id": "x", "name": "Planet Fitness A", "street": "", "city": "B", "state": "NY", "zip": "", "lat": 1, "lng": 2,
             "phone": "", "url": "", "hours": ""}
        richer = dict(a, street="1 Main St")
        full1, meta1 = u.build([a, richer], "s")
        full2, meta2 = u.build([richer], "s")
        self.assertEqual(full1["count"], 1)
        self.assertEqual(full1["clubs"][0]["street"], "1 Main St")
        self.assertEqual(meta1["version"], meta2["version"])

    def test_truncated_geojson_is_salvaged(self):
        raw = (b'{"type":"FeatureCollection","features":[\n'
               b'{"type":"Feature","geometry":{"type":"Point","coordinates":[-73.9,40.7]},"properties":{"ref":"a","addr:state":"NY"}},\n'
               b'{"type":"Feature","geometry":{"type":"Point","coordinates":[-74.0,40.8]},"properties":{"ref":"b","addr:state":"NY"}},\n'
               b'{"type":"Feature","geometry":{"type":"Po')
        self.assertEqual([c["id"] for c in u.parse_atp(u.load_geojson(raw))], ["a", "b"])

    def test_merge_runs_newest_wins(self):
        new = [{"id": "a", "v": 2}]
        old = [{"id": "a", "v": 1}, {"id": "b", "v": 1}]
        merged = {c["id"]: c["v"] for c in u.merge_runs([("2026-11", new), ("2026-10", old)])}
        self.assertEqual(merged, {"a": 2, "b": 1})

    def test_add_missing_skips_nearby(self):
        base = [{"id": "atp", "lat": 40.0, "lng": -75.0}]
        osm = [{"id": "near", "lat": 40.001, "lng": -75.001},  # ~140 m away -> duplicate
               {"id": "far", "lat": 40.05, "lng": -75.0}]      # ~5.5 km away -> new club
        self.assertEqual([c["id"] for c in u.add_missing(base, osm)], ["atp", "far"])

    def test_fill_addresses_reuses_previous(self):
        club = {"id": "osm-n1", "name": "Planet Fitness", "street": "", "city": "", "state": "", "zip": "",
                "lat": 38.9, "lng": -92.3}
        prev = {"osm-n1": dict(club, street="1 Main St", city="Columbia", state="MO", zip="65201")}
        self.assertEqual(u.fill_addresses([club], prev, limit=0), 0)
        self.assertEqual((club["city"], club["state"], club["name"]), ("Columbia", "MO", "Planet Fitness Columbia"))


if __name__ == "__main__":
    unittest.main()


class OvertureAndMergeTest(unittest.TestCase):
    def row(self, **kw):
        r = {"id": "abc123", "names": {"primary": "Planet Fitness"}, "brand": {"wikidata": "Q7201095", "names": {"primary": "Planet Fitness"}},
             "addresses": [{"freeform": "156-160 Clinton Ave", "locality": "Cortland", "region": "US-NY", "postcode": "13045", "country": "US"}],
             "bbox": {"ymin": 42.6082, "xmin": -76.1702}, "confidence": 0.99, "operating_status": "open",
             "websites": ["https://www.planetfitness.com/gyms/cortland-ny?utm_medium=organic"], "phones": ["+16077530220"]}
        r.update(kw)
        return r

    def test_overture_club(self):
        c = u.overture_club(self.row())
        self.assertEqual(c["id"], "https://www.planetfitness.com/gyms/cortland-ny")
        self.assertEqual((c["name"], c["city"], c["state"], c["street"]), ("Planet Fitness Cortland", "Cortland", "NY", "156-160 Clinton Ave"))
        self.assertEqual(c["phone"], "(607) 753-0220")

    def test_overture_rejects(self):
        self.assertIsNone(u.overture_club(self.row(operating_status="permanently_closed")))
        self.assertIsNone(u.overture_club(self.row(names={"primary": "Planet Fitness Corporate Headquarters"})))
        self.assertIsNone(u.overture_club(self.row(addresses=[{"country": "CA", "region": "ON"}])))
        self.assertIsNone(u.overture_club(self.row(brand={}, confidence=0.4)))  # name-only and unsure

    def test_same_club_across_sources(self):
        atp = {"id": "https://www.planetfitness.com/gyms/oswego-ny", "name": "Planet Fitness Oswego", "city": "Oswego",
               "street": "100 State Route 104", "lat": 43.4553, "lng": -76.5105}
        osm_far = {"id": "osm-w1", "name": "Planet Fitness City of Oswego", "city": "City of Oswego", "street": "",
                   "lat": 43.4553, "lng": -76.4950}  # ~1.25 km away, same town, no street number
        other_town = dict(osm_far, id="osm-w2", city="Fulton", name="Planet Fitness Fulton")
        self.assertTrue(u.same_club(atp, osm_far))
        self.assertFalse(u.same_club(atp, other_town))
        merged = u.add_missing([atp], [osm_far, other_town])
        self.assertEqual([c["id"] for c in merged], [atp["id"], "osm-w2"])
