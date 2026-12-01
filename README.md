# Cloud Wandering

A road-trip planner for people who live out of their car for a while: every night at a drive-in dispersed camp, every morning at a Planet Fitness, and the day spent on places picked for your taste. It started as **PF Map**, a map of every Planet Fitness, and that map is still the home screen.

There are three ways in:

- **The Android app**, with the club map, the trip planner, calendar export and an on-device **companion** (see [Companion](#companion)). **Download:** [`pf-map.apk`](https://github.com/adam-256/pf-map/releases/download/latest/pf-map.apk). Open it on your phone and allow installs from your browser when Android asks.
- **Your AI agent** (Claude, Grok, OpenClaw or anything that speaks MCP or OpenAPI). Describe a trip in your own words, and the agent turns your taste into an intent and the intent into a timed, calendar-ready route. See [AI engine](#ai-engine).
- **The command line**: `java -jar cloud-wandering-agent.jar call compose_trip @intent.json`.

## Companion

**Companion** on the map opens a travel companion that runs entirely on the phone. It uses Google's **Gemma 4 E4B** (or the lighter E2B on phones with less memory) through the LiteRT-LM runtime, on the GPU, downloaded once from Hugging Face. Conversations and memory never leave the phone, and it works without signal.

It is modeled on [OpenClaw](https://docs.openclaw.ai)'s persistent agents, adapting its MIT-licensed workspace templates:

- **Memory as plain files you can read and edit**: `SOUL.md` (its persona), `IDENTITY.md` (the name you give it on the first chat), `USER.md` (who you are, as directives such as "Prefer…" or "Never…"), `MEMORY.md` (durable facts) and a daily note for each day.
- **Searching before asking.** `memory_search` is a keyword search over all of these files.
- **No silent forgetting.** Before old turns are summarized it saves anything durable. Overnight, while charging, it consolidates the week's notes into long-term memory ("dreaming").
- **Getting to know you in a way that changes plans.** Rate a place 1–5 and the taste weights the planner uses shift; places you disliked are avoided.
- **Same tools as the external agents.** It plans through `find_places`, `explore`, `compose_trip`, `find_camps` and the rest.
- **Check-ins.** It sends a morning brief (light, walks, shower, camp) and an evening check-in that asks how the walks went.

*What it knows* shows everything: edit any file, move taste sliders, read the daily notes, or erase it all.

## AI engine

Agents work with you from broad wishes ("the rockiest places", "moss and fungi for macro", "I don't hike for the exercise") to a structured *intent*: taste weights, must-sees, dates, daily drive limit, weekly work hours, shower rules and whole recreation days. The engine turns that intent into a route:

1. It ranks places along the way for your taste: rock formations, gorges, waterfalls, mossy old growth, meadows, overlooks and old quarries, from a weekly OpenStreetMap + Wikidata catalog. Each one is marked as a well-known must-see or a hidden gem.
2. It clusters the best places into morning areas. It then picks where to wake up each day with a dynamic program that respects the drive limit, includes every must-see, and weighs any recreation block (e.g. "Monday and Tuesday off if one area is rich enough") against moving on.
3. The trip planner below picks a legal drive-in camp near each next morning's area and a Planet Fitness within reach.
4. It times each day:
   - walks in golden hour;
   - the shower after them;
   - paid work in the lunch and dinner delivery peaks, spread to meet the weekly total;
   - the drive in the afternoon lull.

   It notes the forecast with a moss/lichen/fungi read: recent rain wakes fungi.
5. It writes everything to a **Cloud Wandering** calendar. Agents get an `.ics` file, a subscribable feed and event JSON. The app has *Add to calendar*, which writes into a calendar synced from Google.

The engine certifies every place, camp and club: the agent explains and revises, but never invents a location. Setup for each agent is in [agent/README.md](agent/README.md); [agent/examples/binghamton-southwest.json](agent/examples/binghamton-southwest.json) shows a spoken request turned into an intent.

## Features

- **The map.** Every U.S. club is on a vector map from OpenFreeMap (OpenStreetMap data). Pins are grouped into clusters, and tapping a cluster zooms in on it.
- **Club details.** Tapping a pin opens a sheet with the club's address, phone number, hours, distance from you, a link to the club page and a share button.
- **Google rating and reviews.** The sheet shows the club's star rating, review count and up to 5 recent reviews, fetched from Google Places API (New). A button opens the full list in Google Maps.
- **Navigation.**
  - **Navigate with Google Maps** starts turn-by-turn directions right away.
  - **Navigate with another app…** opens Android's app picker, which lists Waze, OsmAnd, Organic Maps, HERE and any other installed navigation app.
- **Search.** You can search by city, state (code or full name), ZIP or street. Results are sorted nearest-first once your location is known.
- **My location and nearest club.** One button centers the map on you, and a second jumps straight to the closest club.
- **Trip planner.** Plans a multi-week road trip in which every morning starts at a Planet Fitness and every night ends at a drive-in dispersed camp, within a daily driving limit, and lets you change any part of it. See [Trip planner](#trip-planner).
- **Add a missing club.** Long-press any spot on the map to add a Planet Fitness the public data lacks. It stays on your phone, shows on the map, and the trip planner uses it.
- **Club list updates on every startup.** The app shows its saved list right away, then downloads a small manifest of about 200 bytes. It fetches the full list only when the content hash has changed, and then tells you how many clubs were added or removed. Offline, it keeps using the saved list.

## Trip planner

Tap **Trip planner** on the map to plan a road trip in which **every morning starts at a Planet Fitness** (a workout and a shower) and **every night ends at a drive-in dispersed camping area**, with a hard cap on daily driving. It opens on the trip it was built for: Syracuse, NY → Albuquerque, NM → Derry, NH in 39 days, with no more than 6 hours of driving per day. The outbound leg takes the spare days and the return is as quick as the limit allows.

Everything can be changed, and each change re-plans the trip straight away:

- **Destinations.** Add, remove, reorder or replace stops by searching for any place or club. Each stop is either passed through or stayed at for some days, with camps within a radius you set.
- **Timeline.** You set the start date and trip length. Each leg is set to *Fill* (takes the leftover days), *Fastest* (the fewest days the limit allows) or *Fixed* (exactly N days).
- **Rules.** You set the most driving per day, the farthest the morning club can be from camp, and the most nights in a row at one camp. You can pad router times for fuel, food and slow forest roads. You can also limit camps to confirmed dispersed sites, and choose a pace: *new camp daily*, *balanced* or *linger*.
- **Individual days.** Tap a day to see its club (with hours) and its camp, and to:
  - open that day's whole drive in Google Maps;
  - swap the camp or club for a ranked alternative ("+12 min");
  - pin the day, or mark a place as never to use;
  - *Keep days 1–N*, which freezes what you've done so far and re-plans only what's ahead.
- **Undo/redo** for every edit. **Share** sends the itinerary as text with map links.
- **Add to calendar** writes the trip into a calendar on the phone: a summary for each day plus timed club visits, drives and camps. A calendar named *Cloud Wandering* is listed first. If it's one you made on calendar.google.com, it syncs to Google by itself. The app can also create a phone-only calendar or share an `.ics` file. Adding again replaces the earlier copy.

**Camp filters** (each a switch under *Edit trip → Rules*, all on by default):

- **Car can reach the site.** The car drives to the site itself, rather than parking and walking. Sites more than about 60 m from a drivable road, or mapped as walk-in, are dropped.
- **Sleeping in a vehicle allowed.** The managing agency must allow camping in a car or van.
- **Free sites only.** For example, Pennsylvania state forest roadside sites cost $10–15 a night, so they are dropped.

A filter only accepts sites the data vouches for, so a site whose rules aren't known is left out. The editor shows how many camps pass.

If the rules can't all be met, the planner still produces the closest plan. A *Things to check* list then names each problem day and offers a one-tap fix, such as adding a day to that leg or allowing a longer drive to the morning club.

### How it plans

The planner runs on the phone. It treats the whole timeline as one optimization over *(night, camp, nights in a row)*:

- **Rule for each day:** start at last night's camp, go to a Planet Fitness within the morning limit, visit any stop due that day, then end at tonight's camp, all within the daily limit.
- **What it minimizes:** a cost that grows faster than linearly with each day's driving, so drives come out even, plus small costs for moving camp and for less certain sites.

It first plans with distance-based estimates. It then sends every drive in the plan to the [OSRM](https://project-osrm.org/) public router in a few batched requests, feeds the real times back (exact pairs, plus a recalibrated estimate for the rest) and plans again until the plan stops changing. Router results are cached on the phone, so later edits only route what's new. Offline, it plans from estimates and marks those times with ≈.

### Where the camp data comes from

[`scripts/update_camps.py`](scripts/update_camps.py) builds `data/camps.json` every week (workflow **Update camp list**, published to the `camps-data` release, which the app polls). It uses only open sources:

1. **U.S. Forest Service** recreation opportunities with the *Dispersed Camping* activity (public domain). These are tier 1. Their seasons are normalized, and the app warns when a night falls outside one.
2. **OpenStreetMap** camp sites (ODbL), read from Geofabrik's regional extracts with osmium. Sites tagged or named as dispersed or informal are tier 2. Tier 3, which *Confirmed dispersed sites only* leaves out, covers two kinds of site:
   - free primitive sites with no hookups or showers;
   - unnamed, unpriced spots with no facilities, kept only when they lie on public land and aren't one site of a developed campground.

   Public land means national forests, grasslands, BLM land, state forests and wildlife areas, taken from OSM protected-area boundaries. Hike-in, boat-in, backcountry, private, group-only, reservation-only and paid sites are dropped.
3. **BLM designated roads** (public domain). From BLM's Ground Transportation Linear Features data, the roads each field office's travel management plan designates for public motorized use, on routes entirely on BLM land and rated for 2WD/4WD-low (or unrated). The script places a spot about every 3 km along each road, keeps one per ~10 km area, and only those within reach of a Planet Fitness. BLM allows dispersed camping on most of its land for up to 14 days, usually within about 300 ft of a designated route. Tier 3.
4. **National forest roads open to passenger cars** (public domain). From the national Motor Vehicle Use Map data, Forest Service roads at maintenance level 3+ (suitable for cars), sampled the same way. Most forests allow dispersed camping along them unless posted. The national data doesn't include each forest's camping-corridor markings, so the app tells you to check that forest's MVUM. Tier 3.
5. **State agencies** (public data):
   - **Pennsylvania DCNR**: the state forests' designated *motorized* campsites, which are official drive-in sites (tier 1). A state forest camping permit is required.
   - **New York DEC**: primitive campsites on state land, kept only when they sit within 200 m of a drivable road (tier 2). Stays of up to 3 nights need no permit.

   Pennsylvania's State Game Lands are excluded, since camping is banned there.
6. **Drive-in check.** Each site is snapped to the nearest road a car can route on with OSRM. Tier-3 sites more than 800 m from such a road, and tier-2 sites more than 3 km away, are dropped. Spots on BLM and forest roads may sit up to 5 km down their own dirt road. The app shows the distance when the last stretch is likely a dirt track.

The workflow **Plan default trip** plans the default trip in CI against the current data, checks every drive with the router, and commits [`data/default-trip.json`](data/default-trip.json). The app seeds its route cache from that file, so the first plan opens with real drive times.

Dispersed camping rules vary by forest and season, so always check local orders, fire restrictions and road closures before you go.

**Your own spots.** In *Edit trip → Your own camp spots* you can import a GPX, KML or CSV file, such as places from your own iOverlander, Campendium or Google My Maps account. The spots stay on your phone and the planner treats them as confirmed. iOverlander's terms allow personal, non-commercial use of its content but forbid scraping and redistribution, so its sites aren't in the shared camp list.

### Left out on purpose

- **Weather forecasts.** Forecasts are only useful about a week out, and the planner already avoids camps outside their published season.
- **Fuel-cost calculator.** It would need more inputs, and the trip totals already give the miles.
- **Several saved trips.** Undo/redo and *Reset* cover trying variations without a trip list.
- **Dragging points on the map.** On a phone, a ranked list of alternatives with the time each one costs is faster and more precise.

## Where the club data comes from

planetfitness.com/clubs is behind a Cloudflare bot wall, so the app doesn't scrape it. Instead, [`scripts/update_clubs.py`](scripts/update_clubs.py) builds `data/clubs.json` from open datasets that already track the official club pages:

1. **[All the Places](https://www.alltheplaces.xyz/)** (CC0) is the main source. Its `planet_fitness_us` spider crawls planetfitness.com/clubs every week. Cloudflare cuts those crawls short, so they reach only about 1,900 clubs, even with the script merging the last ten weeks of runs.
2. **[Overture Maps](https://overturemaps.org/) places** (CDLA-Permissive-2.0) fill most of the gap, adding about 1,000 clubs, Cortland, NY among them. Overture merges Meta and Microsoft place data and tags each chain location with its brand's Wikidata id. The script reads the latest release's GeoParquet straight from Overture's public S3 bucket, and only the row groups that cover the Americas.
3. **OpenStreetMap** (ODbL) adds the few that are left: every U.S. feature tagged `brand:wikidata=Q7201095`.

A club from a later source counts as one the list already has when it shares the club-page id, lies within 600 m, or lies within 2 km in the same town without a conflicting street number. This stops the same gym appearing twice, for example as "Oswego" and "City of Oswego". If a club is still missing, long-press its spot on the map to add it on your phone.

The script refuses to publish a list that is suspiciously small (fewer than 1,800 clubs).

| Workflow | When it runs | What it does |
|---|---|---|
| **Update club list** (`update-clubs.yml`) | Daily, and on demand | Rebuilds `data/clubs.json` and commits it if it changed. On the default branch it also publishes it to the `clubs-data` release, which the app polls. |
| **Build APK** (`build-apk.yml`) | Every push, and after each club-list update | Runs the unit tests and builds a signed release APK with the current snapshot bundled in. A default-branch build publishes it to the `latest` release. Any other branch publishes to the `preview` pre-release (`pf-map-preview.apk`), and that build reads data from its own branch. A feature branch therefore never overwrites the app everyone installs, and the daily rebuild never overwrites the preview. |

On every startup the app checks these sources in order:

1. The `clubs-data` release asset.
2. `data/clubs.json` on the default branch.
3. All the Places directly, but only if the saved data is missing or more than 45 days old.

## Google reviews setup (optional)

Google only provides reviews through the Places API, and that needs an API key:

1. In Google Cloud Console, enable **Places API (New)** and create an API key. Restrict the key to that API, and ideally to the app's package `com.pfmap.app` and its signing certificate.
2. Add the key in one of these places:
   - **On the phone:** paste it under ⚙ Settings → *Places API key*. The key is stored only on that device.
   - **At build time:** add a repository secret named `PLACES_API_KEY`. The key is then built into the APK. The APK is public, so restrict the key.

Without a key, the **Open reviews in Google Maps** button still takes you to the club's reviews.

## Building locally

You need JDK 17 or newer and the Android SDK (platform 36):

```bash
./gradlew :core:test :agent:test testDebugUnitTest assembleRelease   # → app/build/outputs/apk/release/app-release.apk
./gradlew :agent:fatJar                          # → agent/build/libs/cloud-wandering-agent.jar
python3 scripts/update_clubs.py --out-dir data   # refresh the bundled club list
python3 scripts/update_camps.py --out-dir data   # refresh the bundled camp list
python3 -m unittest discover -s scripts          # data-script tests
```

### Signing

APKs are signed with the committed key `app/pfmap-shared.keystore`, so every CI build installs over the previous one without having to uninstall first. To sign with a private key instead, add these repository secrets:

- `RELEASE_KEYSTORE_BASE64`
- `RELEASE_KEYSTORE_PASSWORD`
- `RELEASE_KEY_ALIAS`
- `RELEASE_KEY_PASSWORD`

Switching keys means you have to uninstall the app once.

## Tech

Kotlin throughout, in three modules:

- **`core`**: the planning engine, plain JVM. It holds the trip planner, the composer, places and taste, sun and time zones, weather and iCalendar.
- **`app`**: Android. Jetpack Compose with Material 3, and MapLibre Native Android 11 with GeoJSON clustering. Minimum Android version is 7.0 (API 24).
- **`agent`**: the MCP/REST server, built on the JDK's own HTTP server.

The only library beyond those is kotlinx.serialization.

Places data: © OpenStreetMap contributors (ODbL), via Geofabrik. Fame and descriptions come from Wikidata (CC0). Weather is from Open-Meteo, and solar times use the NOAA equations.

Not affiliated with or endorsed by Planet Fitness. Map © OpenFreeMap © OpenStreetMap contributors.
