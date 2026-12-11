# Quest runtime asset review

Baseline `aff16c8` used the earlier chair, Roadster and planetary materials.
This version brings over the reviewed chair, Roadster and lunar work from
`codex/cabin-realism` while keeping the main branch's cabin, ISS, player and
4K sky texture. The cabin branch has its own seating and interaction changes.

## Rebuilding the art

- The previous editable chair and Roadster remain in the library. The material
  pass in `art/scripts/refine_runtime_materials.py` stages the revised scenes
  and GLBs under `art/exports/realism_20261111/`. Run the script in a clean
  Blender session. Use `optimize_reviewed_glb.mjs` on staged GLBs only.
  It checks the indexed attribute streams and embedded images after reloading.
- Run `refine_roadster_finish.py` against the staged car. Its final step calls
  `separate_roadster_meshes.py` to keep each material layout in a separate
  mesh. The final car source is `space_roadster_finish_20261113.blend`.
  Do not join the ten meshes when republishing. The final GLBs in
  `art/exports/chair/` and `art/exports/flybys/` match the runtime copies.
- The Moon and planet shader checks are documented in [the solar notes](../SOLAR_SYSTEM.md).
  The original sky resolution stays at 4096 × 2048.
- `prepare_detailed_earth.py` stores the white cloud deck as grayscale plus
  alpha and checks the decoded RGBA pixels against the master. It remains
  8192 × 4096. Android's decoded bitmap is still ARGB_8888. The six old
  backgrounds are archived in `art/textures/legacy-android/`.

## Cost and verification

| Measurement | Baseline | Revised |
| --- | ---: | ---: |
| Clean debug APK in bytes | 180,144,418 | 175,674,030 |
| Cloud PNG in bytes | 32,531,315 | 27,145,428 |
| Chair GLB in bytes | 6,716,004 | 5,575,576 |
| Roadster GLB in bytes | 4,195,072 | 4,544,476 |
| Chair triangles | 48,436 | 48,436 |
| Roadster triangles | 136,900 | 136,900 |

The additional lunar normal map and four Roadster data maps represent up to
16 MiB of extra texels if all five are resident as RGBA8 with full mip chains.
This estimate excludes driver overhead and does not measure GPU residency.
The smaller APK reflects packaging and compression changes.

All 11 runtime GLBs passed Khronos validation without errors or warnings.
The Roadster has an informational degenerate-index diagnostic. Matched Blender
reimports were rendered for the car and chair. Desktop EGL exercised 80 solar
lighting cases, ring occlusion, lunar relief and three translated sky views.
Android unit tests and lint completed. A headset session is still required to
check material import, stereo, peak memory and frame timing during playback.
