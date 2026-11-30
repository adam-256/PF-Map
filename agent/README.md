# Cloud Wandering agent server

The Cloud Wandering planner as tools for AI agents. Describe a trip in your own words to Claude, Grok,
OpenClaw or any MCP-capable agent; the agent turns your taste and constraints into an *intent*, and the
server turns the intent into a route: where to wake up each day, which walks fit the morning light, the
Planet Fitness shower after them, work blocks in the delivery peaks, the drive, and a legal drive-in
camp every night. Then it puts the trip on a calendar.

**The two layers.** The server is the deterministic layer. It certifies every location: places come from
OpenStreetMap and Wikidata, camps from USFS, BLM and OpenStreetMap, and clubs from three independent
lists. The agent is the semantic layer: it listens, weighs taste, explains and revises. It never invents a
place. To change a plan, the agent edits the intent and composes again.

## Get it

Download `cloud-wandering-agent.jar` from the [latest release](https://github.com/adam-256/pf-map/releases/latest)
(or the `preview` release for this branch). It needs Java 17+. It ships with the club, camp and places
catalogs and refreshes them weekly into `~/.cloud-wandering`.

```bash
java -jar cloud-wandering-agent.jar tools                 # list the tools
java -jar cloud-wandering-agent.jar call compose_trip @examples/binghamton-southwest.json
```

To check that an MCP client sees it, use the official MCP Inspector:

```bash
npx @modelcontextprotocol/inspector --cli java -jar cloud-wandering-agent.jar mcp --method tools/list
```

## Tools

| Tool | What it does |
|---|---|
| `subjects` | The taste vocabulary: rocks, summit, quarry, gorge, waterfall, moss (moss/lichen/fungi), fields, vista, wetland, caves, history |
| `explore` | The broad step: regions ranked by what a day there is worth for a taste, with drive time, club and camps |
| `geocode` | Town or address to coordinates |
| `find_places` | Ranked places near a point, along a path, or by name; must-see vs hidden gem, and why |
| `find_camps` / `find_gyms` | Drive-in dispersed camps (with the nearest Planet Fitness), and clubs |
| `drive_time`, `sun_times`, `weather` | Drive minutes (router or estimate); golden/blue hour; forecast with a moss/lichen/fungi read |
| `compose_trip` | Intent to a day-by-day, timed plan; weighs recreation blocks against moving on |
| `get_trip`, `export_calendar` | Re-read a trip; write the "Cloud Wandering" calendar (.ics file, subscribable feed, events JSON) |
| `plan_trip` | The original long A-to-B planner (stops, stay days, daily limits) |
| `import_camps` | Your own camp spots from a GPX, KML or CSV export (e.g. iOverlander); kept on your server |

## Claude (Desktop or Code)

```bash
claude mcp add cloud-wandering -- java -jar /path/to/cloud-wandering-agent.jar mcp
```

Claude Desktop: in `claude_desktop_config.json`:

```json
{ "mcpServers": { "cloud-wandering": { "command": "java", "args": ["-jar", "/path/to/cloud-wandering-agent.jar", "mcp"] } } }
```

## OpenClaw

As a local stdio server:

```bash
openclaw mcp add cloud-wandering --command java --arg -jar --arg /path/to/cloud-wandering-agent.jar --arg mcp
# or: openclaw mcp set cloud-wandering '{"command":"java","args":["-jar","/path/to/cloud-wandering-agent.jar","mcp"],"requestTimeoutMs":120000}'
openclaw mcp doctor cloud-wandering --probe
```

Or, if the server runs elsewhere (see *Hosting*), as streamable HTTP in `~/.openclaw/openclaw.json`:

```json5
{
  mcp: {
    servers: {
      "cloud-wandering": {
        url: "https://your.host/mcp",
        transport: "streamable-http",
        requestTimeoutMs: 120000,          // composing with router-checked drives can take a minute
        headers: { Authorization: "Bearer <CW_TOKEN>" },
      },
    },
  },
}
```

Then copy `skills/cloud-wandering/` into `~/.openclaw/skills/` (or your workspace's `skills/`). The skill
teaches the agent the taste-to-intent workflow.

## Grok (xAI API, remote MCP)

Grok calls MCP servers from xAI's side, so the server must be reachable on the public internet (see
*Hosting*). With the xAI Python SDK:

```python
from xai_sdk import Client
from xai_sdk.chat import user
from xai_sdk.tools import mcp

client = Client()
chat = client.chat.create(
    model="grok-4.3",  # any current Grok model with tool use
    tools=[mcp(server_url="https://your.host/mcp", server_label="cloud_wandering", authorization="<CW_TOKEN>")],
)
chat.append(user("I'm driving southwest over a few days through Pennsylvania from Binghamton, NY..."))
print(chat.sample().content)
```

`extra_headers={"X-Api-Key": "<CW_TOKEN>"}` works too, as does `?key=<CW_TOKEN>` on the URL.

## Other agents (REST / OpenAPI)

`serve` also answers `POST /api/{tool}` with the tool's JSON arguments, and describes every tool at
`GET /openapi.json`. That covers custom GPT actions and plain HTTP agents.

## Hosting

```bash
java -jar cloud-wandering-agent.jar serve --port 8787                       # local only, no token needed
CW_TOKEN=$(openssl rand -hex 16) java -jar cloud-wandering-agent.jar serve \
  --host 0.0.0.0 --public-url https://your.host                            # reachable from outside
```

To put it on the internet, either:

- run a tunnel to the local port (Cloudflare Tunnel, Tailscale Funnel or ngrok), or
- deploy the `Dockerfile` here (Fly.io, Render, a VPS) with `CW_TOKEN` and `CW_PUBLIC_URL` set and a
  volume on `/data`.

The server refuses to listen beyond localhost without a token.

## Calendars

`export_calendar` keeps a named calendar (default **Cloud Wandering**). Each trip you export is added to
it, and re-exporting a trip replaces it. There are three ways to get it into Google Calendar:

- **Subscribe** (public server): Google Calendar → Other calendars → *From URL* → the `feedUrl` it returns.
  The feed updates as you re-plan; Google re-reads it every few hours.
- **Import**: Google Calendar → Settings → *Import & export* → the `.ics` file → choose your "Cloud Wandering" calendar.
- **Agent with calendar access**: the result includes every event as JSON (local and UTC times, place,
  coordinates). An agent with its own Google Calendar tool can write them directly.

The phone app has **Add to calendar** too. It writes straight into a calendar synced from Google, with no
keys or sign-in.

## Data and caches

`~/.cloud-wandering` (or `--home` / `CW_HOME`) holds the downloaded catalogs, the router cache, cached
OpenStreetMap and Wikidata answers, composed trips (`trips/`) and calendars (`calendars/`). Environment
variables:

| Variable | Effect |
|---|---|
| `CW_TOKEN` | Required bearer token for `serve` (and `X-Api-Key`, `?key=`) |
| `CW_PUBLIC_URL` | Base URL used in calendar feed links and OpenAPI |
| `CW_DATA_BRANCH` | Read data from a branch's `data/` folder (previews) |
| `CW_LIVE_PLACES=0` | Don't query OpenStreetMap live where the catalog has nothing |
| `CW_NO_REFRESH=1` | Don't refresh the catalogs at startup |
