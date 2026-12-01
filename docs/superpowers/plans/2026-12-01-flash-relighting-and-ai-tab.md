# Offline Flash Relighting (Level 2) & Generative AI Tab Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add offline subject-aware flash relighting (`SubjectMaskProcessor` + `uSubjectMask`/`uFlashPop` shader + `G7X Flash` preset) and a 3rd bottom `AI` tab powered by BYOK Google Gemini image-to-image editing.

**Architecture:** ML Kit Selfie Segmentation (~3 MB bundled offline model) generates a feathered subject mask whenever a photo loads, uploaded to `LookLiteRenderer` (`uSubjectMask`) for real-time and offscreen-export flash relighting (`applyFlashRelight` in `looklite_native.frag`). Separately, `WorkbenchTab.AI` in `StudioWorkbench.kt` uses a `HttpURLConnection`-based `GeminiImageClient` with a DataStore-persisted BYOK Gemini API key, sending the unedited original photo and loading the AI result onto the canvas with neutral reset and one-tap `Revert to Original`.

**Tech Stack:** Kotlin, Jetpack Compose, OpenGL ES 3.0 (GLSL `#version 300 es`), ML Kit Selfie Segmentation (`com.google.mlkit:segmentation-selfie:16.0.0-beta6`), Android DataStore Preferences, `HttpURLConnection`, Google Gemini REST API.

**Spec:** `docs/superpowers/specs/2026-12-01-flash-relighting-and-ai-tab-design.md`

## Global Constraints

- Offline ML Kit model must be bundled (`segmentation-selfie:16.0.0-beta6`), zero network required for Level 2 flash presets.
- Segmentation must run asynchronously (`Dispatchers.Default`), never blocking the UI thread or GL thread.
- Existing non-flash presets must remain unchanged (`flashPop = 0f` by default).
- Export (`LookLiteRenderer.renderOffscreen`) must bind `uSubjectMask` and `uFlashPop` identically to live preview.
- AI `Generate` always uses the unedited pre-AI original photo (max 1536px JPEG), resets active preset/sliders to neutral on success, and supports `Revert to Original`.

## Review Focus

- Photo with **no person / empty subject mask**: `SubjectMaskProcessor` returns `null` (or `uHasSubjectMask = 0`) and `applyFlashRelight` falls back to a soft radial center mask without crashing or darkening the entire image.
- **Full-res export** with `flashPop > 0`: `renderOffscreen()` binds `uSubjectMask` on texture unit 2 so exported image matches preview.
- **Repeated AI `Generate` calls**: second `Generate` still sends `preAiOriginalBitmap` (not the first AI output) and `Revert to Original` restores `preAiOriginalBitmap` + pre-AI preset/sliders.
- **Invalid/missing Gemini API key or non-200 HTTP response**: `GeminiImageClient` returns a `Result.failure` with a clear message instead of throwing an uncaught exception.
- **CustomLook DataStore backward compatibility**: old saved JSON without `"flashPop"` defaults cleanly to `0f`.

---

### Task 1: Add ML Kit Dependency & `SubjectMaskProcessor`

**Files:**
- Modify: `app/build.gradle:76-89`
- Create: `app/src/main/java/app/looklite/android/engine/SubjectMaskProcessor.kt`

**Interfaces:**
- Produces: `object SubjectMaskProcessor { suspend fun generateSubjectMask(bitmap: Bitmap): Bitmap? }`

- [ ] **Step 1: Add ML Kit Selfie Segmentation dependency in `app/build.gradle`**

Add `implementation 'com.google.mlkit:segmentation-selfie:16.0.0-beta6'` and `testImplementation 'junit:junit:4.13.2'` to `dependencies` in `app/build.gradle`.

- [ ] **Step 2: Create `SubjectMaskProcessor.kt`**

Implement `SubjectMaskProcessor.generateSubjectMask(bitmap: Bitmap): Bitmap?` on `Dispatchers.Default`:
1. Downscale input `bitmap` to max 512px on the long edge (preserving aspect ratio).
2. Run `Segmentation.getClient(SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).enableRawSizeMask().build())` via `suspendCancellableCoroutine`.
3. Extract `SegmentationMask` (`ByteBuffer` of floats `[0f..1f]`, width, height). If max confidence `< 0.15f`, return `null` (so shader uses radial fallback).
4. Convert float confidence into an `ARGB_8888` `Bitmap` (writing `(conf * 255).toInt()` into R, G, B, A) and apply a fast 2-pass separable box blur (radius ~4px on the mask resolution) so subject edges transition smoothly without haloing.
5. Recycle intermediate scaled bitmaps and return the mask `Bitmap`.

- [ ] **Step 3: Verify Gradle sync and Kotlin compilation**

Run: `JAVA_HOME=/home/soju/.jdks/jbr-21.0.11 ANDROID_HOME=/home/soju/Android/Sdk ./gradlew compileReleaseKotlin`
Expected: `BUILD SUCCESSFUL`

- [ ] **Step 4: Commit**

```bash
git add app/build.gradle app/src/main/java/app/looklite/android/engine/SubjectMaskProcessor.kt
git commit -m "feat(engine): add ML Kit SubjectMaskProcessor for offline subject segmentation"
```

---

### Task 2: Wire `flashPop` & `uSubjectMask` into Models, Preferences, Shader, Renderer & Adjust UI

**Files:**
- Modify: `app/src/main/java/app/looklite/android/model/PresetModels.kt:48-70`
- Modify: `app/src/main/java/app/looklite/android/data/StudioPreferences.kt:59-130`
- Modify: `app/src/main/java/app/looklite/android/data/PresetCatalog.kt`
- Modify: `app/src/main/assets/shaders/looklite_native.frag`
- Modify: `app/src/main/java/app/looklite/android/engine/LookLiteRenderer.kt`
- Modify: `app/src/main/java/app/looklite/android/ui/components/StudioWorkbench.kt`
- Modify: `app/src/main/res/values/strings.xml` and `app/src/main/res/values-in/strings.xml`

**Interfaces:**
- Consumes: `SubjectMaskProcessor.generateSubjectMask(Bitmap): Bitmap?`
- Produces:
  - `SliderValues.flashPop: Float = 0f`
  - `LookLiteRenderer.setSubjectMask(mask: Bitmap?)`
  - `StudioPreferences.geminiApiKeyFlow: Flow<String>` and `suspend fun saveGeminiApiKey(key: String)`

- [ ] **Step 1: Update `SliderValues`, `StudioPreferences`, and `PresetCatalog`**

1. In `PresetModels.kt`, add `val flashPop: Float = 0f` to `SliderValues`.
2. In `StudioPreferences.kt`:
   - Serialize/deserialize `"flashPop"` (`optDouble("flashPop", 0.0).toFloat()`) in `CustomLook` JSON.
   - Add `Keys.GEMINI_API_KEY = stringPreferencesKey("gemini_api_key")`, `geminiApiKeyFlow: Flow<String>`, and `suspend fun saveGeminiApiKey(key: String)`.
3. In `PresetCatalog.kt`:
   - Parse `"flash_pop"` in `parseSliders(...)`.
   - Add swatch color for `"instant.g7x_flash" to Pair(0xFF1F2733, 0xFFF7D9C8)`.

- [ ] **Step 2: Add `uSubjectMask`, `uHasSubjectMask`, `uFlashPop`, and `applyFlashRelight` to `looklite_native.frag`**

1. Declare `uniform sampler2D uSubjectMask;`, `uniform int uHasSubjectMask;`, `uniform float uFlashPop;`.
2. Implement `applyFlashRelight(vec3 c, vec2 uv, float amount)`:
   - Return `c` if `amount <= 0.0`.
   - Compute `float t = clamp(amount / 100.0, 0.0, 1.0);`
   - Sample `m = uHasSubjectMask == 1 ? texture(uSubjectMask, uv).r : clamp(1.0 - smoothstep(0.18, 0.82, length((uv - 0.5) * vec2(1.0, 0.85))), 0.0, 1.0);`
   - Subject (`m`): lift exposure (`* (1.0 + 0.24 * t * m)`), gentle clean neutral-warm skin highlight pop, and mild fluorescent green/magenta neutralization on bright regions.
   - Background (`1.0 - m`): smooth exposure falloff (`* mix(1.0, 0.68, t * (1.0 - m))`) + deeper shadow rolloff so the subject pops forward.
3. Call `c = applyFlashRelight(c, vUv, uFlashPop);` in `main()` right before `applyClarityGlowSharp`.

- [ ] **Step 3: Upload and bind `uSubjectMask` & `uFlashPop` in `LookLiteRenderer.kt`**

1. Add `subjectMaskTexId`, `pendingSubjectMask: Bitmap?`, `hasSubjectMask: Boolean`, and `setSubjectMask(bitmap: Bitmap?)`.
2. Cache `"uSubjectMask"`, `"uHasSubjectMask"`, `"uFlashPop"` in `cacheUniformLocations()`.
3. Upload `pendingSubjectMask` on the GL thread when dirty, bind `uSubjectMask` on `GL_TEXTURE2` in both `onDrawFrame` and `renderOffscreen`, and set `uHasSubjectMask` and `uFlashPop`.

- [ ] **Step 4: Add `Flash Pop` slider to `AdjustSubTab.LIGHT` in `StudioWorkbench.kt`**

Add `DetentSliderRow(label = stringResource(R.string.slider_flash_pop), value = sliders.flashPop, min = 0f, max = 100f, defaultValue = 0f, ...)` in `AdjustSubTab.LIGHT` and add `slider_flash_pop` (`Flash Pop`) to `values/strings.xml` and `values-in/strings.xml`.

- [ ] **Step 5: Verify build**

Run: `JAVA_HOME=/home/soju/.jdks/jbr-21.0.11 ANDROID_HOME=/home/soju/Android/Sdk ./gradlew compileReleaseKotlin`
Expected: `BUILD SUCCESSFUL`

- [ ] **Step 6: Commit**

```bash
git add app/src/main/
git commit -m "feat(shader): add subject-aware flash relighting shader, renderer mask binding, and Flash Pop slider"
```

---

### Task 3: Create `G7X Flash` 33³ LUT, Upgrade `Ricoh Flash` / `Flash Canon`, and Wire Mask in `MainActivity`

**Files:**
- Create: `app/src/main/assets/luts/instant.g7x_flash.cube`
- Modify: `app/src/main/assets/presets.json`
- Modify: `app/src/main/java/app/looklite/android/MainActivity.kt`

**Interfaces:**
- Consumes: `SubjectMaskProcessor.generateSubjectMask`, `LookLiteRenderer.setSubjectMask`

- [ ] **Step 1: Generate `instant.g7x_flash.cube` (33³ LUT)**

Write a small Python script (run once, not committed) to generate `app/src/main/assets/luts/instant.g7x_flash.cube` (`LUT_3D_SIZE 33`) tuned for Canon G7X with flash:
- Clean neutral-warm whites (counteracts indoor fluorescent blue/magenta/green cast).
- Bright, porcelain-peach skin midtone lift without orange muddiness.
- Crisp deep blacks (`S-curve` shadow anchor) and punchy denim/primary saturation.

- [ ] **Step 2: Register `instant.g7x_flash` (`G7X Flash`) and update `rico.flash` & `instant.flash_canon` in `presets.json`**

1. Insert `instant.g7x_flash` at the top of `"camera_system": "instant"` in `presets.json` with `default_sliders`: `flash_pop: 72`, `natural_skin: 25`, `clarity: 16`, `vignette: 12`, `contrast: 10`, `highlights: -10`, `shadows: 12`.
2. Add `"flash_pop": 55` to `rico.flash` and `"flash_pop": 60` to `instant.flash_canon`.

- [ ] **Step 3: Wire `SubjectMaskProcessor` into `MainActivity.kt`**

Whenever a photo bitmap is loaded (gallery pick or RAW decode) or updated by AI, launch a coroutine (`Dispatchers.Default`) calling `SubjectMaskProcessor.generateSubjectMask(bitmap)` and pass the result to `renderer.setSubjectMask(mask)` + `glView?.requestRender()`.

- [ ] **Step 4: Verify build**

Run: `JAVA_HOME=/home/soju/.jdks/jbr-21.0.11 ANDROID_HOME=/home/soju/Android/Sdk ./gradlew compileReleaseKotlin`
Expected: `BUILD SUCCESSFUL`

- [ ] **Step 5: Commit**

```bash
git add app/src/main/assets/luts/instant.g7x_flash.cube app/src/main/assets/presets.json app/src/main/java/app/looklite/android/MainActivity.kt
git commit -m "feat(presets): add G7X Flash 33-cube LUT and wire subject mask in MainActivity"
```

---

### Task 4: Implement `GeminiImageClient`, Unit Tests, and API Key Settings UI

**Files:**
- Create: `app/src/main/java/app/looklite/android/data/GeminiImageClient.kt`
- Create: `app/src/test/java/app/looklite/android/data/GeminiImageClientTest.kt`
- Modify: `app/src/main/java/app/looklite/android/ui/components/SettingsBottomSheet.kt`
- Modify: `app/src/main/java/app/looklite/android/MainActivity.kt` (pass `geminiApiKey` & `onSaveGeminiApiKey` to `SettingsBottomSheet`)
- Modify: `app/src/main/res/values/strings.xml` and `app/src/main/res/values-in/strings.xml`

**Interfaces:**
- Produces:
  - `object GeminiImageClient { suspend fun editImage(apiKey: String, sourceBitmap: Bitmap, prompt: String): Result<Bitmap> }`
  - `internal fun buildRequestJson(base64Jpeg: String, prompt: String): String`
  - `internal fun extractBase64Image(responseJson: String): Result<String>`

- [ ] **Step 1: Write failing unit tests in `GeminiImageClientTest.kt`**

Test `buildRequestJson` (includes `responseModalities: ["IMAGE", "TEXT"]`, `inlineData` with `image/jpeg`, and prompt text) and `extractBase64Image` (extracts `inlineData.data` from valid Gemini JSON, returns clear `Result.failure` on `error.message` or missing image part).

- [ ] **Step 2: Run unit test to verify it fails**

Run: `JAVA_HOME=/home/soju/.jdks/jbr-21.0.11 ANDROID_HOME=/home/soju/Android/Sdk ./gradlew testReleaseUnitTest`
Expected: FAIL (`Unresolved reference: GeminiImageClient`)

- [ ] **Step 3: Implement `GeminiImageClient.kt`**

Implement `buildRequestJson`, `extractBase64Image`, and `editImage(apiKey, sourceBitmap, prompt)` using `HttpURLConnection` (`connectTimeout = 20_000`, `readTimeout = 60_000`) against `https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash-exp-image-generation:generateContent?key=$apiKey`, downscaling `sourceBitmap` to max 1536px JPEG (quality 90) and decoding returned base64 bytes via `BitmapFactory.decodeByteArray`.

- [ ] **Step 4: Run unit tests to verify they pass**

Run: `JAVA_HOME=/home/soju/.jdks/jbr-21.0.11 ANDROID_HOME=/home/soju/Android/Sdk ./gradlew testReleaseUnitTest`
Expected: PASS

- [ ] **Step 5: Add Gemini API Key section to `SettingsBottomSheet.kt`**

Add a `Gemini API Key (BYOK)` section with masked input (`PasswordVisualTransformation`), Save/Clear action, and a clickable link/hint to `https://aistudio.google.com/apikey`. Wire `geminiApiKey` + `onSaveGeminiApiKey` from `MainActivity.kt` via `StudioPreferences`.

- [ ] **Step 6: Commit**

```bash
git add app/src/main/ app/src/test/
git commit -m "feat(ai): add BYOK GeminiImageClient, unit tests, and API key settings"
```

---

### Task 5: Add 3rd Bottom Tab (`AI`) & Full Canvas Integration

**Files:**
- Modify: `app/src/main/java/app/looklite/android/ui/components/StudioWorkbench.kt`
- Modify: `app/src/main/java/app/looklite/android/MainActivity.kt`
- Modify: `app/src/main/res/values/strings.xml` and `app/src/main/res/values-in/strings.xml`

**Interfaces:**
- Consumes: `GeminiImageClient.editImage`, `StudioPreferences.geminiApiKeyFlow`, `SubjectMaskProcessor.generateSubjectMask`

- [ ] **Step 1: Extend `WorkbenchTab` to `LOOKS, ADJUST, AI` in `StudioWorkbench.kt`**

1. Add `WorkbenchTab.AI` tab item in the bottom bar (`Icons.Rounded.AutoAwesome`, label `AI`).
2. Add `AiPanel` composable with:
   - Missing-key notice card with "Buka Pengaturan" / "Open Settings" button if `geminiApiKey.isBlank()`.
   - Curated prompt preset chips (12 viral Threads-style prompts, all preserving face features):
     1. `G7X Flash`: `"Without changing the face features, make this photo look like it was taken on a Canon G7X with direct flash, bright clean skin, crisp contrast, and natural background flash falloff."`
     2. `Meitu Flash`: `"Without changing the face features, apply a viral Meitu studio flash look with bright porcelain-clean skin, soft highlight glow, neutral whites, and crisp subject pop."`
     3. `Ricoh GR Flash`: `"Without changing the face features, make this look like a Ricoh GR snapshot with direct on-camera flash, deep punchy blacks, crisp street contrast, and cool-ivory skin tone."`
     4. `Y2K Digicam`: `"Without changing the face features, transform this into a 2000s Y2K CCD digital camera photo with harsh direct flash, slightly cool nostalgic tones, and crisp flash highlights."`
     5. `Disposable 35mm`: `"Without changing the face features, make this look like a disposable 35mm film camera shot with flash, warm Kodak-like skin tones, soft shadow lift, and subtle analog grain."`
     6. `Night Street Flash`: `"Without changing the face features, relight this as a nighttime street flash portrait with bright crisp foreground illumination, dark moody background falloff, and vivid night colors."`
     7. `Douyin Soft Flash`: `"Without changing the face features, give this a soft Douyin portrait flash aesthetic with translucent radiant skin, rosy-peach cheeks, and dreamy soft highlight bloom."`
     8. `Indoor Neon Fix`: `"Without changing the face features, remove harsh indoor fluorescent color casts and relight as a clean Canon G7X flash photo with pure neutral whites and vibrant true-to-life colors."`
     9. `Cafe Warm Flash`: `"Without changing the face features, make this look like a cozy evening cafe snapshot taken with a compact camera flash, warm golden highlights, clean skin, and rich shadows."`
     10. `Editorial B&W Flash`: `"Without changing the face features, convert this into a high-contrast editorial black and white direct flash photograph with crisp highlights, deep blacks, and fine silver grain."`
     11. `Sunset Fill Flash`: `"Without changing the face features, balance this with a golden-hour fill flash look, keeping the warm sunset background rich while brightening the subject cleanly."`
     12. `Clean Studio Pop`: `"Without changing the face features, relight this photo with clean soft studio flash, balanced neutral white balance, crisp clothing textures, and natural skin clarity."`
   - Editable `OutlinedTextField` for custom prompt.
   - `Generate` button (with loading spinner while `isAiGenerating == true`) + `Revert to Original` button when `hasAiResult == true` + inline error text if `aiError != null`.

- [ ] **Step 2: Wire AI state & canvas lifecycle in `MainActivity.kt`**

1. Maintain `preAiOriginalBitmap: Bitmap?`, `preAiPresetId`, `preAiIntensity`, `preAiSliders`, `hasAiResult`, `isAiGenerating`, `aiError`.
2. Clear AI snapshot state whenever user picks a new photo from gallery.
3. On `Generate`:
   - Snapshot `preAiOriginalBitmap` (from `currentBitmap` if `preAiOriginalBitmap == null`) and current preset/intensity/sliders.
   - Always send `preAiOriginalBitmap` to `GeminiImageClient.editImage(geminiApiKey, source, prompt)`.
   - On success: update `currentBitmap`, `renderer.setImage(aiBitmap)`, re-run `SubjectMaskProcessor`, reset `activePresetId = "original"`, `intensity = 100`, `sliders = SliderValues()`, and regenerate preset thumbnails (`baseThumbPixels`).
4. On `Revert to Original`: restore `preAiOriginalBitmap` into `renderer.setImage(...)`, re-run `SubjectMaskProcessor`, and restore snapshotted preset/intensity/sliders.

- [ ] **Step 3: Run full verification (unit tests + release APK build)**

Run: `JAVA_HOME=/home/soju/.jdks/jbr-21.0.11 ANDROID_HOME=/home/soju/Android/Sdk ./gradlew testReleaseUnitTest assembleRelease`
Expected: `BUILD SUCCESSFUL` with all unit tests passing.

- [ ] **Step 4: Commit**

```bash
git add app/src/main/
git commit -m "feat(ui): add Generative AI bottom tab with G7X/Meitu presets and canvas integration"
```
