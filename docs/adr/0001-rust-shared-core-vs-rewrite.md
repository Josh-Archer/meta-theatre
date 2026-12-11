# ADR 0001: Rust Full Rewrite vs. Rust Shared Core over JNI/UniFFI

- **Status:** Accepted (Stage 1 implemented in PR #27; Stage 0 headset baseline and Stage 2+ pending)
- **Date:** 2026-12-10
- **Issue:** [#6](https://github.com/Josh-Archer/meta-theatre/issues/6)
- **Decision Makers:** Josh Archer (delegated 2026-11-21)

---

## Executive Summary & Recommendation

This document compares two architectural paths for introducing Rust to `meta-theatre`:

- **Option A:** Full native Rust/OpenXR rewrite of the Quest application.
- **Option B:** Keep the Kotlin / Meta Spatial SDK / Jetpack Compose / Media3 application and extract shared, non-UI logic into a Rust core exposed over JNI or UniFFI (shared with `quest-jellyfin-3d` and `questkit`).

**Recommendation: Reject Option A. Adopt a narrow, staged Option B (`B-lite`), and capture a Quest 3 performance baseline before moving additional subsystems.**

Video playback in `meta-theatre` is already hardware-decoded (`Media3 ExoPlayer → MediaCodec → Spatial SDK direct-to-compositor surface`), so Rust would not touch the decoded video frames. The same is true in `quest-jellyfin-3d`, whose player still decodes through Java's `android.media.MediaPlayer`. The concrete benefit of Rust here is a **single source of truth** for stereoscopic format detection and (optionally) media-server API clients across both apps—not playback throughput. CPU hot paths such as 8K cloud-map generation should be profiled on-device and fixed in place before considering a native rewrite.

---

## Current Architecture (`main @ aff16c8`)

| Area | Files / LOC | Notes |
| --- | --- | --- |
| App Kotlin (`app/src/main/java`) | 59 files, 10,817 LOC | Largest: `TheatreModel.kt` (1,190), `JellyfinClient.kt` (896), `LibraryPanel.kt` (865), `ScreenGrip.kt` (833), `ScreenPlayer.kt` (593), `PlexClient.kt` (521) |
| Unit & Robolectric Tests (`app/src/test/java`) | 53 files, 6,403 LOC | JUnit + Robolectric + MockWebServer + Compose/interaction replay tests |
| Rust Shared Core (`rust/`) | 2 crates, 630 LOC | Landed in PR #27 (Stage 1): `theatre-format` (556 LOC) + `theatre-core-jni` (74 LOC) |
| Native C++ (`app/src/main/cpp`) | `hands.cpp`, 127 LOC | OpenXR hand-joint reads via `XR_EXT_hand_tracking` (plus vendored OpenXR headers) |
| Shaders (`app/src/shaders`) | 18 GLSL files, 336 LOC | Earth/solar custom materials compiled by the Spatial SDK plugin |
| Runtime Assets (`app/src/main/assets`) | GLB + textures (Git LFS) | Runtime lounge chair GLB is 979,090 triangles / 45.3 MB (`art/validation/PERFORMANCE.md`) |
| CI (`.github/workflows`) | **None** | Local Gradle/Cargo validation only; CI tracked separately in #7 |

### Runtime Stack

- **Rendering & XR:** Meta Spatial SDK `0.14.0` (`AppSystemActivity`, ECS systems in Kotlin backed by Spatial SDK's native C++ renderer over `SpatialInterface`/JNI), Meta ISDK, and `HandMicrogestureLocomotionSystem`. Interactive panels are Jetpack Compose (`ComposeViewPanelRegistration`).
- **Video Playback:** Media3 ExoPlayer `1.4.1` (+HLS) feeding `VideoSurfacePanelRegistration`. `VideoPresentation.kt` configures Spatial SDK's direct-to-compositor / direct-to-surface path (3840×2160 display, `MediaPanelRenderOptions.stereoMode` for `LeftRight`/`UpDown`, hole-punch underlay). Video pixels never pass through Kotlin app code or the app's own GPU pass.
- **Media Servers:** `MediaSource.kt` (111 LOC) abstracts `PlexClient.kt` (521 LOC, `HttpURLConnection` + `org.json`) and `JellyfinClient.kt` (896 LOC, added in #5).
- **3D Format Detection:** `Stereo3D.kt` (127 LOC) originally ported `questkit`'s `xr-video::format` and `quest-jellyfin-3d`'s `quest-jellyfin-player::format` into Kotlin. Stage 1 (PR #27) replaced the Kotlin detector with JNI calls into `rust/theatre-format` via `libtheatre_core.so`.
- **Existing Performance Evidence:** Both `art/validation/PERFORMANCE.md` (2026-10-04) and `art/validation/PERFORMANCE_20261022.md` (2026-10-22) explicitly state that **no awake-headset FPS, CPU/GPU frame time, thermals, or RSS measurements have been recorded**. No device baseline exists yet.

### Existing Rust Ecosystem Context

- **`questkit`** (published crates): `xr-core` (~7.3k LOC), `xr-video` (~3.8k LOC), `xr-spatial` (~5.4k LOC), `jellyfin-client` (~4.1k LOC), `questkit-fec` (~1.1k LOC).
  - `xr-video` routes NDK `AMediaCodec` to an `ANativeWindow` backed by an OpenXR Android surface swapchain with no app-managed `AHardwareBuffer` copy—the same zero-copy architecture Spatial SDK's direct-to-surface panel already provides in Kotlin.
  - `jellyfin-client` uses async `tokio` + `reqwest` + `rustls` (Quick Connect, items, `PlaybackInfo`, session reporting).
- **`quest-jellyfin-3d`**: `quest-jellyfin-player` (~4.6k LOC for format/projection/virtual screen) and `quest-app` (~3.9k LOC OpenXR immersive layers via `openxr` + `ash` + hand-written `jni`).
  - Playback still uses Java `android.media.MediaPlayer` (`VrActivity.java`) rendering into the Rust-created OpenXR surface swapchain, with a Java `HttpMediaDataSource`, subtitles, track selection, and a 16-file Java panel UI.
  - Crosses JNI via a coarse JSON-string RPC (`nativeRequest`).
- **Plex Gap:** No Rust Plex client crate exists in `questkit` or `quest-jellyfin-3d`.

`quest-jellyfin-3d` demonstrates that Rust works well on Quest for OpenXR layer geometry and API clients; it does not demonstrate that Rust decoding or rendering outperforms MediaCodec + direct-to-compositor surfaces.

---

## Option A: Full Native Rust/OpenXR Rewrite

### Scope of Rewrite

1. **Renderer & Scene Graph:** Replace Meta Spatial SDK's native renderer, ECS, glTF loader, PBR pipeline, and custom-shader toolchain. Port all 18 Earth/solar GLSL shaders and rebuild the Earth, solar system, orbital visitor, lounge, seating preset, and hole-punch layering systems (either via Bevy + `bevy_mod_openxr` / `wgpu`, or a custom `ash`/Vulkan renderer on `xr-core`).
2. **UI Panels:** Replace all Jetpack Compose panels (`LibraryPanel.kt`, player bar, subtitles, settings, Earth exploration menus) with an immediate-mode UI rendered to textures (e.g., `egui`) or a custom HUD atlas, and re-tune VR comfort and hit targets.
3. **Input & Locomotion:** Reimplement hand microgesture locomotion (currently one Spatial SDK system), ISDK grab/poke, `ScreenGrip.kt` (833 LOC), controller stick handling, teleport arcs, and locomotion pads.
4. **Video Playback:** Media3 currently handles HLS, track selection, subtitle cues, decoder fallback, and the Plex `ORIGINAL → UHD HLS → 1080p` fallback ladder. NDK `AMediaExtractor` does not natively handle HLS, so Option A must either build/maintain a Rust HLS/DASH demuxer or retain a Java/Kotlin player shim (as `quest-jellyfin-3d` does), defeating the "pure Rust" goal in the core playback path.
5. **Media-Server Clients:** Reuse `questkit`'s `jellyfin-client`, and author a new `plex-client` crate (~521 Kotlin LOC → ~700–900 Rust LOC + tests).
6. **Tests & Validation:** The 6,403 LOC of JUnit/Robolectric/Compose tests do not port directly and must be replaced with Rust unit tests plus on-device smoke harnesses.

### Effort, Risk & Retest Surface

- **Effort:** **Large — ~14–24 weeks** of focused work (estimate based on LOC and subsystem count; AI-assisted coding speeds up drafting but not headset integration and visual/comfort validation).
- **Risk:** **High.**
  - High regression surface across scenes, lighting/shaders, hand gestures, Compose UI, and playback fallback ladders.
  - Engine maturity risk: Bevy's Quest XR path is still maturing (a single community Quest datapoint on Bevy 0.12 reported ~19k static cubes at 72 fps vs. Unity 50k / Godot 70k in `bevy#11789` — anecdotal, not a benchmark of this app). A custom `ash`/Vulkan renderer transfers full ownership of foveation, MSAA, and swapchain correctness to the app.
  - Loss of Spatial SDK platform features (DRM panels, passthrough, MRUK, future Quest runtime integrations).
- **Headset Retest Surface:** **Everything** — every environment, shader/lighting state, hand locomotion, screen grip/resize, all panels, Plex and Jellyfin playback ladders, HDR/DV labels, SBS/OU modes, subtitles, audio tracks, resume/reconnect, cold start, and suspend/resume.

---

## Option B: Kotlin App + Rust Shared Core over JNI/UniFFI

Keep Meta Spatial SDK, Jetpack Compose, and Media3 ExoPlayer. Move only logic that is duplicated across apps or genuinely shareable:

| Candidate | Today (Kotlin / App) | Rust Source | Verdict |
| --- | --- | --- | --- |
| 3D format / eye-order / projection detection | `Stereo3D.kt` (127 LOC) | `rust/theatre-format` (aligned with `xr-video::format`) | **Done (Stage 1, PR #27).** Pure logic, zero runtime dependencies, eliminates drift. |
| Jellyfin API client | `JellyfinClient.kt` (896 LOC) | `questkit`'s `jellyfin-client` | **Maybe (Stage 2).** Worth doing only if maintaining a single client codebase across both apps outweighs APK/async-bridge complexity. |
| Plex API client | `PlexClient.kt` (521 LOC) | None (would require a new crate) | **Later.** Only worthwhile if `quest-jellyfin-3d` or `questkit` needs Plex support. |
| Video decode path | Media3 → Spatial SDK surface | `xr-video` `AMediaCodec` | **No.** Same hardware decoder and zero-copy compositor path; loses Media3 HLS/subtitle/fallback stack. |
| Render & compositor | Spatial SDK native renderer | `xr-core` OpenXR layers | **No.** Spatial SDK already executes rendering in native C++. |
| 8K cloud-map generation | `WeatherCloudMap.kt` (169 LOC) | None | **Fix in place first.** Profile on Quest 3; move to GPU/coarser grid, or native buffer only if traces prove CPU-bound. |

### Binding Strategy: Hand-Written JNI vs. UniFFI

- **Hand-written JNI (`jni` crate):** Minimal surface, zero extra runtime, full control over panic safety (`catch_unwind`) and wire representation. Stage 1 (`rust/theatre-core-jni`) exposes two static JNI entry points returning packed `jint` values with `libtheatre_core.so` packaged for `arm64-v8a` and host-built for JVM/Robolectric tests.
- **UniFFI:** Generates typed Kotlin bindings automatically, which pays off for rich DTO surfaces (e.g., `MediaSource` / Jellyfin models). Historically, UniFFI's Kotlin bindgen used JNA, which adds per-call marshalling/copy overhead (`uniffi-rs#2229`). A JNI-based Kotlin bindgen (`uniffi-rs#2911`) reports ~7–8 ns primitive calls in benchmarks; verify its stable release status before adopting it.
- **Practical impact:** All candidate calls in Option B occur a few times per browse or playback action (never per-frame), so FFI crossing overhead is negligible either way. Keep hand-written JNI for small primitives (`theatre-format`); evaluate UniFFI (preferring JNI-backed bindgen) or a coarse JSON RPC only if Stage 2 crosses with full `MediaSource` models.

### Effort, Risk & Retest Surface

- **Effort (estimates):**
  - **Stage 1 (format detection only):** **S — ~1 week** *(landed in PR #27)*.
  - **Stage 1 + Jellyfin client:** **M — ~3–5 weeks**.
  - **Adding a new `plex-client` crate:** **+2–3 weeks**.
- **Risk:** **Low–Medium.**
  - Build toolchain dependency: APK builds require Rust, the `aarch64-linux-android` target, and `cargo-ndk` (already wired in `app/build.gradle.kts` alongside the existing `ndkBuild` step for `hands.cpp`; CI integration is tracked in #7).
  - Binary & runtime footprint (Stage 2+): bundling `tokio` + `reqwest` + `rustls` increases APK size by an estimated few MB (unmeasured) and introduces a second HTTP/TLS stack alongside Media3.
  - Async ↔ Kotlin coroutine bridging and `questkit` version coupling (Stage 2+).
  - Host testability: Robolectric cannot load Android `arm64-v8a` `.so` files, requiring either a host-compiled `.so` (implemented in Stage 1 via `buildRustCoreHost` and per-ClassLoader temp-copy fallback in `NativeStereo3D`) or a fake behind `MediaSource`.
- **Headset Retest Surface:** **Narrow.**
  - Stage 1: verify `libtheatre_core.so` loads on Quest 3, 3D titles select the right `StereoMode` (`HSBS`/`FSBS`/`HOU`/`FOU`, eye order, `MV-HEVC` refusal), and mono titles stay flat.
  - Stage 2 (if adopted): Jellyfin Quick Connect/sign-in, browse, resume, progress reporting, and direct-play vs. HLS fallback.
  - Scenes, shaders, hand locomotion, grip/resize, and Compose UI remain untouched.

---

## Performance on Quest: Where Time Actually Goes

Quest frame budgets are **13.9 ms at 72 Hz**, **11.1 ms at 90 Hz**, and **8.3 ms at 120 Hz**.

| Dimension | What Sets the Limit Today | Option A (Full Rust) | Option B (Shared Core) |
| --- | --- | --- | --- |
| **Video decode** | Qualcomm hardware `MediaCodec` | **~0** (same hardware decoder) | **0** |
| **Video presentation** | Spatial SDK direct-to-compositor surface | **~0** (same OpenXR surface swapchain shape) | **0** |
| **App frame GPU** | Scene content (e.g., 979k-triangle chair GLB, 8K Earth/4K cloud textures, shaders) | Gains only if custom renderer outperforms Spatial SDK | **0** |
| **App frame CPU** | Spatial SDK's native C++ core + per-frame Kotlin systems | Small (removes Kotlin/JNI frame orchestration) | **0** (no per-frame FFI calls) |
| **GC pauses** | ART concurrent-copying GC on Kotlin allocations | Removes ART GC from frame loop | **0** |
| **JNI crossings** | `NativeHands.nativeRead` + Spatial SDK internal calls | Removed | +handful of calls per browse/play (negligible) |
| **CPU hot loops** | `WeatherCloudMap.build` (8192×4096 bitmap; peak overlap already reduced by 56 MiB in Oct 22 pass) | NEON/`rayon` speedup possible | Single native call possible *only if* Quest trace proves CPU-bound |
| **Cold startup** | ART + Spatial SDK init + asset loading | Potentially faster | Slightly *worse* (`dlopen` + library init, minor) |
| **Memory (RSS)** | Decoded bitmaps & GPU textures | Saves ART heap overhead | **~0** (adds small `.so`; Stage 2 adds tokio/rustls) |
| **Battery / thermals** | Display, hardware video decode block, GPU | Marginal CPU delta | **~0** |

**Bottom line:** Rust buys almost nothing for movie playback because decoding is hardware-accelerated and composition is handled by the Quest runtime. The levers that actually move frame time, memory, and battery are language-independent: scene GPU cost (chair triangle count, texture sizes, shader complexity, foveation, refresh rate), avoiding 8K CPU bitmap churn, and keeping per-frame Kotlin paths allocation-free.

---

## Staged Plan & Current Status

0. **Stage 0 — Measure on Quest 3 first *(Pending — requires physical headset)*:**
   - Run OVR Metrics Tool (FPS, App GPU time, CPU/GPU level, memory) and capture a Perfetto trace via MQDH across five scenarios: (a) idle Earth scene, (b) 4K HEVC direct play, (c) HSBS 3D playback, (d) cloud-map rebuild, (e) cold start.
   - Check whether ART GC pauses align with dropped frames and measure real on-device cloud-build cost.
   - Commit the baseline numbers to `art/validation/PERFORMANCE_BASELINE.md`.
1. **Stage 1 — Share 3D format detection *(Code landed in PR #27; on-device check pending)*:**
   - `rust/theatre-format` + `rust/theatre-core-jni` wired into `Stereo3D.kt` over JNI.
   - Remaining verification: install on Quest 3 and confirm `libtheatre_core.so` loads cleanly and routes 3D/mono `StereoMode` as expected.
   - Known minor edge case from PR #27 differential testing: filenames containing `U+212A` (KELVIN SIGN) immediately adjacent to a 3D tag differ from the old Kotlin Unicode lowercase behavior because Rust lowercases ASCII only.
2. **Stage 2 — Jellyfin client consolidation *(Gated on Josh's decision)*:**
   - Only if Josh wants a single client codebase across `meta-theatre` and `quest-jellyfin-3d`: swap `JellyfinClient.kt` behind `MediaSource` to call `questkit`'s `jellyfin-client`, keeping Media3 for playback.
   - Re-evaluate UniFFI (JNI bindgen) vs. coarse JSON RPC before writing bindings for the larger `MediaSource` surface.
   - Add a `plex-client` crate to `questkit` only if `quest-jellyfin-3d` needs Plex support.
3. **Stage 3 — Fix measured hot spots in place *(Gated on Stage 0 traces)*:**
   - Address whatever the Perfetto/OVR Metrics traces actually identify (e.g., moving `WeatherCloudMap` work to GPU/coarser grid, reducing chair GLB triangle count, or using a targeted native buffer only if CPU-bound).
4. **Do not move decode or render paths.** Revisit Option A only if Meta Spatial SDK itself becomes a hard blocker (e.g., a required compositor feature it refuses to expose, or traces proving Spatial SDK overhead blows the frame budget).

---

## Unverified Assumptions & Estimates

- All effort figures (Option A: 14–24 weeks; Option B stages) are engineering estimates derived from LOC and subsystem scope, not measured team velocity.
- No awake-headset Quest 3 numbers exist yet for `meta-theatre` (FPS, CPU/GPU frame time, RSS, cold start, battery/thermals); the performance table reasons from architecture, not device traces.
- APK size and startup impact of adding `tokio` + `reqwest` + `rustls` in Stage 2 are unmeasured estimates.
- Stable release status of UniFFI's JNI-based Kotlin bindgen (`uniffi-rs#2911`) has not been verified for the target toolchain.
- The Bevy Quest performance datapoint (`bevy#11789`) is a single community report on Bevy 0.12, not a benchmark of this app.
- Potential NEON/`rayon` speedup for `WeatherCloudMap` is unmeasured.
- Spatial SDK internal per-frame JNI cadence is inferred from Meta's public documentation, not profiled traces.

---

## References

- **Repository files:**
  - [app/build.gradle.kts](../../app/build.gradle.kts) & [gradle/libs.versions.toml](../../gradle/libs.versions.toml)
  - [rust/Cargo.toml](../../rust/Cargo.toml), [rust/theatre-format/src/lib.rs](../../rust/theatre-format/src/lib.rs), [rust/theatre-core-jni/src/lib.rs](../../rust/theatre-core-jni/src/lib.rs)
  - [Stereo3D.kt](../../app/src/main/java/casa/archer/metatheatre/Stereo3D.kt), [VideoPresentation.kt](../../app/src/main/java/casa/archer/metatheatre/VideoPresentation.kt), [ScreenPlayer.kt](../../app/src/main/java/casa/archer/metatheatre/ScreenPlayer.kt)
  - [MediaSource.kt](../../app/src/main/java/casa/archer/metatheatre/MediaSource.kt), [PlexClient.kt](../../app/src/main/java/casa/archer/metatheatre/PlexClient.kt), [JellyfinClient.kt](../../app/src/main/java/casa/archer/metatheatre/JellyfinClient.kt)
  - [WeatherCloudMap.kt](../../app/src/main/java/casa/archer/metatheatre/WeatherCloudMap.kt), [ScreenGrip.kt](../../app/src/main/java/casa/archer/metatheatre/ScreenGrip.kt), [hands.cpp](../../app/src/main/cpp/hands.cpp)
  - [art/validation/PERFORMANCE.md](../../art/validation/PERFORMANCE.md) & [art/validation/PERFORMANCE_20261022.md](../../art/validation/PERFORMANCE_20261022.md)
- **External documentation:**
  - [Meta Spatial SDK Media Playback](https://developers.meta.com/vr/documentation/spatial-sdk/spatial-sdk-media-playback/)
  - [Meta Spatial SDK `SpatialInterface` (v0.14.0)](https://developers.meta.com/vr/reference/spatial-sdk/v0.14.0/com_meta_spatial_core_spatialinterface/)
  - [Meta Quest Performance Best Practices (OVR Metrics)](https://developers.meta.com/vr/documentation/unity/ts-ovr-best-practices/)
  - [Meta Spatial SDK Perfetto Guide](https://latest.developers.meta.com/horizon/documentation/spatial-sdk/ts-perfettoguide/)
  - [AOSP ART GC Debugging](https://source.android.com/docs/core/runtime/gc-debug)
  - [uniffi-rs#2229 (Kotlin JNA overhead)](https://github.com/mozilla/uniffi-rs/pull/2229) & [uniffi-rs#2911 (JNI-based Kotlin bindgen)](https://github.com/mozilla/uniffi-rs/pull/2911)
  - [bevy#11789 (Bevy 0.12 Quest datapoint)](https://github.com/bevyengine/bevy/pull/11789)
