# Headless Blender AI Viewport (Android + BYOK + MCP + Cloudflare Tunnel)

Pure AI-controlled 3D creation workspace for Android (`arm64-v8a`), powered by **Headless Blender** (`WITH_HEADLESS=ON`), a **minimal 3D Viewport-only Android UI**, **BYOK (Bring Your Own Key)** LLM agent loop, an embedded **MCP (Model Context Protocol)** server, and **Cloudflare Tunnel (`cloudflared`)** for remote AI control over free domains or `*.trycloudflare.com`.

## Repository Background (Verified Upstream Ports)

This project builds on community Android ports of Blender 5.x:
- **[simfeo/blender](https://github.com/simfeo/blender)** (`android` branch) — native `arm64-v8a` port using NDK r30, prebuilt `lib/android_arm64`, `platform_android.cmake`, and `android_features_{common,lite,full}.cmake`.
- **[Wanderson-Magalhaes/blender_for_android](https://github.com/Wanderson-Magalhaes/blender_for_android)** (`main` branch) — active fork adding dependency cross-compile recipes (`build_files/android/deps/build.sh`), Turnip/Adreno support, and build guides.

In upstream `simfeo/blender`, `build_apk.sh` already uses `-DWITH_HEADLESS=ON` for `host_tools`, while the Android target itself forces `WITH_GHOST_SDL`, `WITH_GHOST_ANDROID`, `creator_android.cc`, and `libblender.so`. Our `blender-patch/` unlocks `ANDROID + WITH_HEADLESS=ON` to produce a standalone headless `arm64-v8a` Blender binary (`libblender_cli.so` in `jniLibs` for Android W^X execution, or `blender` for Termux/Linux).

## Project Structure

- [`blender-patch/`](blender-patch/) — Git patch for `simfeo/blender` (`android` branch), headless CMake profile (`android_features_headless.cmake`), and `build_headless_android.sh`.
- [`android-app/`](android-app/) — Kotlin / Jetpack Compose Android app featuring:
  - **Viewport-only UI**: Fullscreen interactive 3D viewport (Three.js GLB viewer + optional Cycles/Workbench PNG render overlay) with a compact floating AI prompt bar.
  - **BYOK AI Agent**: Supports Gemini, OpenAI, Anthropic, and any OpenAI-compatible API key/base URL with multi-step tool calling.
  - **Embedded MCP Server**: HTTP JSON-RPC (`POST /mcp`, Bearer-token protected) running in a Foreground Service.
  - **Cloudflare Tunnel Manager**: Supports zero-config free Quick Tunnels (`*.trycloudflare.com`) and Named Tunnels with free/custom domains (DuckDNS / EU.org / Cloudflare DNS).
- [`mcp-bridge/`](mcp-bridge/) — Portable Python MCP + Headless Blender server (`mcp_blender_server.py`) implementing the exact same MCP tool schema so you can run/test immediately on Windows/Linux/Termux with Blender 5.3 before cross-compiling the NDK binary.

## Quick Start (Test Locally Today with Blender 5.3)

```powershell
cd mcp-bridge
python mcp_blender_server.py --port 8765 --token dev-secret
```

Then run the end-to-end test:

```powershell
python test_mcp_e2e.py
```

See [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) and [`docs/CLOUDFLARE_TUNNEL_AND_MCP.md`](docs/CLOUDFLARE_TUNNEL_AND_MCP.md) for full details.
