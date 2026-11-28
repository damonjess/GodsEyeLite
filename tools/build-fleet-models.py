#!/usr/bin/env python3
"""
Headless Blender generator for God's Eye Lite 3D fleet assets.

Run from the repo root (via FreeBuff or terminal):
    blender --background --python tools/build-fleet-models.py

Outputs to app/src/main/assets/web/:
  - fighter.glb       (swept-wing fighter jet with pulsing afterburners)
  - heli_police.glb   (police helicopter: rotors, FLIR pod, searchlight, R/B strobes)
  - heli_medevac.glb  (air ambulance: rotors, roof cross, R/W strobes)
  - iss.glb           (modular space station with 8 solar array wings)
  - sat_recon.glb     (gold MLI bus, blue solar wings, rotating nadir recon dish)
  - ship_cargo.glb    (container ship: dark hull, red boot-top, white aft bridge)
  - ship_sar.glb      (orange/white SAR cutter with flashing amber/blue beacon)

Orientation convention:
  Blender nose = -Y, up = +Z, wings = +/-X. With glTF export_yup=True,
  nose exports along glTF +Z so flights.js CFG.modelHeadingOffset (-PI/2)
  matches plane.glb and helicopter.glb with no code changes.
"""

import math
from pathlib import Path
import bpy
import bmesh
from mathutils import Matrix

OUT_DIR = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "assets" / "web"


# ── Scene / Material / Mesh Helpers ───────────────────────────────────────────

def reset_scene(end_frame=24, fps=24):
    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene = bpy.context.scene
    scene.render.fps = fps
    scene.frame_start = 1
    scene.frame_end = end_frame
    return scene


def make_mat(name, rgba, metallic=0.1, roughness=0.45, emission=None, emission_strength=0.0, alpha=1.0):
    mat = bpy.data.materials.new(name=name)
    mat.use_nodes = True
    bsdf = next(n for n in mat.node_tree.nodes if n.type == "BSDF_PRINCIPLED")
    bsdf.inputs["Base Color"].default_value = rgba
    bsdf.inputs["Metallic"].default_value = metallic
    bsdf.inputs["Roughness"].default_value = roughness
    if alpha < 1.0:
        bsdf.inputs["Alpha"].default_value = alpha
        if hasattr(mat, "blend_method"):
            mat.blend_method = "BLEND"
    if emission is not None and emission_strength > 0.0:
        em_socket = bsdf.inputs.get("Emission Color") or bsdf.inputs.get("Emission")
        if em_socket is not None:
            em_socket.default_value = emission
        str_socket = bsdf.inputs.get("Emission Strength")
        if str_socket is not None:
            str_socket.default_value = emission_strength
    return mat


def link_mesh(name, bm, mat, loc=(0, 0, 0), rot=(0, 0, 0), parent=None):
    mesh = bpy.data.meshes.new(name)
    bm.normal_update()
    bm.to_mesh(mesh)
    bm.free()
    obj = bpy.data.objects.new(name, mesh)
    bpy.context.collection.objects.link(obj)
    obj.data.materials.append(mat)
    obj.location = loc
    obj.rotation_euler = rot
    if parent is not None:
        obj.parent = parent
    return obj


def add_empty(name, loc=(0, 0, 0), rot=(0, 0, 0), parent=None):
    obj = bpy.data.objects.new(name, None)
    bpy.context.collection.objects.link(obj)
    obj.location = loc
    obj.rotation_euler = rot
    if parent is not None:
        obj.parent = parent
    return obj


def add_box(name, size, mat, loc=(0, 0, 0), rot=(0, 0, 0), parent=None):
    bm = bmesh.new()
    bmesh.ops.create_cube(bm, size=1.0)
    bmesh.ops.scale(bm, vec=size, verts=bm.verts)
    return link_mesh(name, bm, mat, loc, rot, parent)


def add_cone(name, r1, r2, depth, segs, mat, loc=(0, 0, 0), rot=(0, 0, 0), parent=None):
    bm = bmesh.new()
    bmesh.ops.create_cone(
        bm, cap_ends=True, cap_tris=False, segments=segs, radius1=r1, radius2=r2, depth=depth
    )
    return link_mesh(name, bm, mat, loc, rot, parent)


def add_sphere(name, radius, mat, loc=(0, 0, 0), scale=(1, 1, 1), segs=12, rings=8, parent=None):
    bm = bmesh.new()
    bmesh.ops.create_uvsphere(bm, u_segments=segs, v_segments=rings, radius=radius)
    bmesh.ops.scale(bm, vec=scale, verts=bm.verts)
    return link_mesh(name, bm, mat, loc, (0, 0, 0), parent)


def add_multi_boxes(name, entries, mats, parent=None):
    """Many coloured boxes in ONE mesh and node.

    A container stack as 40 separate objects costs more in glTF node JSON than
    in geometry. Sharing one mesh with per-face material indices keeps the
    cargo ship inside its size budget.

    entries: [(size_xyz, loc_xyz, material_index), ...]
    """
    bm = bmesh.new()
    for size, loc, mat_index in entries:
        created = bmesh.ops.create_cube(bm, size=1.0)["verts"]
        bmesh.ops.scale(bm, vec=size, verts=created)
        bmesh.ops.translate(bm, vec=loc, verts=created)
        for vert in created:
            for face in vert.link_faces:
                face.material_index = mat_index
    mesh = bpy.data.meshes.new(name)
    bm.normal_update()
    bm.to_mesh(mesh)
    bm.free()
    obj = bpy.data.objects.new(name, mesh)
    bpy.context.collection.objects.link(obj)
    for mat in mats:
        obj.data.materials.append(mat)
    if parent is not None:
        obj.parent = parent
    return obj


def add_extruded_poly(name, pts_xy, thickness, mat, loc=(0, 0, 0), rot=(0, 0, 0), parent=None):
    bm = bmesh.new()
    verts = [bm.verts.new((x, y, -thickness / 2.0)) for x, y in pts_xy]
    face = bm.faces.new(verts)
    res = bmesh.ops.extrude_face_region(bm, geom=[face])
    ext_verts = [e for e in res["geom"] if isinstance(e, bmesh.types.BMVert)]
    bmesh.ops.translate(bm, verts=ext_verts, vec=(0, 0, thickness))
    bmesh.ops.recalc_face_normals(bm, faces=bm.faces)
    return link_mesh(name, bm, mat, loc, rot, parent)


# ── Animation Helpers (Blender 3.x, 4.x & 5.0+ Slotted Actions Safe) ──────────

def iter_fcurves(action):
    if hasattr(action, "layers"):
        for layer in action.layers:
            for strip in layer.strips:
                for bag in getattr(strip, "channelbags", []):
                    for fc in bag.fcurves:
                        yield fc
    elif hasattr(action, "fcurves"):
        for fc in action.fcurves:
            yield fc


def set_interpolation(obj, mode="LINEAR"):
    if not obj.animation_data or not obj.animation_data.action:
        return
    for fc in iter_fcurves(obj.animation_data.action):
        for kp in fc.keyframe_points:
            kp.interpolation = mode
        fc.update()


def animate_spin(obj, axis_idx, frames=24, direction=1):
    # 5 keyframes (0/90/180/270/360) prevent quaternion shortest-path collapse in glTF.
    step = frames / 4.0
    for i in range(5):
        f = int(round(1 + i * step))
        rot = [0.0, 0.0, 0.0]
        rot[axis_idx] = direction * i * (math.pi / 2.0)
        obj.rotation_euler = rot
        obj.keyframe_insert(data_path="rotation_euler", frame=f)
    set_interpolation(obj, "LINEAR")


def animate_strobe(obj, on_frames, total_frames=24):
    for f in range(1, total_frames + 1):
        s = 1.0 if f in on_frames else 0.001
        obj.scale = (s, s, s)
        obj.keyframe_insert(data_path="scale", frame=f)
    set_interpolation(obj, "CONSTANT")


def export_glb(filename, animated=True):
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    path = OUT_DIR / filename
    bpy.ops.export_scene.gltf(
        filepath=str(path),
        export_format="GLB",
        export_yup=True,
        export_apply=False,
        export_animations=animated,
        export_cameras=False,
        export_lights=False,
        export_draco_mesh_compression_enable=False,
    )
    print(f"Exported {path} ({path.stat().st_size / 1024:.1f} KB)")


# ── 1. Fighter Jet (fighter.glb) ──────────────────────────────────────────────

def build_fighter():
    reset_scene(end_frame=16, fps=24)
    root = add_empty("fighter_root")

    m_body = make_mat("JetGrey", (0.28, 0.31, 0.35, 1.0), metallic=0.35, roughness=0.45)
    m_dark = make_mat("JetDark", (0.14, 0.16, 0.19, 1.0), metallic=0.45, roughness=0.35)
    m_glass = make_mat("Canopy", (0.05, 0.09, 0.14, 1.0), metallic=0.7, roughness=0.12)
    m_burner = make_mat(
        "Afterburner",
        (1.0, 0.55, 0.15, 1.0),
        metallic=0.0,
        roughness=0.2,
        emission=(1.0, 0.48, 0.10, 1.0),
        emission_strength=4.5,
    )

    # Fuselage & nose cone (nose points toward -Y)
    add_cone("fuselage", 0.95, 1.15, 11.0, 12, m_body, (0, 0.6, 0), (math.pi / 2, 0, 0), root)
    add_cone("nose", 0.95, 0.06, 4.6, 12, m_dark, (0, -7.2, -0.05), (math.pi / 2, 0, 0), root)
    add_sphere("canopy", 0.68, m_glass, (0, -3.6, 0.72), scale=(0.85, 2.5, 0.7), parent=root)

    # Side intakes
    for s in (-1, 1):
        add_box(f"intake_{s}", (0.75, 4.2, 0.8), m_dark, (s * 1.15, -1.2, -0.1), parent=root)

    # Swept delta main wings + horizontal stabs
    wing_pts = [
        (0.0, -2.4), (1.3, -1.5), (6.4, 2.8), (6.4, 4.1), (1.2, 3.7),
        (0.0, 3.7), (-1.2, 3.7), (-6.4, 4.1), (-6.4, 2.8), (-1.3, -1.5),
    ]
    add_extruded_poly("main_wing", wing_pts, 0.22, m_body, (0, 0, -0.08), parent=root)

    stab_pts = [
        (0.0, 4.2), (1.1, 4.4), (3.4, 6.2), (3.4, 6.9), (1.1, 6.6),
        (0.0, 6.6), (-1.1, 6.6), (-3.4, 6.9), (-3.4, 6.2), (-1.1, 4.4),
    ]
    add_extruded_poly("tail_stab", stab_pts, 0.16, m_body, (0, 0, -0.05), parent=root)

    # Twin canted vertical fins
    fin_pts = [(0.0, 0.0), (2.2, 0.0), (1.8, 2.3), (0.9, 2.3)]
    for s in (-1, 1):
        add_extruded_poly(
            f"vfin_{s}",
            fin_pts,
            0.14,
            m_dark,
            (s * 1.05, 4.3, 0.45),
            (math.pi / 2, s * -0.28, math.pi / 2),
            root,
        )

    # Twin nozzles + animated pulsing afterburner cones
    for s in (-1, 1):
        add_cone(f"nozzle_{s}", 0.42, 0.52, 1.0, 12, m_dark, (s * 0.58, 6.4, 0), (math.pi / 2, 0, 0), root)
        flame = add_cone(
            f"burner_{s}", 0.04, 0.34, 2.2, 10, m_burner, (s * 0.58, 7.9, 0), (math.pi / 2, 0, 0), root
        )
        for f, sy in ((1, 0.85), (5, 1.18), (9, 0.92), (13, 1.22), (16, 0.85)):
            flame.scale = (1.0, 1.0, sy)
            flame.keyframe_insert(data_path="scale", frame=f)
        set_interpolation(flame, "LINEAR")

    export_glb("fighter.glb", animated=True)


# ── 2 & 3. Service Helicopters (heli_police.glb, heli_medevac.glb) ────────────

def build_service_heli(variant):
    reset_scene(end_frame=24, fps=24)
    root = add_empty(f"heli_{variant}_root")
    is_police = variant == "police"

    m_hull = make_mat(
        "Hull",
        (0.08, 0.14, 0.28, 1.0) if is_police else (0.88, 0.12, 0.12, 1.0),
        metallic=0.25,
        roughness=0.32,
    )
    m_accent = make_mat(
        "Accent",
        (0.95, 0.88, 0.12, 1.0),
        metallic=0.1,
        roughness=0.35,
    )
    m_white = make_mat("White", (0.94, 0.96, 0.98, 1.0), metallic=0.1, roughness=0.35)
    m_glass = make_mat("Glass", (0.04, 0.08, 0.13, 1.0), metallic=0.65, roughness=0.12)
    m_dark = make_mat("MetalDark", (0.12, 0.14, 0.17, 1.0), metallic=0.55, roughness=0.4)

    # Cabin, nose, engine deck & tail boom (nose along -Y)
    add_sphere("cabin", 1.35, m_hull, (0, -0.4, 0.35), scale=(1.0, 2.35, 0.95), segs=16, rings=10, parent=root)
    add_sphere("windscreen", 1.25, m_glass, (0, -1.6, 0.48), scale=(0.94, 1.25, 0.72), segs=14, rings=8, parent=root)
    add_box("hi_viz_stripe", (2.74, 3.0, 0.28), m_accent, (0, -0.1, 0.18), parent=root)
    add_box("engine_cowling", (1.25, 2.4, 0.75), m_white, (0, 0.1, 1.48), parent=root)
    add_cone("tail_boom", 0.55, 0.24, 6.2, 10, m_hull, (0, 5.1, 0.55), (math.pi / 2, 0, 0), root)
    add_box("h_stab", (2.4, 0.65, 0.12), m_accent, (0, 6.5, 0.55), parent=root)
    add_box("v_fin", (0.16, 1.05, 1.9), m_accent if not is_police else m_white, (0, 8.1, 0.95), (0.28, 0, 0), root)

    # Landing skids
    for s in (-1, 1):
        add_cone(f"skid_{s}", 0.08, 0.08, 4.4, 8, m_dark, (s * 1.35, -0.3, -1.15), (math.pi / 2, 0, 0), root)
        for y in (-1.2, 0.9):
            add_box(f"strut_{s}_{y}", (0.1, 0.14, 1.2), m_dark, (s * 1.15, y, -0.58), (0, s * -0.32, 0), root)

    # Role-specific details
    if is_police:
        # Nose FLIR camera gimbal + subtle translucent searchlight cone
        add_sphere("flir_turret", 0.34, m_dark, (0, -3.2, -0.32), parent=root)
        m_beam = make_mat(
            "Searchlight",
            (0.85, 0.96, 1.0, 1.0),
            metallic=0.0,
            roughness=0.5,
            emission=(0.75, 0.94, 1.0, 1.0),
            emission_strength=1.4,
            alpha=0.16,
        )
        add_cone("searchlight_beam", 0.18, 2.2, 7.5, 16, m_beam, (0, -5.2, -3.3), (0.68, 0, 0), root)
    else:
        # High-vis white roof cross on air ambulance
        add_box("cross_a", (1.1, 0.32, 0.08), m_white, (0, -0.2, 1.88), parent=root)
        add_box("cross_b", (0.32, 1.1, 0.08), m_white, (0, -0.2, 1.88), parent=root)

    # Spinning 4-blade main rotor
    add_cone("mast", 0.16, 0.16, 0.85, 8, m_dark, (0, -0.1, 2.1), parent=root)
    main_hub = add_empty("main_rotor", (0, -0.1, 2.48), parent=root)
    add_cone("hub_cap", 0.32, 0.24, 0.25, 10, m_dark, (0, 0, 0), parent=main_hub)
    for ang in (0.0, math.pi / 2.0):
        add_box(f"blade_{ang:.1f}", (11.2, 0.36, 0.06), m_dark, (0, 0, 0), (0, 0, ang), main_hub)
    animate_spin(main_hub, axis_idx=2, frames=24, direction=-1)

    # Spinning tail rotor
    tail_hub = add_empty("tail_rotor", (0.28, 8.15, 0.95), parent=root)
    for ang in (0.0, math.pi / 2.0):
        add_box(f"tblade_{ang:.1f}", (0.05, 0.18, 1.9), m_dark, (0, 0, 0), (ang, 0, 0), tail_hub)
    animate_spin(tail_hub, axis_idx=0, frames=24, direction=1)

    # Alternating flashing strobes (scale keyframes -> universal glTF/Cesium support)
    m_red = make_mat("StrobeRed", (1, 0.1, 0.1, 1), emission=(1, 0.08, 0.08, 1), emission_strength=6.0)
    m_alt = (
        make_mat("StrobeBlue", (0.1, 0.45, 1, 1), emission=(0.1, 0.45, 1, 1), emission_strength=6.0)
        if is_police
        else make_mat("StrobeWhite", (1, 1, 1, 1), emission=(1, 1, 1, 1), emission_strength=6.0)
    )
    strobe_a = add_sphere("strobe_a", 0.28, m_red, (-1.15, 0.2, -0.65), segs=8, rings=6, parent=root)
    strobe_b = add_sphere("strobe_b", 0.28, m_alt, (1.15, 0.2, -0.65), segs=8, rings=6, parent=root)
    strobe_tail = add_sphere("strobe_tail", 0.24, m_alt, (0, 8.3, 1.95), segs=8, rings=6, parent=root)

    animate_strobe(strobe_a, {1, 2, 3, 7, 8, 9}, total_frames=24)
    animate_strobe(strobe_b, {13, 14, 15, 19, 20, 21}, total_frames=24)
    animate_strobe(strobe_tail, {1, 2, 13, 14}, total_frames=24)

    export_glb(f"heli_{variant}.glb", animated=True)


# ── 4. Space Station (iss.glb) ────────────────────────────────────────────────

def build_iss():
    reset_scene(end_frame=24, fps=24)
    root = add_empty("iss_root")

    # Cesium renders without image-based lighting, so anything strongly metallic
    # loses its diffuse response and reads almost black against space. Keep these
    # low enough that the camera light still gives a readable silhouette.
    m_white = make_mat("ModuleWhite", (0.90, 0.92, 0.95, 1.0), metallic=0.15, roughness=0.38)
    m_truss = make_mat("TrussMetal", (0.58, 0.62, 0.68, 1.0), metallic=0.35, roughness=0.42)
    m_solar = make_mat("SolarCopper", (0.68, 0.42, 0.16, 1.0), metallic=0.25, roughness=0.22)
    m_rad = make_mat("Radiator", (0.82, 0.85, 0.90, 1.0), metallic=0.2, roughness=0.35)

    # Integrated backbone truss along X
    add_box("main_truss", (18.0, 0.7, 0.7), m_truss, (0, 0, 0), parent=root)

    # Central pressurized modules along Y
    add_cone("hab_core", 0.72, 0.72, 8.2, 12, m_white, (0, 0.4, -0.35), (math.pi / 2, 0, 0), root)
    add_cone("lab_cross", 0.62, 0.62, 4.6, 12, m_white, (0, -1.6, -0.35), (0, math.pi / 2, 0), root)
    add_sphere("node_cupola", 0.68, m_white, (0, -1.6, -0.95), segs=12, rings=8, parent=root)

    # Thermal radiators
    for x in (-2.8, 2.8):
        add_box(f"radiator_{x}", (1.1, 3.8, 0.08), m_rad, (x, 2.4, 0.1), parent=root)

    # 8 large solar array wings (4 per side)
    for x in (-7.8, -5.6, 5.6, 7.8):
        for sy in (-1, 1):
            add_box(f"solar_{x}_{sy}", (1.65, 5.8, 0.06), m_solar, (x, sy * 3.45, 0.0), parent=root)
            add_box(f"mast_{x}_{sy}", (0.14, 6.2, 0.14), m_truss, (x, sy * 3.35, 0.0), parent=root)

    export_glb("iss.glb", animated=False)


# ── 5. Recon / Comms Satellite (sat_recon.glb) ────────────────────────────────

def build_ship_cargo():
    """Container ship. Bow is -Y and the waterline sits at Z = 0, so the
    globe can place it at sea level with modelHeadingOffset -PI/2 and no
    vertical fudge."""
    reset_scene(end_frame=24, fps=24)
    root = add_empty("ship_cargo_root")

    m_hull = make_mat("ShipHull", (0.10, 0.13, 0.17, 1.0), metallic=0.25, roughness=0.55)
    m_boot = make_mat("BootTop", (0.62, 0.09, 0.07, 1.0), metallic=0.1, roughness=0.6)
    m_deck = make_mat("Deck", (0.33, 0.35, 0.38, 1.0), metallic=0.15, roughness=0.7)
    m_white = make_mat("BridgeWhite", (0.90, 0.92, 0.94, 1.0), metallic=0.1, roughness=0.42)
    m_dark = make_mat("ShipMetal", (0.16, 0.18, 0.21, 1.0), metallic=0.45, roughness=0.4)
    m_glass = make_mat("BridgeGlass", (0.05, 0.12, 0.18, 1.0), metallic=0.6, roughness=0.12)
    container_mats = [
        make_mat("BoxRed", (0.66, 0.16, 0.12, 1.0), metallic=0.1, roughness=0.62),
        make_mat("BoxBlue", (0.12, 0.26, 0.52, 1.0), metallic=0.1, roughness=0.62),
        make_mat("BoxTeal", (0.10, 0.46, 0.44, 1.0), metallic=0.1, roughness=0.62),
        make_mat("BoxOrange", (0.82, 0.40, 0.08, 1.0), metallic=0.1, roughness=0.62),
        make_mat("BoxYellow", (0.78, 0.68, 0.12, 1.0), metallic=0.1, roughness=0.62),
    ]

    # Hull: pointed bow at -Y, square stern at +Y, waterline at Z=0.
    hull_pts = [
        (0.0, -92.0), (11.0, -76.0), (14.5, -46.0), (14.5, 86.0),
        (-14.5, 86.0), (-14.5, -46.0), (-11.0, -76.0),
    ]
    add_extruded_poly("hull", hull_pts, 11.0, m_hull, (0, 0, -3.0), parent=root)

    # Boot-top: the red band that shows when the ship is light.
    add_box("boot_top", (29.4, 128.0, 2.4), m_boot, (0, 20.0, -1.2), parent=root)
    add_box("deck", (28.6, 128.0, 1.0), m_deck, (0, 20.0, 3.2), parent=root)

    # White aft bridge tower with dark windows and a dark funnel.
    add_box("bridge", (22.0, 15.0, 15.0), m_white, (0, 62.0, 11.0), parent=root)
    add_box("bridge_windows", (22.4, 1.0, 3.2), m_glass, (0, 54.6, 16.0), parent=root)
    add_box("bridge_wing", (27.0, 4.0, 2.2), m_white, (0, 54.0, 19.0), parent=root)
    add_box("funnel", (7.0, 8.0, 9.0), m_dark, (0, 66.0, 24.0), parent=root)

    # Deck cranes / masts forward, deliberately simple so the file stays small.
    add_cone("foremast", 0.6, 0.35, 14.0, 8, m_dark, (0, -66.0, 11.0), parent=root)
    add_box("mast_yard", (10.0, 0.6, 0.6), m_dark, (0, -66.0, 17.0), parent=root)

    # Stacked containers: 4 athwartships, 4 along the deck, 2 high, all in a
    # single mesh so the colour variety costs no extra glTF nodes.
    boxes = []
    for row in range(4):
        x = -9.9 + row * 6.6
        for slot in range(4):
            y = -46.0 + slot * 23.0
            for layer in range(2):
                idx = (row + slot + layer * 2) % len(container_mats)
                boxes.append(((6.0, 20.0, 5.4), (x, y, 6.6 + layer * 5.8), idx))
    add_multi_boxes("containers", boxes, container_mats, parent=root)

    export_glb("ship_cargo.glb", animated=False)


def build_ship_sar():
    """Coastguard / SAR rescue cutter with an animated mast beacon."""
    reset_scene(end_frame=24, fps=24)
    root = add_empty("ship_sar_root")

    m_orange = make_mat("SarOrange", (0.93, 0.34, 0.05, 1.0), metallic=0.15, roughness=0.42)
    m_white = make_mat("SarWhite", (0.94, 0.95, 0.96, 1.0), metallic=0.1, roughness=0.38)
    m_dark = make_mat("SarMetal", (0.13, 0.15, 0.18, 1.0), metallic=0.45, roughness=0.4)
    m_glass = make_mat("SarGlass", (0.04, 0.10, 0.16, 1.0), metallic=0.6, roughness=0.1)

    # Hull: fine bow entry, orange to the rail.
    hull_pts = [
        (0.0, -16.5), (3.4, -12.5), (4.4, -3.0), (4.4, 13.0),
        (-4.4, 13.0), (-4.4, -3.0), (-3.4, -12.5),
    ]
    add_extruded_poly("sar_hull", hull_pts, 3.4, m_orange, (0, 0, -0.6), parent=root)
    add_box("sar_deck", (8.4, 28.6, 0.6), m_white, (0, -1.2, 1.4), parent=root)
    # White sheer stripe along the waterline.
    add_box("sar_stripe", (8.9, 24.0, 0.7), m_white, (0, -1.0, -0.2), parent=root)

    # High-vis wheelhouse with a raked front and a dark window band.
    add_box("sar_house", (6.2, 8.4, 3.0), m_white, (0, 2.4, 3.4), parent=root)
    add_box("sar_wheelhouse", (5.6, 4.6, 2.6), m_white, (0, 0.6, 6.2), parent=root)
    add_box("sar_windows", (5.7, 1.0, 1.5), m_glass, (0, -1.6, 6.4), parent=root)
    add_box("sar_roof", (5.9, 4.9, 0.35), m_orange, (0, 0.6, 7.6), parent=root)

    # Radar dome and mast.
    add_sphere("sar_radome", 0.75, m_white, (0, 2.0, 8.2), segs=10, rings=7, parent=root)
    add_cone("sar_mast", 0.16, 0.10, 6.5, 8, m_dark, (0, 3.4, 11.0), parent=root)
    add_box("sar_yard", (3.2, 0.16, 0.16), m_dark, (0, 3.4, 13.4), parent=root)

    # Rescue boat on the aft deck and a bow rail block.
    add_box("sar_boat", (1.9, 3.8, 1.1), m_orange, (0, 9.4, 2.3), parent=root)
    add_box("sar_foredeck", (5.0, 4.0, 0.4), m_white, (0, -10.6, 1.6), parent=root)

    # Flashing amber / blue masthead beacon (scale keyframes, as with helis).
    m_amber = make_mat("BeaconAmber", (1.0, 0.55, 0.05, 1.0), emission=(1.0, 0.48, 0.03, 1.0), emission_strength=6.0)
    m_blue = make_mat("BeaconBlue", (0.12, 0.4, 1.0, 1.0), emission=(0.1, 0.35, 1.0, 1.0), emission_strength=6.0)
    amber = add_sphere("beacon_amber", 0.34, m_amber, (-1.3, 3.4, 13.5), segs=8, rings=6, parent=root)
    blue = add_sphere("beacon_blue", 0.34, m_blue, (1.3, 3.4, 13.5), segs=8, rings=6, parent=root)
    animate_strobe(amber, {1, 2, 3, 7, 8, 9}, total_frames=24)
    animate_strobe(blue, {13, 14, 15, 19, 20, 21}, total_frames=24)

    export_glb("ship_sar.glb", animated=True)


def build_sat_recon():
    reset_scene(end_frame=96, fps=24)
    root = add_empty("sat_root")

    # Same low-metallic rule as the station: the gold MLI, solar wings and frame
    # must stay readable under Cesium's camera light alone.
    m_gold = make_mat("GoldFoil", (0.92, 0.70, 0.18, 1.0), metallic=0.35, roughness=0.28)
    m_solar = make_mat("SolarBlue", (0.08, 0.22, 0.56, 1.0), metallic=0.25, roughness=0.20)
    m_frame = make_mat("FrameGrey", (0.72, 0.76, 0.82, 1.0), metallic=0.3, roughness=0.35)
    m_lens = make_mat("Optics", (0.04, 0.14, 0.22, 1.0), metallic=0.45, roughness=0.08)

    # Octagonal gold MLI foil bus (nadir points along -Z -> Earth center in Cesium ENU)
    add_cone("bus", 1.15, 1.15, 2.2, 8, m_gold, (0, 0, 0), parent=root)

    # Nadir optical payload barrel pointing straight down (-Z)
    add_cone("optics_barrel", 0.52, 0.62, 1.1, 12, m_frame, (0, 0, -1.55), parent=root)
    add_cone("optics_lens", 0.44, 0.44, 0.12, 12, m_lens, (0, 0, -2.08), parent=root)

    # Twin segmented solar wings along +/-X
    for s in (-1, 1):
        add_box(f"boom_{s}", (1.2, 0.16, 0.16), m_frame, (s * 1.6, 0, 0), parent=root)
        for seg in range(3):
            cx = s * (2.9 + seg * 1.85)
            add_box(f"panel_{s}_{seg}", (1.68, 2.5, 0.08), m_solar, (cx, 0, 0), parent=root)
            add_box(f"pframe_{s}_{seg}", (1.74, 0.12, 0.12), m_frame, (cx, 0, 0), parent=root)

    # Slowly rotating high-gain dish assembly on top/side
    dish_pivot = add_empty("dish_pivot", (0, 0, 1.45), parent=root)
    add_cone("dish_mast", 0.1, 0.1, 0.7, 8, m_frame, (0, 0, -0.2), parent=dish_pivot)
    add_cone("dish_bowl", 1.15, 0.18, 0.45, 16, m_frame, (0, 0.45, 0.35), (1.05, 0, 0), dish_pivot)
    add_cone("dish_feed", 0.06, 0.12, 0.65, 8, m_gold, (0, 0.78, 0.55), (1.05, 0, 0), dish_pivot)
    animate_spin(dish_pivot, axis_idx=2, frames=96, direction=1)

    export_glb("sat_recon.glb", animated=True)


if __name__ == "__main__":
    build_fighter()
    build_service_heli("police")
    build_service_heli("medevac")
    build_iss()
    build_sat_recon()
    build_ship_cargo()
    build_ship_sar()
    print("All fleet GLB assets generated.")
