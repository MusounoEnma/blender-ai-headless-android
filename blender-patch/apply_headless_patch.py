#!/usr/bin/env python3
"""
Apply Headless Android patches cleanly to a `simfeo/blender` (branch: android) checkout.
Idempotent and independent of minor line-number shifts.
"""

from __future__ import annotations

import sys
from pathlib import Path


def replace_once(repo: Path, rel_path: str, old: str, new: str) -> None:
    p = repo / rel_path
    txt = p.read_text(encoding="utf-8")
    if new in txt:
        print(f"[patch] Already applied: {rel_path} -> {new.splitlines()[0]}")
        return
    if old not in txt:
        raise RuntimeError(f"[patch] Target snippet not found in {rel_path}:\n{old[:200]}")
    p.write_text(txt.replace(old, new, 1), encoding="utf-8")
    print(f"[patch] Patched: {rel_path} -> {new.splitlines()[0]}")


def main() -> None:
    if len(sys.argv) < 2:
        raise SystemExit("Usage: apply_headless_patch.py /path/to/simfeo-blender")
    repo = Path(sys.argv[1]).resolve()

    # 1. Root CMakeLists.txt: avoid forcing SDL / GHOST_ANDROID / Gradle APK when WITH_HEADLESS=ON
    replace_once(
        repo,
        "CMakeLists.txt",
        "if(ANDROID)\n  # Currently SDL is the only supported GHOST backend for Android, unconditionally enable.",
        "if(ANDROID AND NOT WITH_HEADLESS)\n  # Currently SDL is the only supported GHOST backend for Android, unconditionally enable.",
    )
    replace_once(
        repo,
        "CMakeLists.txt",
        'if(ANDROID)\n  option(WITH_GHOST_ANDROID "Enable building Blender against the Android native windowing APIs" ON)',
        'if(ANDROID AND NOT WITH_HEADLESS)\n  option(WITH_GHOST_ANDROID "Enable building Blender against the Android native windowing APIs" ON)',
    )
    replace_once(
        repo,
        "CMakeLists.txt",
        "set_and_warn_incompatible(WITH_HEADLESS WITH_GHOST_SDL OFF)",
        "set_and_warn_incompatible(WITH_HEADLESS WITH_GHOST_SDL OFF)\nif(ANDROID)\n  set_and_warn_incompatible(WITH_HEADLESS WITH_GHOST_ANDROID OFF)\nendif()",
    )
    replace_once(
        repo,
        "CMakeLists.txt",
        "if(ANDROID)\n  include(build_files/cmake/platform/platform_android_gradle.cmake)\nendif()",
        "if(ANDROID AND NOT WITH_HEADLESS)\n  include(build_files/cmake/platform/platform_android_gradle.cmake)\nendif()",
    )

    # 2. platform_android.cmake: skip Vulkan/GHOST_ANDROID in headless mode, and link -llog for draw_gpu_context.cc
    replace_once(
        repo,
        "build_files/cmake/platform/platform_android.cmake",
        """# Vulkan surface from the NDK sysroot.
set(WITH_VULKAN_BACKEND ON)
set(WITH_GHOST_ANDROID ON)
# Global so creator.cc (GHOST_android_launch) and the GHOST backend agree.
add_definitions(-DWITH_GHOST_ANDROID)
# volk must load the Android surface entrypoint (vkCreateAndroidSurfaceKHR).
add_definitions(-DVK_USE_PLATFORM_ANDROID_KHR)

include(${CMAKE_CURRENT_LIST_DIR}/platform_android_adrenotools.cmake)""",
        """if(NOT WITH_HEADLESS)
  # Vulkan surface from the NDK sysroot.
  set(WITH_VULKAN_BACKEND ON)
  set(WITH_GHOST_ANDROID ON)
  # Global so creator.cc (GHOST_android_launch) and the GHOST backend agree.
  add_definitions(-DWITH_GHOST_ANDROID)
  # volk must load the Android surface entrypoint (vkCreateAndroidSurfaceKHR).
  add_definitions(-DVK_USE_PLATFORM_ANDROID_KHR)
  include(${CMAKE_CURRENT_LIST_DIR}/platform_android_adrenotools.cmake)
else()
  set(WITH_GHOST_ANDROID OFF)
  set(WITH_VULKAN_BACKEND OFF CACHE BOOL "" FORCE)
  list(APPEND PLATFORM_LINKLIBS -llog)
  string(APPEND CMAKE_EXE_LINKER_FLAGS " -pie -llog")
  string(APPEND CMAKE_SHARED_LINKER_FLAGS " -llog")
  message(STATUS "Android: building WITH_HEADLESS=ON PIE CLI binary")
endif()""",
    )

    # 3. wm_operators.cc: guard GHOST_android_open_url when building WITH_HEADLESS
    replace_once(
        repo,
        "source/blender/windowmanager/intern/wm_operators.cc",
        """extern "C" bool GHOST_android_open_url(const char *url);

static wmOperatorStatus wm_platform_url_open_exec(bContext * /*C*/, wmOperator *op)
{
  const std::string url = RNA_string_get(op->ptr, "url");
  const bool success = !url.empty() && GHOST_android_open_url(url.c_str());""",
        """#ifndef WITH_HEADLESS
extern "C" bool GHOST_android_open_url(const char *url);
#endif

static wmOperatorStatus wm_platform_url_open_exec(bContext * /*C*/, wmOperator *op)
{
  const std::string url = RNA_string_get(op->ptr, "url");
#ifndef WITH_HEADLESS
  const bool success = !url.empty() && GHOST_android_open_url(url.c_str());
#else
  const bool success = !url.empty() && false;
#endif""",
    )

    # 4. source/creator/CMakeLists.txt & creator.cc: build CLI executable `blender` with standard main()
    replace_once(
        repo,
        "source/creator/CMakeLists.txt",
        "elseif(ANDROID)\n  list(APPEND SRC\n    creator_android.cc",
        "elseif(ANDROID AND NOT WITH_HEADLESS)\n  list(APPEND SRC\n    creator_android.cc",
    )
    replace_once(
        repo,
        "source/creator/creator.cc",
        "#ifdef __ANDROID__\n/* On Android, the creator entry point is defined in creator_android.cc",
        "#if defined(__ANDROID__) && !defined(WITH_HEADLESS)\n/* On Android, the creator entry point is defined in creator_android.cc",
    )

    # 5. platform_unix.cmake: never append -no-pie on Android (linker64 requires ET_DYN / PIE)
    replace_once(
        repo,
        "build_files/cmake/platform/platform_unix.cmake",
        "if(WITH_INSTALL_PORTABLE)\n  string(APPEND CMAKE_EXE_LINKER_FLAGS \" -no-pie\")\nendif()",
        "if(WITH_INSTALL_PORTABLE AND NOT ANDROID)\n  string(APPEND CMAKE_EXE_LINKER_FLAGS \" -no-pie\")\nendif()",
    )


if __name__ == "__main__":
    main()
