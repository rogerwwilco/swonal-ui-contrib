# Server-Only Docker Setup Guide (`server-app`)

`swonal-ui` runs **100% standalone** on your rooted Tonal V1 tablet by default. Deploying `server-app` on an always-on home server, NAS, Raspberry Pi, or VPS is **optional**, and gives you:

- **24/7 MCP Agent Endpoints** (`/mcp/sse` and `/mcp`) so AI assistants (Claude Desktop, Cursor, etc.) can inspect your strength history and queue workouts even while the Tonal is asleep.
- **Bidirectional Kiosk Sync** (`/api/sync/*` and `/ws/sync`) for multi-device web access (`http://<SERVER_IP>:3000`) and live telemetry relay.
- **Persistent SQLite Storage + Automatic Rotating Backups** in `/data/backups`.
- **Centralized Home Assistant MQTT Auto-Discovery** and webhooks.

> **Hardware safety note:** `docker-compose.server.yml` runs **only `server-app`** with zero `tonal-daemon` or motor hardware dependencies. Motor control and `<5ms` emergency `WEIGHT OFF` always remain local on the Tonal V1 tablet, and the Kiosk continues working offline if this server restarts or goes unreachable.

## Web UI Preview (`SWONAL_SERVER_MODE=sync-hub`)

The Docker image runs in **`sync-hub` mode** by default (`SWONAL_SERVER_MODE=sync-hub`), presenting a focused, always-on **Sync & MCP Hub** on port `3000` with **no local motor/kiosk controls**:

- **Sync & MCP Hub (`/`)** — Always-available synced **History & PRs**, per-user **Workouts / Routines** (with Queue for Kiosk), and **Swocial** feed, even while the Tonal is turned off.
- **History & PRs (`/history`)** — Full-width progression analytics, personal records, and session history per lifter.
- **Server Settings (`/settings`)** — Synced household profiles & routines, Swocial friends, **MCP Server** endpoints/snippets, Network/HA event bus, and Security/Backups (kiosk-only controls like live weight, music, calibration, and AI Voice Coach are hidden).

| Sync & MCP Hub (`/`) | History & PRs (`/history`) | Server Settings (`/settings`) |
| :---: | :---: | :---: |
| <img src="screenshots/server_docker_companion.png" alt="Swonal Sync & MCP Hub Web UI" width="220" /> | <img src="screenshots/server_docker_history.png" alt="Swonal Server History & PRs Web UI" width="360" /> | <img src="screenshots/server_docker_settings.png" alt="Swonal Server Settings Web UI" width="360" /> |

---

## 1. Start the Server with Docker Compose

From the repository root (or any folder containing [`docker-compose.server.yml`](../docker-compose.server.yml)):

```bash
# Optional: copy .env.example to .env if you want to set a passcode, API token, or MQTT broker
cp .env.example .env

# Pull the pre-built image and start server-app in the background
docker compose -f docker-compose.server.yml up -d
```

Verify the container is healthy and responding:

```bash
docker compose -f docker-compose.server.yml ps
curl -s http://localhost:3000/api/health
```

You should see a JSON response with `"status":"ok"` (it is normal for `"daemonConnected":false` in server-only mode — your Tonal Kiosk connects to the server over `/ws/sync`).

### Published Container Images & Architectures

Multi-architecture images (`linux/amd64` and `linux/arm64` for x86 servers, Raspberry Pi, Apple Silicon, and ARM NAS hosts) are automatically built and published to GitHub Container Registry (GHCR) by [`.github/workflows/release.yml`](../.github/workflows/release.yml):

| Tag | Description |
| --- | --- |
| `ghcr.io/brombomb/swonal-ui:latest` | Newest stable release (or updated explicitly via manual `workflow_dispatch` with `publish_latest=true`) |
| `ghcr.io/brombomb/swonal-ui:X.Y.Z` | Pinned semantic version (e.g. `2.20.0`) |
| `ghcr.io/brombomb/swonal-ui:X.Y` / `:X` | Rolling minor / major version tags |
| `ghcr.io/brombomb/swonal-ui:sha-<commit>` | Immutable commit-SHA tag |

### Updating the Container

```bash
docker compose -f docker-compose.server.yml pull
docker compose -f docker-compose.server.yml up -d
```

### Data Persistence & Backups

The `swonal-data` volume is mounted at `/data` inside the container and stores:

- `/data/swonal.db` — SQLite database (auto-migrated and seeded on first boot)
- `/data/backups/` — Automated daily rotating SQLite backups (`SWONAL_BACKUP_DIR`)
- `/data/media/` — Optional self-hosted exercise form media (`MEDIA_DIR`)

If you prefer a host directory instead of a Docker named volume, replace `swonal-data:/data` in `docker-compose.server.yml` with a bind mount such as `./swonal-data:/data`.

### Restoring a Kiosk from the Server

A cloud restore uses the server's `serverTimeMs` snapshot watermark for the next
delta pull. The kiosk's clock is used only to display when the restore completed;
it does not decide which server changes to request. This keeps writes made after
the snapshot available even when the kiosk clock is ahead of the server.

Restore responses with an omitted, null, or negative watermark resume from zero
for a full reconciliation. The restore payload remains version 1, and local JSON
backups can continue to omit the optional watermark.

### Building from Local Source (Optional)

By default, `docker-compose.server.yml` pulls `ghcr.io/brombomb/swonal-ui:latest`. To build locally from a git checkout instead, comment out `image:` and uncomment the `build:` block in `docker-compose.server.yml` (requires Docker Compose v2.17+ for `additional_contexts`), then run:

```bash
docker compose -f docker-compose.server.yml up -d --build
```

---

## 2. Pair the Tonal Kiosk

Once `http://<SERVER_IP>:3000` is reachable on your network:

1. On the Tonal wall display, open **Application Settings → Cloud & Home Server Sync** *(also accessible via **Menu → Standalone & Home Server Sync**)*.
2. Switch the mode from **Standalone (Offline-First)** to **Home / Cloud Server Sync**.
3. Enter your server URL:
   ```text
   http://<SERVER_IP>:3000
   ```
   *(Or your HTTPS reverse-proxy URL if exposing remotely.)*
4. If you configured `SWONAL_AUTH_PASSCODE` and `SWONAL_API_TOKEN` in `.env`, enter the matching **API Token** in the Kiosk sync settings.
5. Save and trigger a sync. Your Kiosk will now sync lifters, routines, completed sessions, PRs, and queued MCP workouts over `/api/sync/*` and `/ws/sync` — and seamlessly continue offline if the server is temporarily unavailable.

---

## 3. Attach MCP Clients (Claude Desktop, Cursor, etc.)

`server-app` exposes two built-in HTTP MCP endpoints:

- **SSE endpoint:** `http://<SERVER_IP>:3000/mcp/sse`
- **Streamable HTTP endpoint (2025-03-26 spec):** `http://<SERVER_IP>:3000/mcp`

Workouts queued via `queue_workout_for_session` while your Tonal is asleep are stored on the server and automatically pushed to the Kiosk the next time it wakes.

### Cursor (`~/.cursor/mcp.json` or `.cursor/mcp.json`)

```json
{
  "mcpServers": {
    "swonal": {
      "url": "http://<SERVER_IP>:3000/mcp/sse"
    }
  }
}
```

If you enabled passcode authentication (`SWONAL_AUTH_PASSCODE` + `SWONAL_API_TOKEN`), pass the token in an HTTP header:

```json
{
  "mcpServers": {
    "swonal": {
      "url": "http://<SERVER_IP>:3000/mcp/sse",
      "headers": {
        "Authorization": "Bearer <YOUR_SWONAL_API_TOKEN>"
      }
    }
  }
}
```

### Claude Desktop (`claude_desktop_config.json`)

Use `mcp-remote` (via `npx`) to bridge Claude Desktop to the server's SSE endpoint:

```json
{
  "mcpServers": {
    "swonal": {
      "command": "npx",
      "args": [
        "-y",
        "mcp-remote",
        "http://<SERVER_IP>:3000/mcp/sse"
      ]
    }
  }
}
```

If authentication is enabled, pass the bearer header via `mcp-remote`:

```json
{
  "mcpServers": {
    "swonal": {
      "command": "npx",
      "args": [
        "-y",
        "mcp-remote",
        "http://<SERVER_IP>:3000/mcp/sse",
        "--header",
        "Authorization: Bearer <YOUR_SWONAL_API_TOKEN>"
      ]
    }
  }
}
```

---

## 4. Optional Environment Variables

Set any of these in a `.env` file next to `docker-compose.server.yml` before running `docker compose -f docker-compose.server.yml up -d`:

| Variable | Default | Purpose |
| --- | --- | --- |
| `SWONAL_PORT` | `3000` | Host port mapped to container port `3000`. |
| `PUBLIC_URL` | *(empty)* | External base URL (e.g. `https://swonal.example.com`) for CORS allowlisting, Companion QR codes, and OAuth callbacks. |
| `SWONAL_AUTH_PASSCODE` | *(empty)* | Locks the web UI, REST API, and MCP endpoints behind a passcode. |
| `SWONAL_API_TOKEN` | *(empty)* | Bearer token (`Authorization: Bearer <token>`) for Kiosk Sync and MCP clients when passcode lock is enabled. |
| `SWONAL_SESSION_SECRET` | *(empty)* | Secret used to sign browser session cookies (recommended when `SWONAL_AUTH_PASSCODE` is set). |
| `MQTT_BROKER_URL` | *(empty)* | Home Assistant MQTT broker URL (e.g. `mqtt://192.168.1.50:1883`) for auto-discovery sensors. |
| `MQTT_TOPIC_PREFIX` | `swonal` | Base MQTT topic prefix. |
| `MQTT_USERNAME` / `MQTT_PASSWORD` | *(empty)* | Optional MQTT broker credentials. |
| `HA_WEBHOOK_URL` / `HA_WEBHOOK_TOKEN` | *(empty)* | Optional Home Assistant outbound webhook endpoint and token. |
| `HA_URL` / `HA_TOKEN` | *(empty)* | Optional Home Assistant Core REST API URL and long-lived access token. |
