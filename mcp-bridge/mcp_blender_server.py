#!/usr/bin/env python3
"""
Headless Blender MCP Server + Live 3D Viewport Bridge.

Implements the exact same MCP HTTP JSON-RPC 2.0 protocol and endpoints as the
Android app (`McpServer.kt`), using a local headless Blender binary (`blender -b`).
Works on Windows, Linux, macOS, and Termux/Android, and optionally spawns
`cloudflared` for instant `*.trycloudflare.com` or Named Tunnel (free domain).
"""

from __future__ import annotations

import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import threading
import urllib.parse


DEFAULT_BLENDER_PATHS = [
    os.environ.get("BLENDER_BIN", ""),
    shutil.which("blender") or "",
    r"C:\Program Files\Blender Foundation\Blender 5.3\blender.exe",
    r"C:\Program Files\Blender Foundation\Blender 5.0\blender.exe",
    r"C:\Program Files\Blender Foundation\Blender 4.3\blender.exe",
]


def find_blender_bin(explicit: str | None = None) -> str:
    if explicit and Path(explicit).exists():
        return explicit
    for p in DEFAULT_BLENDER_PATHS:
        if p and Path(p).exists():
            return p
    raise FileNotFoundError(
        "Blender executable not found. Pass --blender-bin or set BLENDER_BIN."
    )


class HeadlessBlenderRunner:
    def __init__(self, blender_bin: str, workspace_dir: Path) -> None:
        self.blender_bin = blender_bin
        self.workspace_dir = workspace_dir
        self.workspace_dir.mkdir(parents=True, exist_ok=True)
        self.blend_file = self.workspace_dir / "scene.blend"
        self.glb_file = self.workspace_dir / "viewport.glb"
        self.render_file = self.workspace_dir / "preview.png"
        self.summary_file = self.workspace_dir / "scene_summary.json"
        self._lock = threading.Lock()

    def _wrap_script(self, user_script: str, export_glb: bool, render_preview: bool) -> str:
        blend_p = str(self.blend_file).replace("\\", "\\\\")
        glb_p = str(self.glb_file).replace("\\", "\\\\")
        render_p = str(self.render_file).replace("\\", "\\\\")
        summary_p = str(self.summary_file).replace("\\", "\\\\")

        return f"""import bpy, json

# --- AI / User Script ---
{user_script}
# ------------------------

bpy.ops.wm.save_as_mainfile(filepath="{blend_p}")

if {export_glb!r}:
    bpy.ops.export_scene.gltf(
        filepath="{glb_p}",
        export_format='GLB',
        export_apply=True,
        export_lights=True,
    )

if {render_preview!r}:
    scene = bpy.context.scene
    try:
        scene.render.engine = 'CYCLES'
        scene.cycles.device = 'CPU'
        scene.cycles.use_denoising = False
    except Exception:
        scene.render.engine = 'BLENDER_WORKBENCH'
    scene.render.use_compositing = False
    scene.render.filepath = "{render_p}"
    scene.render.resolution_x = 768
    scene.render.resolution_y = 512
    bpy.ops.render.render(write_still=True)

summary = {{
    "objects": [
        {{
            "name": o.name,
            "type": o.type,
            "location": [round(float(v), 3) for v in o.location],
            "dimensions": [round(float(v), 3) for v in o.dimensions],
        }}
        for o in bpy.context.scene.objects
    ],
    "object_count": len(bpy.context.scene.objects),
}}
with open("{summary_p}", "w", encoding="utf-8") as f:
    json.dump(summary, f)
"""

    def _run(self, wrapped_py: str) -> dict:
        with self._lock:
            step_py = self.workspace_dir / "run_step.py"
            step_py.write_text(wrapped_py, encoding="utf-8")

            cmd = [self.blender_bin, "-b"]
            if sys.platform == "win32":
                cmd.extend(["--gpu-backend", "opengl"])
            if self.blend_file.exists():
                cmd.append(str(self.blend_file))
            cmd.extend(["--python-exit-code", "1", "--python", str(step_py)])

            proc = subprocess.run(
                cmd,
                cwd=str(self.workspace_dir),
                capture_output=True,
                text=True,
                timeout=180,
            )
            summary = {}
            if self.summary_file.exists():
                try:
                    summary = json.loads(self.summary_file.read_text(encoding="utf-8"))
                except json.JSONDecodeError:
                    summary = {}

            return {
                "success": proc.returncode == 0,
                "stdout": proc.stdout[-3000:],
                "stderr": proc.stderr[-3000:],
                "scene_summary": summary,
                "glb_exists": self.glb_file.exists(),
                "render_exists": self.render_file.exists(),
            }

    def execute_bpy_script(self, script: str, export_glb: bool = True) -> dict:
        return self._run(self._wrap_script(script, export_glb=export_glb, render_preview=False))

    def get_scene_info(self) -> dict:
        return self._run(self._wrap_script("# inspect only", export_glb=False, render_preview=False))

    def render_preview(self, samples: int = 16) -> dict:
        script = f"""
scene = bpy.context.scene
if hasattr(scene, 'cycles'):
    scene.cycles.samples = {int(samples)}
if scene.camera is None:
    bpy.ops.object.camera_add(location=(5.0, -5.0, 3.5))
    cam = bpy.context.active_object
    cam.rotation_euler = (1.1, 0.0, 0.785)
    scene.camera = cam
"""
        return self._run(self._wrap_script(script, export_glb=False, render_preview=True))

    def reset_scene(self) -> dict:
        if self.blend_file.exists():
            self.blend_file.unlink()
        script = """
bpy.ops.wm.read_factory_settings(use_empty=True)
bpy.ops.object.light_add(type='SUN', location=(4.0, 4.0, 8.0))
bpy.ops.object.camera_add(location=(5.0, -5.0, 3.5))
cam = bpy.context.active_object
cam.rotation_euler = (1.1, 0.0, 0.785)
bpy.context.scene.camera = cam
"""
        return self._run(self._wrap_script(script, export_glb=True, render_preview=False))


SKILL_PATH = Path(__file__).resolve().parent / "SKILL.md"


def load_skill_markdown() -> str:
    if SKILL_PATH.exists():
        return SKILL_PATH.read_text(encoding="utf-8")
    return (
        "# Headless Blender 5.3 AI Viewport — Skill Manual\n"
        "Use `execute_bpy_script(script, export_glb=True)` with Principled BSDF materials "
        "and zero GUI operators.\n"
    )


TOOL_DEFINITIONS = [
    {
        "name": "get_blender_skill",
        "description": "Read SKILL.md manual for Headless Blender 5.3 operations, Blender 5.x API rules, Principled BSDF sockets, and viewport workflow.",
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "execute_bpy_script",
        "description": "Execute Python (bpy) code inside headless Blender to build or modify the 3D scene and export viewport.glb.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "script": {"type": "string", "description": "Python code using bpy/bmesh/mathutils."},
                "export_glb": {"type": "boolean", "default": True},
            },
            "required": ["script"],
        },
    },
    {
        "name": "get_scene_info",
        "description": "Inspect current objects, locations, and dimensions in the Blender scene.",
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "render_preview",
        "description": "Render a still PNG preview from the active camera using headless Blender.",
        "inputSchema": {
            "type": "object",
            "properties": {"samples": {"type": "integer", "default": 16}},
        },
    },
    {
        "name": "reset_scene",
        "description": "Clear the Blender scene back to a default empty studio with sun light and camera.",
        "inputSchema": {"type": "object", "properties": {}},
    },
]


def make_handler(runner: HeadlessBlenderRunner, bearer_token: str, viewport_html: Path):
    class McpHandler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args) -> None:
            sys.stderr.write(f"[mcp] {self.address_string()} - {format % args}\n")

        def _send(self, code: int, mime: str, body: bytes) -> None:
            self.send_response(code)
            self.send_header("Content-Type", mime)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Allow-Headers", "Content-Type, Authorization")
            self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            self.end_headers()
            if body:
                self.wfile.write(body)

        def do_OPTIONS(self) -> None:
            self._send(204, "text/plain", b"")

        def do_GET(self) -> None:
            path = urllib.parse.urlparse(self.path).path
            if path == "/" and viewport_html.exists():
                self._send(200, "text/html; charset=utf-8", viewport_html.read_bytes())
            elif path == "/health":
                payload = json.dumps({
                    "status": "ok",
                    "engine": "blender-headless-bridge",
                    "blender_bin": runner.blender_bin,
                }).encode("utf-8")
                self._send(200, "application/json", payload)
            elif path == "/scene.glb":
                if not runner.glb_file.exists():
                    self._send(404, "application/json", b'{"error":"scene.glb not generated yet"}')
                else:
                    self._send(200, "model/gltf-binary", runner.glb_file.read_bytes())
            elif path == "/preview.png":
                if not runner.render_file.exists():
                    self._send(404, "application/json", b'{"error":"preview.png not generated yet"}')
                else:
                    self._send(200, "image/png", runner.render_file.read_bytes())
            else:
                self._send(404, "application/json", b'{"error":"Not found"}')

        def do_POST(self) -> None:
            path = urllib.parse.urlparse(self.path).path
            if path != "/mcp":
                self._send(404, "application/json", b'{"error":"Not found"}')
                return

            if bearer_token:
                auth = self.headers.get("Authorization", "")
                if auth != f"Bearer {bearer_token}":
                    self._send(401, "application/json", b'{"error":"Unauthorized"}')
                    return

            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length).decode("utf-8")
            try:
                req = json.loads(raw)
            except json.JSONDecodeError as exc:
                err = {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": str(exc)}}
                self._send(200, "application/json", json.dumps(err).encode("utf-8"))
                return

            rpc_id = req.get("id")
            method = req.get("method", "")
            params = req.get("params") or {}

            if method == "initialize":
                resp = {
                    "jsonrpc": "2.0",
                    "id": rpc_id,
                    "result": {
                        "protocolVersion": "2024-11-05",
                        "capabilities": {"tools": {}, "resources": {}, "prompts": {}},
                        "serverInfo": {"name": "blender-headless-bridge", "version": "0.1.0"},
                        "instructions": (
                            "Headless Blender 5.3 AI Viewport MCP Server. Call `get_blender_skill` or read "
                            "`blender://skill/SKILL.md` first for Blender 5.x bpy rules, Principled BSDF "
                            "input names, and glTF viewport framing."
                        ),
                    },
                }
            elif method == "notifications/initialized":
                resp = {"jsonrpc": "2.0", "id": rpc_id, "result": {}}
            elif method == "tools/list":
                resp = {"jsonrpc": "2.0", "id": rpc_id, "result": {"tools": TOOL_DEFINITIONS}}
            elif method == "resources/list":
                resp = {
                    "jsonrpc": "2.0",
                    "id": rpc_id,
                    "result": {
                        "resources": [
                            {
                                "uri": "blender://skill/SKILL.md",
                                "name": "Headless Blender AI Skill Manual",
                                "description": "Operations manual, MCP tools, and Blender 5.x headless scripting rules.",
                                "mimeType": "text/markdown",
                            }
                        ]
                    },
                }
            elif method == "resources/read":
                uri = params.get("uri", "")
                if uri != "blender://skill/SKILL.md":
                    resp = {"jsonrpc": "2.0", "id": rpc_id, "error": {"code": -32602, "message": f"Unknown URI: {uri}"}}
                else:
                    resp = {
                        "jsonrpc": "2.0",
                        "id": rpc_id,
                        "result": {
                            "contents": [
                                {"uri": uri, "mimeType": "text/markdown", "text": load_skill_markdown()}
                            ]
                        },
                    }
            elif method == "prompts/list":
                resp = {
                    "jsonrpc": "2.0",
                    "id": rpc_id,
                    "result": {
                        "prompts": [
                            {
                                "name": "headless_blender_skill",
                                "description": "Load full Headless Blender 5.3 AI Viewport SKILL.md instructions.",
                                "arguments": [],
                            }
                        ]
                    },
                }
            elif method == "prompts/get":
                pname = params.get("name", "")
                if pname != "headless_blender_skill":
                    resp = {"jsonrpc": "2.0", "id": rpc_id, "error": {"code": -32602, "message": f"Unknown prompt: {pname}"}}
                else:
                    resp = {
                        "jsonrpc": "2.0",
                        "id": rpc_id,
                        "result": {
                            "description": "Headless Blender 5.3 AI Viewport SKILL.md",
                            "messages": [
                                {
                                    "role": "user",
                                    "content": {"type": "text", "text": load_skill_markdown()},
                                }
                            ],
                        },
                    }
            elif method == "tools/call":
                tool = params.get("name", "")
                args = params.get("arguments") or {}
                if tool == "get_blender_skill":
                    resp = {
                        "jsonrpc": "2.0",
                        "id": rpc_id,
                        "result": {
                            "content": [{"type": "text", "text": load_skill_markdown()}],
                            "isError": False,
                        },
                    }
                    self._send(200, "application/json", json.dumps(resp).encode("utf-8"))
                    return
                if tool == "execute_bpy_script":
                    res = runner.execute_bpy_script(args.get("script", ""), args.get("export_glb", True))
                elif tool == "get_scene_info":
                    res = runner.get_scene_info()
                elif tool == "render_preview":
                    res = runner.render_preview(int(args.get("samples", 16)))
                elif tool == "reset_scene":
                    res = runner.reset_scene()
                else:
                    resp = {
                        "jsonrpc": "2.0",
                        "id": rpc_id,
                        "error": {"code": -32601, "message": f"Unknown tool: {tool}"},
                    }
                    self._send(200, "application/json", json.dumps(resp).encode("utf-8"))
                    return

                resp = {
                    "jsonrpc": "2.0",
                    "id": rpc_id,
                    "result": {
                        "content": [{"type": "text", "text": json.dumps(res)}],
                        "isError": not res.get("success", False),
                    },
                }
            else:
                resp = {
                    "jsonrpc": "2.0",
                    "id": rpc_id,
                    "error": {"code": -32601, "message": f"Method not found: {method}"},
                }

            self._send(200, "application/json", json.dumps(resp).encode("utf-8"))

    return McpHandler


def maybe_start_cloudflared(port: int, tunnel_token: str) -> subprocess.Popen | None:
    bin_path = shutil.which("cloudflared")
    if not bin_path:
        print("[tunnel] cloudflared not found in PATH; skipping tunnel startup.")
        return None
    if tunnel_token:
        cmd = [bin_path, "tunnel", "--no-autoupdate", "run", "--token", tunnel_token]
    else:
        cmd = [bin_path, "tunnel", "--no-autoupdate", "--url", f"http://127.0.0.1:{port}"]
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)

    def _pump():
        assert proc.stdout is not None
        for line in proc.stdout:
            m = re.search(r"https://[a-zA-Z0-9.-]+\.trycloudflare\.com", line)
            if m:
                print(f"\n[tunnel] PUBLIC MCP URL: {m.group(0)}/mcp\n")

    threading.Thread(target=_pump, daemon=True).start()
    return proc


def main() -> None:
    parser = argparse.ArgumentParser(description="Headless Blender MCP Server + Viewport Bridge")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--token", default="blender-ai-secret", help="Bearer token for /mcp")
    parser.add_argument("--blender-bin", default=None)
    parser.add_argument("--workspace", default="./workspace")
    parser.add_argument("--tunnel", action="store_true", help="Also start cloudflared tunnel")
    parser.add_argument("--tunnel-token", default="", help="Optional Cloudflare Named Tunnel token")
    args = parser.parse_args()

    blender_bin = find_blender_bin(args.blender_bin)
    runner = HeadlessBlenderRunner(blender_bin, Path(args.workspace).resolve())
    viewport_html = Path(__file__).resolve().parent.parent / "android-app" / "app" / "src" / "main" / "assets" / "viewport" / "index.html"

    server = ThreadingHTTPServer((args.host, args.port), make_handler(runner, args.token, viewport_html))
    print(f"[mcp] Headless Blender: {blender_bin}")
    print(f"[mcp] Listening on http://{args.host}:{args.port}/mcp (Bearer token: {args.token})")
    print(f"[mcp] Browser Viewport: http://{args.host}:{args.port}/")

    tunnel_proc = maybe_start_cloudflared(args.port, args.tunnel_token) if (args.tunnel or args.tunnel_token) else None
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        if tunnel_proc:
            tunnel_proc.terminate()
        server.server_close()


if __name__ == "__main__":
    main()
