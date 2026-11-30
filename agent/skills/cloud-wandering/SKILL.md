---
name: cloud-wandering
description: Plan wandering road trips that sleep at drive-in dispersed camps, shower at Planet Fitness, fit paid work (DoorDash) around the day, and route through places picked for the traveller's taste (rocks, gorges, moss and fungi, meadows...). Use when someone wants a road trip, car-camping route, natural areas or hidden gems along a drive, or a trip on their calendar.
---

# Cloud Wandering

Tools come from the `cloud-wandering` MCP server. Work from broad wishes to an intent, then a route.

## 1. Taste first
Call `subjects`, then turn what they say into `taste.likes` weights (-1..1):

| They say | Weights |
|---|---|
| "the rockiest places", boulders, ledges | rocks 1, summit 0.6–0.8, quarry 0.8 |
| fungi, lichen, moss, macro photography | moss 1 (wetland 0.3 for bogs) |
| walking through fields | fields 0.7–0.9 |
| along gorges | gorge 0.9 (waterfall 0.5) |
| "not hiking just for exercise" | lowEffort: true |
| hidden gems over famous spots | gems 0.6–0.8 |

Places they *love* (e.g. Mount Monadnock, Settlement Quarry Preserve) describe taste; they aren't destinations unless asked.
Name words that delight go in `taste.keywords` (rocks, ledges, hemlock, glen).

When they only know the mood ("somewhere rocky and mossy, a few hours southwest"), call `explore` from their
start with that taste and offer the top regions: those become the heading, the end, or the recreation-day area.

## 2. Frame
- `geocode` the start (and end, if any). Without an end, set `heading` ("southwest").
- `startDate`, `days` ("a few days" ≈ 4–5), `maxDriveMin` (short on work days: 120–180).
- Work: `work.weeklyHours` (e.g. 35 for DoorDash); the composer spreads it across the week and puts it in the lunch and dinner peaks.
- Showers: default after the morning walk. Whole recreation days go in `recBlocks`
  (e.g. `{days:[MON,TUE], shower:"evening_last_day", maxDetourMin:40}`: one evening shower on Tuesday,
  or Monday and Wednesday mornings if the nearest club is too far).
- A place they named: `find_places(name="Bilger's Rocks")`, then put its id in `mustSee`.

## 3. Compose, show, refine
`compose_trip(intent)`. Present the plan as returned: every place, camp and club comes from the catalogs.
Never add places or coordinates of your own. To change something, change the intent (taste, mustSee,
avoid, overrides, days) and compose again. Say which recreation option was chosen and why.

## 4. Calendar
`export_calendar(tripId)` writes the "Cloud Wandering" calendar (.ics file, and a subscribable feed when the
server is public). If you have your own Google Calendar tool, you can also add the returned `events`.

Remind them to check closures, fire restrictions and posted camping rules.
