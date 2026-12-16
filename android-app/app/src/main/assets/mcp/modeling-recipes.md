# Procedural & Sculpt Modeling Recipes (Beyond Primitives)

Distilled from `capybala18/capybala-bpy-skill` (`shape_lib.py`) & `EL4CTEO/blender-skills` (MIT License).

Never stack raw unedited cubes and spheres! Use `import ai_helpers as AI`:

## 1. Blockout -> Loop Cut -> Shape -> Bevel Workflow (Vehicles, Armor, Sci-Fi Props)
1. Start with a base blockout primitive (`bpy.ops.mesh.primitive_cube_add` or `uv_sphere_add`).
2. Cut real edge loops at feature lines with `AI.loop_cut(obj, 'Y', 0.4)` or `AI.loop_cut(obj, 'Z', 0.8)`.
3. Select top/front vertices with `pts = AI.select_verts_by_bounds(obj, z=(0.75, 2.0), y=(-2.0, -0.3))`.
4. Pull/taper vertices cleanly with `AI.move_verts(obj, pts, (0, 0, -0.15))` or `AI.taper_axis(obj, 'Z', 1.0, 0.65)`.
5. Round edges cleanly with `AI.bevel_edges(obj, width=0.025, segments=2)` or `AI.add_bevel(obj, 0.02, 3)`.

## 2. Revolved Forms (Cups, Pillars, Engines, Helmets, Bottles)
Use `AI.lathe_profile("Goblet", [(0.0, 0.0), (0.5, 0.0), (0.12, 0.2), (0.12, 0.7), (0.55, 1.3), (0.48, 1.3), (0.05, 0.75)], segments=32, mat=AI.mat_metal("Gold", (0.95, 0.75, 0.25)))`.

## 3. Tapered Organic Strands (Hair Locks, Cables, Horns, Branches)
Use `AI.sweep_curve("Hair_Bang", [((0.0, -0.45, 2.3), 1.3), ((0.0, -0.88, 1.9), 0.9), ((-0.05, -0.92, 1.5), 0.12)], bevel_depth=0.08, mat=...)`.
- Always check clearance (`>= 0.06` outside skin/underlying surface) so hair or armor never clips through faces!

## 4. Symmetry & Clean Booleans
- For symmetric characters/vehicles, model +X half cleanly and apply `AI.add_mirror(obj, 'X')`.
- Keep total mobile polygon count `<= 50,000` triangles (`AI.qa_report()` prints `total_triangles` and `warnings`).
