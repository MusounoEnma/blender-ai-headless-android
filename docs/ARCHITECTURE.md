# Architecture: Headless Blender AI Viewport for Android

## 1. Design Philosophy

Traditional Blender on mobile packs hundreds of tiny desktop panels onto a phone screen. Here, **Blender runs completely headless** (`-b`, `WITH_HEADLESS=ON`):
- **No Blender UI, no GHOST windowing, no SDL3, no `NativeActivity`**.
- The Android app renders **only the 3D Viewport** (`.glb` scene exported automatically after every AI mutation, plus on-demand Cycles/EEVEE/Workbench render previews).
- **100% AI-driven**: scenes are built, modified, lit, shaded, and exported via `bpy` Python tool calls from either:
  1. **In-app BYOK Agent** (Gemini / OpenAI / Anthropic / OpenRouter / custom endpoint), or
  2. **External AI Clients via MCP** (Claude Desktop, Cursor, Antigravity, Gemini CLI, etc.) connected through a **Cloudflare Tunnel**.

## 2. Data Flow

```
+-------------------------------------------------------------+
| Android App (Viewport-Only UI)                              |
|                                                             |
|  [Prompt Bar (BYOK)] ---> [ByokAiAgent] --+                 |
|                                           v                 |
|  [3D Viewport (WebGL/GLB + Render Overlay)]                 |
|        ^                                  |                 |
|        | reload scene.glb / preview.png   v                 |
|  [BlenderEngine] <--- [McpServer :8765] <--- [McpService]   |
|        |                    ^                               |
|        v                    | HTTP JSON-RPC + Bearer Auth   |
|  libblender_cli.so          |                               |
|  (WITH_HEADLESS=ON)   [CloudflareTunnelManager]             |
+-----------------------------|-------------------------------+
                              |
                              v
                cloudflared (libcloudflared.so)
                              |
          +-------------------+-------------------+
          |                                       |
   Quick Tunnel (Free)                  Named Tunnel (Free/Custom Domain)
   https://xxx.trycloudflare.com        https://mcp.yourdomain.eu.org
```

## 3. Why `libblender_cli.so` + `libcloudflared.so` in `jniLibs`?

Android 10+ (API 29+) enforces W^X / SELinux `execute_no_trans` restrictions: an app **cannot** `execve()` binaries stored in `context.filesDir`. However, when native ELF executables for `arm64-v8a` are packaged in `app/src/main/jniLibs/arm64-v8a/` with `lib*.so` names and `android:extractNativeLibs="true"`, Android extracts them into `context.applicationInfo.nativeLibraryDir` where `ProcessBuilder` can execute them cleanly without root or Termux.

## 4. Headless Blender Patch Summary (`simfeo/blender`)

In `simfeo/blender` (`android` branch), three places lock Android into GUI APK mode:
1. `CMakeLists.txt`:
   - Forces `WITH_GHOST_SDL=ON` and `WITH_GHOST_ANDROID=ON` whenever `ANDROID` is true.
   - Always includes `platform_android_gradle.cmake`.
2. `source/creator/CMakeLists.txt`:
   - `elseif(ANDROID)` unconditionally adds `creator_android.cc` and builds `add_library(blender SHARED ...)`.
3. `source/creator/creator.cc`:
   - `#ifdef __ANDROID__` renames `main()` to `creator_main()`.

With `blender-patch/patches/simfeo_blender_headless.patch` applied, passing `-DWITH_HEADLESS=ON` skips `GHOST_SystemAndroid`/SDL/Gradle, keeps standard `main()`, and compiles a pure headless `arm64-v8a` CLI binary.
