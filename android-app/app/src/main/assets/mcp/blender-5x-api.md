# Blender 5.x (5.0 - 5.3) Python API Reference

Distilled from `EL4CTEO/blender-skills` (MIT License) for Headless Blender 5.3.

## Removed / Deprecated APIs to Avoid
- **Materials:** `material.use_nodes = True` is deprecated in 5.0 (removed in 6.0). New `bpy.data.materials.new(name)` already creates `Principled BSDF` + `Material Output` nodes (`ai_helpers.make_pbr` handles this automatically).
- **Smooth Shading:** `mesh.use_auto_smooth` and `mesh.auto_smooth_angle` were REMOVED in Blender 4.1+. Use `ai_helpers.smooth_auto(obj, 35.0)` or `bpy.ops.object.shade_smooth_by_angle(angle=...)`.
- **Principled BSDF Sockets:** Use `"Base Color"`, `"Metallic"`, `"Roughness"`, `"IOR"`, `"Coat Weight"`, `"Transmission Weight"`, `"Emission Color"`, `"Emission Strength"`. Never use legacy `"Emission"`, `"Specular"`, or `"Clearcoat"`.
- **Boolean Modifier Solver:** `FAST` was renamed to `FLOAT` in 5.0. Valid solvers: `'EXACT'`, `'FLOAT'`, `'MANIFOLD'`.
- **Node Groups / Geometry Nodes:** `ng.inputs.new()` was removed in 4.0; use `ng.interface.new_socket(name, in_out='INPUT', socket_type='NodeSocketFloat')`.
- **Custom Properties:** `scene["cycles"]` dict-style RNA access is invalid in 5.0+; use attribute access (`scene.cycles.samples`).
- **Python Runtime:** Bundled Python is **3.13**; `mathutils` exposes float32 buffers.
