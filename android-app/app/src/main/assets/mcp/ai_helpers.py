"""
ai_helpers.py - Self-contained Blender 5.x modeling, PBR material, and QA toolkit
for Headless Blender AI Viewport (Android & Desktop MCP).

Adapted with MIT attribution from:
- capybala18/capybala-bpy-skill (shape_lib, mat_lib, component_measure patterns)
- EL4CTEO/blender-skills (Blender 5.3 API rules & asset QA checks)
"""

from __future__ import annotations

import math
import bmesh
import bpy
from mathutils import Vector, Matrix


# ---------------------------------------------------------------------------
# Scene lifecycle
# ---------------------------------------------------------------------------

def clear_scene(keep_camera: bool = False) -> None:
    """Remove all objects and orphan meshes/curves/materials cleanly."""
    for obj in list(bpy.data.objects):
        if keep_camera and obj.type == "CAMERA":
            continue
        bpy.data.objects.remove(obj, do_unlink=True)
    for datablock in (bpy.data.meshes, bpy.data.curves, bpy.data.materials, bpy.data.lights):
        for item in list(datablock):
            if item.users == 0:
                datablock.remove(item)


def smooth_auto(obj: bpy.types.Object, angle_deg: float = 35.0) -> None:
    """Apply clean Blender 5.x smooth shading (without removed use_auto_smooth)."""
    if obj.type != "MESH" or not obj.data:
        return
    for poly in obj.data.polygons:
        poly.use_smooth = True
    try:
        bpy.context.view_layer.objects.active = obj
        obj.select_set(True)
        bpy.ops.object.shade_smooth_by_angle(angle=math.radians(angle_deg))
    except Exception:
        pass


# ---------------------------------------------------------------------------
# Blender 5.3 Principled BSDF material builders (no deprecated use_nodes)
# ---------------------------------------------------------------------------

def _set_socket(node: bpy.types.Node, names: tuple[str, ...], value) -> None:
    for name in names:
        sock = node.inputs.get(name)
        if sock is not None:
            sock.default_value = value
            return


def make_pbr(
    name: str,
    color: tuple[float, float, float] = (0.8, 0.8, 0.8),
    metallic: float = 0.0,
    roughness: float = 0.45,
    ior: float = 1.45,
    coat: float = 0.0,
    transmission: float = 0.0,
    emission: tuple[float, float, float] | None = None,
    emission_strength: float = 0.0,
    alpha: float = 1.0,
) -> bpy.types.Material:
    mat = bpy.data.materials.new(name=name)
    if getattr(mat, "node_tree", None) is None:
        mat.use_nodes = True
    bsdf = next((n for n in mat.node_tree.nodes if n.type == "BSDF_PRINCIPLED"), None)
    if bsdf is None:
        return mat

    rgba = (float(color[0]), float(color[1]), float(color[2]), 1.0)
    _set_socket(bsdf, ("Base Color",), rgba)
    _set_socket(bsdf, ("Metallic",), float(metallic))
    _set_socket(bsdf, ("Roughness",), float(roughness))
    _set_socket(bsdf, ("IOR",), float(ior))
    _set_socket(bsdf, ("Coat Weight", "Clearcoat"), float(coat))
    _set_socket(bsdf, ("Transmission Weight", "Transmission"), float(transmission))
    _set_socket(bsdf, ("Alpha",), float(alpha))
    if emission is not None and emission_strength > 0.0:
        e_rgba = (float(emission[0]), float(emission[1]), float(emission[2]), 1.0)
        _set_socket(bsdf, ("Emission Color", "Emission"), e_rgba)
        _set_socket(bsdf, ("Emission Strength",), float(emission_strength))
    return mat


def mat_metal(name: str, color=(0.75, 0.77, 0.80), roughness: float = 0.25) -> bpy.types.Material:
    return make_pbr(name, color=color, metallic=0.95, roughness=roughness, ior=2.5)


def mat_plastic(name: str, color=(0.2, 0.5, 0.85), roughness: float = 0.35, coat: float = 0.15) -> bpy.types.Material:
    return make_pbr(name, color=color, metallic=0.0, roughness=roughness, ior=1.49, coat=coat)


def mat_paint(name: str, color=(0.85, 0.15, 0.15), roughness: float = 0.20, coat: float = 0.8) -> bpy.types.Material:
    return make_pbr(name, color=color, metallic=0.05, roughness=roughness, ior=1.50, coat=coat)


def mat_glass(name: str, color=(0.90, 0.96, 1.0), roughness: float = 0.05, ior: float = 1.52) -> bpy.types.Material:
    return make_pbr(name, color=color, metallic=0.0, roughness=roughness, ior=ior, transmission=0.92)


def mat_skin(name: str, color=(0.94, 0.72, 0.59), roughness: float = 0.75) -> bpy.types.Material:
    return make_pbr(name, color=color, metallic=0.0, roughness=roughness, ior=1.40)


def mat_wood(name: str, color=(0.45, 0.26, 0.13), roughness: float = 0.62) -> bpy.types.Material:
    return make_pbr(name, color=color, metallic=0.0, roughness=roughness, ior=1.50)


def mat_neon(name: str, color=(0.1, 0.9, 1.0), strength: float = 2.5) -> bpy.types.Material:
    return make_pbr(name, color=color, roughness=0.2, emission=color, emission_strength=strength)


def assign_mat(obj: bpy.types.Object, mat: bpy.types.Material) -> None:
    if obj.data is not None and hasattr(obj.data, "materials"):
        obj.data.materials.clear()
        obj.data.materials.append(mat)


# ---------------------------------------------------------------------------
# World-space bmesh shaping & sculpting helpers (from capybala shape_lib)
# ---------------------------------------------------------------------------

def _bm_open(obj: bpy.types.Object):
    bm = bmesh.new()
    bm.from_mesh(obj.data)
    bm.verts.ensure_lookup_table()
    bm.edges.ensure_lookup_table()
    bm.faces.ensure_lookup_table()
    return bm


def _bm_close(bm: bmesh.types.BMesh, obj: bpy.types.Object) -> None:
    bm.to_mesh(obj.data)
    obj.data.update()
    bm.free()


def loop_cut(obj: bpy.types.Object, axis: str, position: float) -> list[tuple[float, float, float]]:
    """Slice a mesh along world-space axis ('X'|'Y'|'Z') at position and return new vert world coords."""
    axis_idx = {"X": 0, "Y": 1, "Z": 2}[axis.upper()]
    normal_local = Vector((0.0, 0.0, 0.0))
    normal_local[axis_idx] = 1.0
    mat = obj.matrix_world
    inv = mat.inverted()
    plane_co_world = Vector((0.0, 0.0, 0.0))
    plane_co_world[axis_idx] = float(position)
    plane_co_local = inv @ plane_co_world
    plane_no_local = (inv.to_3x3() @ normal_local).normalized()

    bm = _bm_open(obj)
    geom = list(bm.verts) + list(bm.edges) + list(bm.faces)
    res = bmesh.ops.bisect_plane(
        bm,
        geom=geom,
        plane_co=plane_co_local,
        plane_no=plane_no_local,
        clear_inner=False,
        clear_outer=False,
    )
    new_verts = [g for g in res["geom_cut"] if isinstance(g, bmesh.types.BMVert)]
    coords = [tuple(mat @ v.co) for v in new_verts]
    _bm_close(bm, obj)
    return coords


def select_verts_by_bounds(obj: bpy.types.Object, x=None, y=None, z=None) -> list[tuple[float, float, float]]:
    """Return world coordinates of vertices matching optional (min, max) bounds per axis."""
    def _in(val: float, rng) -> bool:
        return rng is None or (rng[0] - 1e-5 <= val <= rng[1] + 1e-5)

    mat = obj.matrix_world
    out = []
    for v in obj.data.vertices:
        w = mat @ v.co
        if _in(w.x, x) and _in(w.y, y) and _in(w.z, z):
            out.append((w.x, w.y, w.z))
    return out


def move_verts(
    obj: bpy.types.Object,
    target_coords: list[tuple[float, float, float]],
    delta: tuple[float, float, float],
    tol: float = 0.002,
) -> int:
    """Translate vertices matching world-space target_coords by world-space delta."""
    bm = _bm_open(obj)
    mat = obj.matrix_world
    inv = mat.inverted()
    delta_local = inv.to_3x3() @ Vector(delta)
    targets = [Vector(c) for c in target_coords]
    moved = 0
    for v in bm.verts:
        w = mat @ v.co
        for t in targets:
            if (w - t).length <= tol:
                v.co += delta_local
                moved += 1
                break
    _bm_close(bm, obj)
    return moved


def bevel_edges(
    obj: bpy.types.Object,
    width: float = 0.02,
    segments: int = 2,
    angle_limit_deg: float = 25.0,
) -> int:
    """Bevel sharp edges exceeding angle_limit_deg in bmesh."""
    bm = _bm_open(obj)
    limit = math.radians(angle_limit_deg)
    geom = []
    for e in bm.edges:
        if len(e.link_faces) == 2:
            try:
                if e.calc_face_angle() >= limit:
                    geom.append(e)
            except ValueError:
                pass
    if geom:
        bmesh.ops.bevel(bm, geom=geom, offset=width, segments=segments, affect="EDGES", clamp_overlap=True)
    _bm_close(bm, obj)
    return len(geom)


def taper_axis(
    obj: bpy.types.Object,
    axis: str = "Z",
    min_scale: float = 1.0,
    max_scale: float = 0.5,
) -> None:
    """Smoothly taper cross-section along local axis ('X'|'Y'|'Z')."""
    idx = {"X": 0, "Y": 1, "Z": 2}[axis.upper()]
    bm = _bm_open(obj)
    vals = [v.co[idx] for v in bm.verts]
    if not vals:
        bm.free()
        return
    lo, hi = min(vals), max(vals)
    span = max(hi - lo, 1e-6)
    for v in bm.verts:
        t = (v.co[idx] - lo) / span
        s = min_scale + (max_scale - min_scale) * t
        for i in range(3):
            if i != idx:
                v.co[i] *= s
    _bm_close(bm, obj)


# ---------------------------------------------------------------------------
# High-level procedural constructors & modifiers
# ---------------------------------------------------------------------------

def add_bevel(obj: bpy.types.Object, width: float = 0.02, segments: int = 3) -> bpy.types.Modifier:
    mod = obj.modifiers.new(name="Bevel", type="BEVEL")
    mod.width = width
    mod.segments = segments
    mod.limit_method = "ANGLE"
    mod.angle_limit = math.radians(30.0)
    return mod


def add_subsurf(obj: bpy.types.Object, levels: int = 2) -> bpy.types.Modifier:
    mod = obj.modifiers.new(name="Subsurf", type="SUBSURF")
    mod.levels = levels
    mod.render_levels = levels
    return mod


def add_mirror(obj: bpy.types.Object, axis: str = "X", merge: bool = True) -> bpy.types.Modifier:
    mod = obj.modifiers.new(name="Mirror", type="MIRROR")
    u = axis.upper()
    mod.use_axis = (u == "X", u == "Y", u == "Z")
    mod.use_bisect_axis = mod.use_axis
    mod.use_clip = merge
    return mod


def boolean_op(
    target: bpy.types.Object,
    cutter: bpy.types.Object,
    operation: str = "UNION",
    solver: str = "FLOAT",
    delete_cutter: bool = True,
) -> bpy.types.Object:
    bpy.context.view_layer.objects.active = target
    mod = target.modifiers.new(name=f"Bool_{operation}", type="BOOLEAN")
    mod.object = cutter
    mod.operation = operation
    mod.solver = solver
    bpy.ops.object.modifier_apply(modifier=mod.name)
    if delete_cutter:
        bpy.data.objects.remove(cutter, do_unlink=True)
    return target


def lathe_profile(
    name: str,
    profile_rz: list[tuple[float, float]],
    segments: int = 32,
    location: tuple[float, float, float] = (0.0, 0.0, 0.0),
    mat: bpy.types.Material | None = None,
) -> bpy.types.Object:
    """Create a revolved 3D mesh from [(radius, z), ...] points."""
    bm = bmesh.new()
    rings = []
    for r, z in profile_rz:
        if r <= 1e-5:
            v = bm.verts.new((0.0, 0.0, z))
            rings.append([v])
        else:
            ring = []
            for s in range(segments):
                ang = (2.0 * math.pi * s) / segments
                ring.append(bm.verts.new((r * math.cos(ang), r * math.sin(ang), z)))
            rings.append(ring)

    for i in range(len(rings) - 1):
        a, b = rings[i], rings[i + 1]
        if len(a) == 1 and len(b) > 1:
            for s in range(segments):
                bm.faces.new((a[0], b[s], b[(s + 1) % segments]))
        elif len(a) > 1 and len(b) == 1:
            for s in range(segments):
                bm.faces.new((a[s], b[0], a[(s + 1) % segments]))
        elif len(a) > 1 and len(b) > 1:
            for s in range(segments):
                ns = (s + 1) % segments
                bm.faces.new((a[s], a[ns], b[ns], b[s]))

    bmesh.ops.recalc_face_normals(bm, faces=bm.faces)
    mesh = bpy.data.meshes.new(name + "_Mesh")
    bm.to_mesh(mesh)
    bm.free()

    obj = bpy.data.objects.new(name, mesh)
    bpy.context.collection.objects.link(obj)
    obj.location = location
    if mat is not None:
        assign_mat(obj, mat)
    smooth_auto(obj)
    return obj


def sweep_curve(
    name: str,
    points_rad: list[tuple[tuple[float, float, float], float]],
    bevel_depth: float = 0.06,
    resolution: int = 4,
    mat: bpy.types.Material | None = None,
) -> bpy.types.Object:
    """Create a smooth tapered 3D Bezier curve object from [((x, y, z), radius), ...]."""
    cd = bpy.data.curves.new(name + "_Curve", type="CURVE")
    cd.dimensions = "3D"
    cd.bevel_depth = bevel_depth
    cd.bevel_resolution = resolution
    cd.resolution_u = 12
    sp = cd.splines.new("BEZIER")
    sp.bezier_points.add(len(points_rad) - 1)
    for idx, (co, rad) in enumerate(points_rad):
        bp = sp.bezier_points[idx]
        bp.co = Vector(co)
        bp.radius = float(rad)
        bp.handle_left_type = "AUTO"
        bp.handle_right_type = "AUTO"
    obj = bpy.data.objects.new(name, cd)
    bpy.context.collection.objects.link(obj)
    if mat is not None:
        assign_mat(obj, mat)
    return obj


# ---------------------------------------------------------------------------
# Lightweight Asset QA (adapted from EL4CTEO/blender-asset-qa)
# ---------------------------------------------------------------------------

def qa_report() -> dict:
    """Inspect scene triangle budget, unapplied scales, missing materials, and bounds."""
    depsgraph = bpy.context.evaluated_depsgraph_get()
    total_tris = 0
    warnings = []
    bounds = []
    for obj in bpy.data.objects:
        if obj.type != "MESH":
            continue
        eval_obj = obj.evaluated_get(depsgraph)
        mesh = eval_obj.to_mesh()
        mesh.calc_loop_triangles()
        tris = len(mesh.loop_triangles)
        total_tris += tris
        eval_obj.to_mesh_clear()

        if len(obj.data.materials) == 0:
            warnings.append(f"{obj.name}: no material assigned")
        sx, sy, sz = obj.scale
        if min(sx, sy, sz) <= 0:
            warnings.append(f"{obj.name}: non-positive scale {(sx, sy, sz)}")

        world_corners = [obj.matrix_world @ Vector(c) for c in obj.bound_box]
        xs = [c.x for c in world_corners]
        ys = [c.y for c in world_corners]
        zs = [c.z for c in world_corners]
        bounds.append({
            "name": obj.name,
            "tris": tris,
            "aabb": [round(min(xs), 3), round(min(ys), 3), round(min(zs), 3),
                     round(max(xs), 3), round(max(ys), 3), round(max(zs), 3)],
        })

    if total_tris > 60000:
        warnings.append(f"High total triangle count ({total_tris}); mobile WebGL target <= 50k")

    return {"total_triangles": total_tris, "warnings": warnings, "mesh_qa": bounds}
