# SPDX-License-Identifier: GPL-2.0-or-later
#
# HEADLESS AI VIEWPORT Android config — built on simfeo/blender's
# android_features_common.cmake.
# Keeps Python (bpy), glTF/mesh/image IO, OpenSubdiv, TBB, and optional Cycles
# CPU rendering while disabling all windowing/audio/desktop subsystems.

include(${CMAKE_CURRENT_LIST_DIR}/android_features_common.cmake)

# Pure headless: no windowing, no Vulkan swapchain, no audio.
set(WITH_HEADLESS ON CACHE BOOL "" FORCE)
set(WITH_GHOST_ANDROID OFF CACHE BOOL "" FORCE)
set(WITH_GHOST_SDL OFF CACHE BOOL "" FORCE)
set(WITH_VULKAN_BACKEND OFF CACHE BOOL "" FORCE)
set(WITH_OPENGL_BACKEND OFF CACHE BOOL "" FORCE)
set(WITH_AUDASPACE OFF CACHE BOOL "" FORCE)

# Fast/OOM-safe headless profile for mobile & 12GB RAM builds:
# Set WITH_CYCLES=ON if you also want CPU raytraced PNG renders on-device.
set(WITH_CYCLES OFF CACHE BOOL "" FORCE)
set(WITH_CYCLES_EMBREE OFF CACHE BOOL "" FORCE)
set(WITH_CODEC_FFMPEG OFF CACHE BOOL "" FORCE)
set(WITH_USD OFF CACHE BOOL "" FORCE)
set(WITH_MATERIALX OFF CACHE BOOL "" FORCE)
set(WITH_OPENVDB OFF CACHE BOOL "" FORCE)
set(WITH_ALEMBIC OFF CACHE BOOL "" FORCE)
set(WITH_LLVM OFF CACHE BOOL "" FORCE)
set(WITH_RUBBERBAND OFF CACHE BOOL "" FORCE)
