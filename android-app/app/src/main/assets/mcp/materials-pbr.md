# PBR Materials, Physical Constants & Mobile Viewport Lighting

Distilled from `EL4CTEO/blender-skills` & `capybala18/capybala-bpy-skill` (`mat_lib.py`) (MIT License).

## Material Helpers (`import ai_helpers as AI`)
- `AI.mat_metal("BrushedSteel", color=(0.75, 0.78, 0.82), roughness=0.25)` (`metallic=0.95`)
- `AI.mat_paint("CarRed", color=(0.82, 0.08, 0.08), roughness=0.20, coat=0.8)`
- `AI.mat_plastic("MatteABS", color=(0.15, 0.18, 0.22), roughness=0.40, coat=0.1)`
- `AI.mat_glass("ClearGlass", color=(0.90, 0.96, 1.0), roughness=0.05, ior=1.52)`
- `AI.mat_skin("AnimeSkin", color=(0.94, 0.72, 0.59), roughness=0.75)`
- `AI.mat_wood("OakWood", color=(0.45, 0.26, 0.13), roughness=0.62)`
- `AI.mat_neon("CyanGlow", color=(0.1, 0.9, 1.0), strength=2.2)`

## Reference Physical Values
- **Dielectric IOR:** Glass `1.52`, Water `1.333`, Acrylic/PMMA `1.49`, Polycarbonate `1.58`, Skin/Organic `1.40`.
- **Roughness Guide:** Chrome/Mirror `0.05-0.12`, Polished Metal `0.15-0.25`, Brushed Metal `0.28-0.45`, Glossy Paint `0.15-0.25`, Matte Plastic `0.40-0.60`, Organic Skin/Cloth `0.65-0.85`.
- **Mobile Three.js Lighting Rule:** `viewport/index.html` already runs 3-point studio lighting + ACES tone mapping (`0.90`). Never export high-power Blender lights (`SUN > 0.35`, `POINT > 20W`) or skin/bright materials will blow out pure white.
- **Assigning Materials:** Always call `AI.assign_mat(obj, mat)` on every created mesh and run `AI.qa_report()` to verify zero unassigned material slots.
