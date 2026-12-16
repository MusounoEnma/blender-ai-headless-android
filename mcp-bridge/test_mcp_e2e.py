#!/usr/bin/env python3
"""
End-to-end automated verification of the Headless Blender MCP Server:
1. Starts mcp_blender_server.py on an ephemeral local port
2. Verifies /health and auth enforcement (401 without token)
3. Calls MCP `initialize`, `tools/list`, `reset_scene`, `execute_bpy_script`, `get_scene_info`, `render_preview`
4. Verifies `viewport.glb` and `preview.png` are generated and served via HTTP GET
"""

from __future__ import annotations

import json
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def http_req(url: str, method: str = "GET", data: dict | None = None, token: str | None = None):
    body = json.dumps(data).encode("utf-8") if data is not None else None
    headers = {}
    if data is not None:
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, data=body, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=120) as resp:
        return resp.status, resp.read()


def main() -> None:
    port = free_port()
    token = "test-secret-123"
    ws = Path(__file__).resolve().parent / ".test_workspace"
    if ws.exists():
        shutil.rmtree(ws)

    server_py = Path(__file__).resolve().parent / "mcp_blender_server.py"
    proc = subprocess.Popen(
        [sys.executable, str(server_py), "--port", str(port), "--token", token, "--workspace", str(ws)],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )

    base = f"http://127.0.0.1:{port}"
    try:
        # Wait for server
        for _ in range(30):
            try:
                status, raw = http_req(f"{base}/health")
                if status == 200:
                    print("[1/6] /health OK:", raw.decode())
                    break
            except Exception:
                time.sleep(0.2)
        else:
            raise RuntimeError("Server did not start in time")

        # Auth check
        try:
            http_req(f"{base}/mcp", method="POST", data={"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
            raise AssertionError("Expected 401 without Bearer token")
        except urllib.error.HTTPError as err:
            assert err.code == 401, f"Expected 401, got {err.code}"
            print("[2/6] Bearer auth enforcement OK (401 on missing token)")

        # Initialize & tools/list
        _, raw_init = http_req(f"{base}/mcp", "POST", {"jsonrpc": "2.0", "id": 1, "method": "initialize"}, token)
        init_res = json.loads(raw_init)
        assert init_res["result"]["serverInfo"]["name"] == "blender-headless-bridge"
        assert "SKILL.md" in init_res["result"].get("instructions", "")

        _, raw_tools = http_req(f"{base}/mcp", "POST", {"jsonrpc": "2.0", "id": 2, "method": "tools/list"}, token)
        tool_names = [t["name"] for t in json.loads(raw_tools)["result"]["tools"]]
        assert set(tool_names) == {
            "get_blender_skill",
            "execute_bpy_script",
            "get_scene_info",
            "render_preview",
            "reset_scene",
        }
        _, raw_skill = http_req(
            f"{base}/mcp",
            "POST",
            {"jsonrpc": "2.0", "id": 21, "method": "tools/call", "params": {"name": "get_blender_skill", "arguments": {}}},
            token,
        )
        assert "Principled BSDF" in json.loads(raw_skill)["result"]["content"][0]["text"]
        _, raw_res = http_req(
            f"{base}/mcp",
            "POST",
            {"jsonrpc": "2.0", "id": 22, "method": "resources/read", "params": {"uri": "blender://skill/SKILL.md"}},
            token,
        )
        assert "Headless Blender" in json.loads(raw_res)["result"]["contents"][0]["text"]
        _, raw_recipes = http_req(
            f"{base}/mcp",
            "POST",
            {"jsonrpc": "2.0", "id": 221, "method": "resources/read", "params": {"uri": "blender://skill/modeling-recipes"}},
            token,
        )
        assert "lathe_profile" in json.loads(raw_recipes)["result"]["contents"][0]["text"]
        _, raw_prompt = http_req(
            f"{base}/mcp",
            "POST",
            {"jsonrpc": "2.0", "id": 23, "method": "prompts/get", "params": {"name": "headless_blender_skill"}},
            token,
        )
        assert "Principled BSDF" in json.loads(raw_prompt)["result"]["messages"][0]["content"]["text"]
        print("[3/6] MCP initialize + tools/list + SKILL.md (tool/resource/prompt) OK:", tool_names)

        # Reset scene
        _, raw_reset = http_req(
            f"{base}/mcp",
            "POST",
            {"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {"name": "reset_scene", "arguments": {}}},
            token,
        )
        reset_payload = json.loads(json.loads(raw_reset)["result"]["content"][0]["text"])
        assert reset_payload["success"] is True, reset_payload
        print("[4/6] reset_scene OK")

        # Execute bpy script using bundled ai_helpers (lathe + loop_cut + PBR 5.3 + qa_report)
        bpy_script = """
import ai_helpers as AI
AI.clear_scene()
cup = AI.lathe_profile(
    "AI_Goblet",
    [(0.0, 0.0), (0.55, 0.0), (0.14, 0.25), (0.12, 0.75), (0.65, 1.35), (0.58, 1.35), (0.05, 0.80)],
    segments=24,
    mat=AI.mat_metal("AI_Gold", (0.95, 0.78, 0.25), roughness=0.22),
)
AI.loop_cut(cup, 'Z', 1.0)
import bpy
bpy.ops.mesh.primitive_cylinder_add(vertices=8, radius=1.2, depth=0.3, location=(0, 0, -0.15))
ped = bpy.context.active_object
ped.name = "AI_Neon_Tower"
AI.assign_mat(ped, AI.mat_neon("NeonMat", (0.1, 0.7, 1.0), strength=2.0))
AI.bevel_edges(ped, width=0.02, segments=2)
"""
        _, raw_exec = http_req(
            f"{base}/mcp",
            "POST",
            {
                "jsonrpc": "2.0",
                "id": 4,
                "method": "tools/call",
                "params": {"name": "execute_bpy_script", "arguments": {"script": bpy_script, "export_glb": True}},
            },
            token,
        )
        exec_payload = json.loads(json.loads(raw_exec)["result"]["content"][0]["text"])
        assert exec_payload["success"] is True, exec_payload
        assert exec_payload["scene_summary"].get("total_triangles", 0) > 0, exec_payload["scene_summary"]
        assert exec_payload["scene_summary"].get("qa_warnings", []) == [], exec_payload["scene_summary"]
        names = [o["name"] for o in exec_payload["scene_summary"]["objects"]]
        assert "AI_Neon_Tower" in names and "AI_Goblet" in names, names
        print("[5/6] execute_bpy_script (with ai_helpers + QA) OK; tris:", exec_payload["scene_summary"]["total_triangles"], "objects:", names)

        # Verify /scene.glb is served
        status_glb, glb_bytes = http_req(f"{base}/scene.glb")
        assert status_glb == 200 and glb_bytes[:4] == b"glTF", f"Invalid GLB header: {glb_bytes[:16]!r}"
        print(f"[6/6] /scene.glb served OK ({len(glb_bytes)} bytes, valid glTF binary header)")

        # Render preview check
        _, raw_render = http_req(
            f"{base}/mcp",
            "POST",
            {"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {"name": "render_preview", "arguments": {"samples": 4}}},
            token,
        )
        render_payload = json.loads(json.loads(raw_render)["result"]["content"][0]["text"])
        assert render_payload["success"] is True, render_payload
        status_png, png_bytes = http_req(f"{base}/preview.png")
        assert status_png == 200 and png_bytes[:8] == b"\x89PNG\r\n\x1a\n"
        print(f"[BONUS] /preview.png rendered & served OK ({len(png_bytes)} bytes, valid PNG)")
    finally:
        proc.terminate()
        proc.wait(timeout=5)
        if ws.exists():
            shutil.rmtree(ws, ignore_errors=True)


if __name__ == "__main__":
    main()
