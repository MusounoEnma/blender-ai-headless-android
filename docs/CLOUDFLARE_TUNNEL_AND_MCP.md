# MCP Server & Cloudflare Tunnel Setup (Free Domain / Quick Tunnel)

## 1. MCP Endpoint Specification

The embedded server (both in `android-app` and `mcp-bridge`) exposes:

- `GET /health` — Public health check (`{"status":"ok","engine":"blender-headless"}`)
- `POST /mcp` — MCP JSON-RPC 2.0 endpoint (requires `Authorization: Bearer <TOKEN>`)
- `GET /scene.glb` — Current exported viewport glTF binary
- `GET /preview.png` — Latest rendered preview image

Supported MCP methods:
- `initialize`
- `notifications/initialized`
- `tools/list`
- `tools/call`

### Exposed MCP Tools
1. `execute_bpy_script` — Runs Python (`bpy`) inside headless Blender against the persistent `scene.blend`, then auto-exports `viewport.glb` and returns stdout/stderr + scene stats.
2. `get_scene_info` — Inspects objects, collections, materials, cameras, lights, and bounding boxes.
3. `render_preview` — Renders a PNG preview (Workbench / EEVEE / Cycles CPU) from the active camera.
4. `reset_scene` — Clears the workspace to a clean studio/empty scene and re-exports `viewport.glb`.

---

## 2. Option A: Zero-Cost Quick Tunnel (No Domain Needed)

Run `cloudflared` pointing at the local MCP port (`8765`):

```bash
cloudflared tunnel --url http://127.0.0.1:8765
```

Cloudflare assigns an instant HTTPS URL such as:
`https://random-words-here.trycloudflare.com`

Your MCP endpoint for any external AI client is:
`https://random-words-here.trycloudflare.com/mcp`

---

## 3. Option B: Free Domain + Persistent Named Tunnel

If you want a **fixed URL** (so your MCP client config never changes):

### Step 1: Get a Free Domain on Cloudflare DNS
- **Free subdomain options**: `eu.org` (free domain), `dpdns.org` / `us.kg` (free DNS-capable domains), or a cheap/free domain delegated to **Cloudflare Nameservers** (Cloudflare Free plan DNS + Zero Trust Tunnel are free).
- Alternatively, if you have a domain already on Cloudflare DNS, create a subdomain like `blender-mcp.yourdomain.com`.

### Step 2: Create a Named Tunnel in Cloudflare Zero Trust Dashboard
1. Open **Cloudflare Zero Trust -> Networks -> Tunnels -> Create a Tunnel**.
2. Choose **Cloudflared**, name it e.g. `android-blender-mcp`.
3. Add a **Public Hostname**:
   - Subdomain: `blender-mcp`
   - Domain: `yourdomain.com`
   - Service Type: `HTTP`
   - URL: `127.0.0.1:8765`
4. Copy the **Tunnel Token** (`eyJhIjoi...`).

### Step 3: Paste Token into the App (or CLI)
In the Android app's **MCP & Tunnel** drawer:
- Paste the **Tunnel Token** and **Custom Hostname** (`https://blender-mcp.yourdomain.com/mcp`), OR leave blank for Quick Tunnel.
- Set a strong **MCP Bearer Token**.

### Step 4: Connect from Any MCP Client
Example MCP client JSON config:

```json
{
  "mcpServers": {
    "android-blender-headless": {
      "url": "https://blender-mcp.yourdomain.com/mcp",
      "headers": {
        "Authorization": "Bearer YOUR_MCP_BEARER_TOKEN"
      }
    }
  }
}
```
