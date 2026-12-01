# Design Spec: Offline Flash Relighting (Level 2) & Generative AI Tab

**Date:** 2026-12-01  
**Status:** Draft (Pending Builder Check & User Approval)

## 1. Intent & Why

Pure global 3D LUTs (`.cube`) and global tone sliders cannot replicate viral on-camera flash looks (such as Meitu Flash or AI-rendered "Canon G7X with flash") because LUTs map `RGB -> RGB` identically across the entire frame. Real flash photography and Meitu-style flash edits rely on **spatial separation**: the foreground subject receives a crisp, bright, skin-clean flash pop while the background falls off darker, and indoor fluorescent color casts are neutralized.

To give LookLite users both **fast, free, 100% offline** flash relighting and **optional generative AI** editing in one app:
1. **Level 2 Offline Flash Relighting**: Use on-device subject segmentation (ML Kit Selfie Segmentation) + a subject-aware OpenGL shader (`uSubjectMask` + `uFlashPop`) so flash presets (`G7X Flash`, `Ricoh Flash`, `Flash Canon`) genuinely relight the subject and drop the background.
2. **Generative AI Bottom Tab (`AI`)**: Add a 3rd bottom tab in `StudioWorkbench` for prompt-based AI image-to-image editing using **BYOK (Bring Your Own Key)** Google Gemini API.

## 2. Goals, Non-Goals & Anti-Goals

### Goals
- Subject-aware flash relighting that runs 100% offline in real time (preview + full-res export).
- New `G7X Flash` preset in `Instant` and upgraded `Ricoh Flash` / `Flash Canon` presets using `flashPop`.
- Dedicated 3rd bottom tab `AI` with curated flash/beauty prompt chips, custom prompt input, and BYOK Gemini API key setup in `SettingsBottomSheet` (and inline prompt when key is missing).
- Seamless canvas integration: AI-generated results load onto the LookLite canvas so users can still apply LUTs, sliders, crop/rotate, compare before/after, and export.

### Non-Goals
- No LookLite-hosted backend proxy or paid subscription/billing system.
- No multi-turn conversational image chat inside the `AI` tab (single-shot prompt -> result, with ability to revert to original photo).

### Anti-Goals
- Do not block or slow down photo loading on the UI thread during segmentation.
- Do not break existing non-flash LUT presets (`flashPop = 0f` by default).

## 3. Approaches Considered

### Flash Relighting
1. **Shader-only radial vignette (Level 1)**: Brightens center, darkens edges. *Rejected*: fails whenever the subject is off-center or full-body.
2. **On-device ML Kit Selfie Segmentation + Flash Shader (Level 2 — Chosen)**: ~3 MB bundled offline model generates a soft subject mask texture (`uSubjectMask`) on photo load, with radial center fallback if no person is detected. Real-time, free, offline, and works regardless of subject position.
3. **Cloud AI only (Level 3)**: Accurate but requires internet, quota, and seconds of latency per edit.

### Generative AI Tab
1. **BYOK Google Gemini API (Opsi A — Chosen by user)**: User pastes their own free/paid Gemini API key from Google AI Studio into Settings (`DataStore`). Zero server cost/maintenance for the developer.
2. **Developer-hosted backend proxy (Opsi B)**: No key needed for users, but requires hosting and paying for user API usage.

## 4. Detailed Architecture

### 4.1 Offline Subject Segmentation & Flash Shader
- **Dependency (`app/build.gradle`)**: Add `com.google.mlkit:segmentation-selfie:16.0.0-beta6` (bundled offline model).
- **Mask Generation (`SubjectMaskProcessor.kt`)**:
  - Runs on `Dispatchers.Default` when a new photo bitmap is loaded in `MainActivity.kt`.
  - Produces a feathered grayscale `Bitmap` (scaled down, e.g. max 512px on long edge, with soft edge blur so transitions between subject and background have no harsh halo).
  - Uploads to `LookLiteRenderer` as an OpenGL texture (`uSubjectMask`, `uHasSubjectMask`).
- **Shader (`looklite_native.frag`) & Renderer (`LookLiteRenderer.kt`)**:
  - Add `uniform float uFlashPop;` (`0f..100f`), `uniform sampler2D uSubjectMask;`, `uniform int uHasSubjectMask;`.
  - Add `applyFlashRelight(vec3 c, vec2 uv, float amount)` in `main()` right before `applyClarityGlowSharp`:
    - Mask value `m`: sampled from `uSubjectMask` when `uHasSubjectMask == 1`; if `uHasSubjectMask == 0` (or mask is empty), falls back to a soft radial center mask.
    - Subject (`m -> 1`): subtle exposure/whites lift, crisp midtone punch, and mild neutral-warm highlight cleanup (counteracting indoor fluorescent magenta/green cast).
    - Background (`m -> 0`): smooth exposure falloff (`-0.25` to `-0.45` stops scaled by `amount`) and deeper shadows.
  - Ensure `renderOffscreen()` binds `uSubjectMask` so exported photos match the live preview.
- **Model & UI**:
  - Add `val flashPop: Float = 0f` to `SliderValues` (`PresetModels.kt`), `StudioPreferences.kt` custom look JSON, `PresetCatalog.kt` (`"flash_pop"`), and a `Flash Pop` slider under `AdjustSubTab.LIGHT` (or `FX`) in `StudioWorkbench.kt`.
  - Add `instant.g7x_flash` (`G7X Flash`) with a new 33³ `.cube` LUT + default `flashPop`, `naturalSkin`, `clarity`, and `vignette`. Update `rico.flash` and `instant.flash_canon` defaults to enable `flashPop`.

### 4.2 Generative AI Bottom Tab (`AI`)
- **Manifest**: Add `<uses-permission android:name="android.permission.INTERNET" />` in `AndroidManifest.xml`.
- **Preferences (`StudioPreferences.kt`) & Settings (`SettingsBottomSheet.kt`)**:
  - Store `gemini_api_key` in `DataStore` (`stringPreferencesKey("gemini_api_key")`).
  - Add a Gemini API Key input row in `SettingsBottomSheet.kt` (masked input + save/clear + hint linking to Google AI Studio).
- **API Client (`GeminiImageClient.kt`)**:
  - Uses `java.net.HttpURLConnection` on `Dispatchers.IO` (no heavy HTTP dependencies).
  - Sends the current photo (resized to max 1536px JPEG) + prompt to Gemini `generateContent` endpoint with `responseModalities: ["IMAGE", "TEXT"]`.
  - Parses returned base64 image into a `Bitmap` and surfaces clear error messages for missing/invalid key, quota limits, network failures, or safety blocks.
- **Workbench UI (`StudioWorkbench.kt` & `MainActivity.kt`)**:
  - Extend `WorkbenchTab` to `LOOKS, ADJUST, AI`.
  - `AiPanel`:
    - Shows an inline "Set Gemini API Key" card if no key is saved yet.
    - Prompt preset chips (e.g., *G7X Flash*, *Meitu Flash*, *Clean Studio*, *90s Digicam*) that populate an editable prompt text field.
    - `Generate` button with loading indicator + `Revert to Original` button whenever an AI-generated image is active on the canvas.
    - Keep the original pre-AI photo URI/bitmap in memory so the user can revert cleanly at any time.

### 4.3 AI State & Image Lifecycle (Design Calls)
- **Input to Gemini**: Always send the **unedited original photo** (`preAiOriginalBitmap`, resized to max 1536px JPEG), including when re-running `Generate` with a different prompt, so repeated generations never compound AI compression/artifacts and active LUTs are never double-applied.
- **On AI Result Received**: Snapshot pre-AI preset/intensity/sliders, load the AI-generated bitmap as the active canvas image, and **reset active LUT/sliders to neutral** so the AI result displays cleanly before optional LookLite grading on top. Re-run `SubjectMaskProcessor` on the new bitmap.
- **Before/After & Revert**: `Hold for Original` / `Split View` compares against the active base image on canvas (the ungraded AI image when layering LUTs on top); tapping `Revert to Original` restores `preAiOriginalBitmap` and the snapshotted preset/sliders.

## 5. Open Decisions / Builder Scope
- Exact tuning constants for `applyFlashRelight` and the `instant.g7x_flash.cube` LUT curve.
- Exact Gemini model ID string (use `gemini-2.0-flash-exp-image-generation` or `gemini-2.5-flash-image` with fallback/configurable model name in `GeminiImageClient.kt`).
- Exact placement of `Flash Pop` slider (`AdjustSubTab.LIGHT` vs `AdjustSubTab.FX`) — builder can place it in `LIGHT` right after `Shadows/Whites` or in `FX` with `Vignette`.
