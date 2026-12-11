# PokéGrade: project handoff

What a new session needs to pick up the work. User-facing docs are in `README.md` and `SETUP.md`.

## Working agreement
- **Work only on `main`**: commit and push there directly (the owner's instruction), not on a session branch. `workflow_dispatch` workflows run on it.
- The owner works **one feature at a time**: build it, report back, and **ask before starting the next**.
- Never put secrets in chat or commits. Keys live in GitHub repository secrets.
- APKs come from **Actions → Build Android APK → PokeGrade-apk**. A permanent upload key signs every build, so new APKs install over old ones.

## Layout
| Path | What it is |
|---|---|
| `core/` | Pure Kotlin/JVM, unit-tested (about 70 tests): grading engine (`grading/CardGrader.kt`), OCR text parser, TCGdex and Scryfall clients, picture index (`catalog/CardIndex.kt`), authenticity and back checks, pricing, PSA client, Claude clients (`ai/`), accuracy metrics (`grading/GradeAccuracy.kt`). |
| `app/` | Android app: Compose, CameraX, ML Kit OCR and barcodes, MediaPipe image embedder. `analysis/CardAnalyzer.kt` runs the pipeline; `analysis/CardRecognizer.kt` does picture recognition; `ui/` holds the screens. |
| `tools/` | Developer CLI (`grades`, `backs`), eBay scraper (`ebay/`), picture-index builder (`index/build_card_index.py`), Firebase dataset puller (`dataset/`). |
| `.github/workflows/` | `android.yml` (tests, APK and AAB, signing, bundles the published picture index and grading model); `grade-model.yml` (trains the grading model, manual); `card-index.yml` (builds picture indexes and publishes the `card-index` release, monthly); `accuracy.yml` (eBay accuracy test, manual). |

## Building and testing in a cloud session
- Android can't be built here (no SDK or Google Maven); CI builds it.
- To run core tests here, use a standalone Gradle build that includes only `:core` and `:tools`:
  - `settings.gradle.kts`: `pluginManagement { repositories { mavenCentral(); gradlePluginPortal() } }`, `include(":core")` with `projectDir` pointing at the repo's `core`, and the same for `tools`.
  - Then run `gradle :core:test`.
- Check CI with `gh api repos/Xerexos/Pokemon-grade/actions/runs?head_sha=<sha>`.
- From this sandbox, digitalgrading.ai, apps.apple.com, `data.scryfall.io` and the eBay API are blocked. Run eBay and Scryfall bulk work in GitHub Actions.

## Features done
| Area | Done |
|---|---|
| Grading | PSA-scale grade with centering, corners, edges and surface subgrades; defect map; likely-grade range; back grading; estimates for each grading company (PSA, BGS, CGC, SGC, TAG, ACE, DSG and more). |
| Photo checks | Cut-off detection, scans cropped exactly to the card, impossible-centering check, **manual outline and centering tool** (`ui/AdjustOutlineScreen.kt`). Busy playmats: candidate outlines are checked side by side (`CardGrader.sideEvidence`), and the cut-off check ignores a busy mat when the border inside the outline is plain. Tested on synthetic mats (`PlaymatTest`). |
| Authenticity | Front checks against the official scan; back checks (with a saved reference back and an optional trained model). |
| Identification | OCR in Latin, Japanese, Chinese and Korean; TCGdex lookup in the card's language. pokemontcg.io (English only) takes over when TCGdex fails, and TCGdex is skipped for two minutes after a failure (`catalog/PokemonTcgIoClient.kt`, `FallbackCatalog`). |
| Magic | Supported via Scryfall. |
| Picture recognition | Pokémon index bundled (9 MB, 20,724 cards); Magic index is an optional download (21.6 MB). |
| Trained grading model | Pipeline built: `tools crops` → `tools/model/train_grade_model.py` (MobileNetV3-Small, soft labels over grades 1-10, TFLite) → `grade-model` release → bundled by `android.yml` → `analysis/GradeModel.kt` blends it in (`core/grading/GradeModel.kt`). Workflow **Train grading model**. No model trained yet (no photos). |
| Price charts | `tools/prices/price_history.py` + `prices.yml` (daily 03:41 UTC) → `price-history` release (`index.json`, `<ptcgio set>.json.gz`, `history.tar.gz` state). App: `core/pricing/PriceHistory.kt` (matches TCGdex set id via index, or set name; numbers normalised), `ui/PriceChart.kt` (`CardPriceChart`, `ValueChart`, used in ResultScreen PriceCard and Collection summary). Pokémon English only; no graded-price history (no free source). |
| AI | "Identify with AI" and the AI second opinion, using Claude with the user's API key. |
| English version | Shown for foreign cards, with its price as a reference. |
| Prices | TCGplayer and Cardmarket; eBay sold, eBay for sale and PriceCharting links (searched in English). |
| Worth grading | Calculator, now always shown with a reason when it can't calculate. |
| Slabs | Label OCR, barcode and QR codes, PSA cert lookup and populations. |
| Collection | Scan history and collection. |
| Raw-card test set | "Track this card" on a raw card's results keeps its photo and grade; **My cards → Test set** takes the real grade when it's back and shows accuracy; re-grade all; export zip (`labels.csv` works with `tools grades <dir> --raw`). Logic in `core/grading/RawTestSet.kt`, screen `ui/TestSetScreen.kt`. |
| Shared dataset | Firebase dataset with consent and a privacy policy. |

## Waiting on the owner
1. **eBay developer keys.** The owner's eBay developer registration was **rejected** (4 Dec 2026); they may appeal through eBay's developer contact page. The training workflow also takes the shared Firebase dataset (`FIREBASE_SERVICE_ACCOUNT_JSON` secret). Earlier note: approval was pending. The owner adds the `EBAY_CLIENT_ID` and `EBAY_CLIENT_SECRET` repo secrets. Then run **Actions → Grading accuracy test** (PSA, grades 1-10, 40 per grade) and go through the report with the owner.
   - Expect a weaker result on eBay slab photos (plastic and glare).
   - Next step after that: tune the grader thresholds, or train a model, on that data.
2. **PSA API access.** PSA moved to a new Cert API (Dec 2026): `api.collectors.com/v1/developer/certificate/{cert}?sections=pop,imaging,real`, key in `x-api-key`, keys from developer.collectors.com (login required), 25 calls/day free. `PsaClient`, `pull_dataset.py` and `tools/psa/psa_cert_photos.py` try it first and fall back to the old psacard.com API. The `imaging` section isn't described in the spec yet: run **Actions → PSA cert photos → check** with a real cert to see it. Secret: `PSA_API_KEY` (old `PSA_API_TOKEN` still read). Earlier note: The API returns 403 "approved customers" until PSA approves the account (collectors-apis@collectors.com).
3. **Raw photos before grading.** The app now has a test set for this: scan raw cards and tap "Track this card" before sending them off, then enter the real grades under My cards → Test set. Ask the owner for an export once a few dozen are back, and run `tools grades <dir> --raw` on it.

## Known limits and ideas
- Busy playmats and tilted cards (up to about 7°) work in synthetic tests (`PlaymatTest`), but haven't been tested on real playmat photos. Tilt: `CardGrader.estimateTilt` (coarse angle search on a half-size copy, then a Theil–Sen line fit to the edges); the app turns its photo with `CardAnalyzer.rotated`, which must stay identical to `RgbImage.rotate`. Straightening adds about 50 ms per photo on a desktop JVM.
- Perspective (photo taken at an angle): `CardGrader.estimatePerspective` fits a line to each side of the outline (Theil–Sen, outermost clear edge in a window of 12% of the card), intersects them into 4 corners, and returns a `PerspectiveFix` when opposite edges differ by 0.8–25°. `RgbImage.warp` (core/image/Perspective.kt) flattens it with a homography; the app does the same at full resolution with `CardAnalyzer.warped` (`Matrix.setPolyToPoly`), which must stay identical. Skipped for slabs (the flattened picture is just the card). Tested only on synthetic keystoned cards (`PerspectiveTest`), not real angled photos yet.
- Cards printed only in Asia aren't in the picture index; use the AI button for those.
- The TCGdex API certificate expired on 2 Dec 2026 and was fixed by 3 Dec. The pokemontcg.io fallback now covers outages (English data only; that API fails about half its requests, so it retries 5 times).
- Gaps against competitors: sports cards, iOS, and a published accuracy figure (being addressed by the accuracy test).
