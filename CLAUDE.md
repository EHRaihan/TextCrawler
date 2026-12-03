# LinkBinder (repo: EHRaihan/TextCrawler)

This app compiles an ordered list of web links into one clean, optionally AES-256-encrypted PDF, 100% locally.
It has two apps that share the same behaviour, each with its own engine port:

| | Path | Stack |
|---|---|---|
| Android (primary) | `android/` | Kotlin + Jetpack Compose, Jsoup, Android `PdfDocument` + PDFBox-Android. minSdk 29. |
| Windows desktop | `linkbinder/`, `run_app.py` | Python 3.12, PySide6, requests/bs4/lxml, ReportLab, pypdf + pycryptodome. PyInstaller one-file exe. |

## Android layout (`android/app/src/main/java/app/linkbinder/`)
- `engine/` is pure Kotlin with no Android imports, so it is unit-testable on the JVM:
  - `Urls` (normalize, isLikelyPage, `extractLinks` for messy pastes, `passesFilters`), `Extractor` (noise removal,
    blocks, `ExtractOptions`: exclude selector, images, extract modes, page fixes)
  - `Detect` (hub/chapter lists, next links, `contentLinks`, `linkShare`), `Robots`, `Discover` (scan: hub + feeds + sitemaps)
  - `Structured` (JSON-LD recipe/FAQ/HowTo/byline via `MiniJson`), `Threads` (Reddit JSON, shreddit, old.reddit),
    `Forums` (Stack Exchange, XenForo, phpBB, Discourse threads, by platform, never per site)
  - `Fetcher` (HttpURLConnection, retries, 429 slow-down, `FetchMode`, `Diagnosis` on errors, cookies, local imports)
  - `Crawler`: hub / chain / follow modes, per-site rules, filters, `probe` (Test 1st link), `update` (new chapters)
- `export/Exporters.kt`: EPUB 3 and Markdown (single, split .zip, `_assets/`) writers, pure Kotlin.
- `pdf/PdfBuilder.kt` lays out and draws pages (all PdfOptions, images as placeholders, continuous paper, notes margin,
  cross-links); `PdfFinisher` adds links, bookmarks, JPEG images, metadata and AES-256 via PDFBox.
- `platform/`: `WebViewRenderer` (asset blocker, auto-scroll, click), `Files`, `Stores` (prefs, queue, site rules,
  history, `ResultCache`, AI settings), `Images`, `Imports`, `Ai`, `CrawlService` (foreground notification).
- `MainViewModel.kt` is an app-wide session (not an AndroidViewModel), so runs survive the activity. `ui/`: Build /
  Format / History / Recipes tabs (built-in + custom recipes), Guide dialog behind the i button, Build settings sheet; `Components.kt` holds the design tokens and setting widgets.
- Tests: `src/test/.../` (`CrawlerTest`, `UrlsTest`, `ExtractorLinkTest`, `FeaturesTest`; `LiveSitesTest` runs only with
  `LIVE_SITES=1`) and `src/androidTest/.../DeviceTest` (PDF/images on a device or emulator).

## Access procedure
`docs/access-procedure.md` is the one ladder every link goes through (plain → browser engine → interstitials →
whole-text page → user verify), with an error catalogue. The user doesn't want per-site modes: add general steps there.

## Build and test
- **CI is the build machine.** `.github/workflows/build.yml` runs on every push to `main`:
  - Python smoke and regression tests
  - Windows exe, plus its `--selftest`
  - Android: `gradle testDebugUnitTest assembleRelease`, with R8 and the signing key cached in Actions
  - Then it publishes a Release with `LinkBinder.exe` and `LinkBinder.apk`. Phone link:
    `https://github.com/EHRaihan/TextCrawler/releases/latest/download/LinkBinder.apk`
- Watch runs with `gh run list/view --repo EHRaihan/TextCrawler`. Get failures with `gh run view <id> --log-failed`.
- Local builds work too: a portable JDK 17, Gradle 8.11.1 and the Android SDK live in `C:\dev`
  (`powershell -File C:\dev\gr.ps1 testDebugUnitTest`). Run Gradle from PowerShell with the sandbox off; the
  script points TEMP at `C:\dev\tmp` (Java's loopback sockets fail under the default temp dir).
- Live website suite: `$env:LIVE_SITES="1"; $env:LIVE_OUT="C:\dev\tmp\live"` then the test task; it writes a report.
- Desktop, locally: `python tests/smoke_test.py`, `python tests/regression_test.py`,
  `python run_app.py --selftest out.txt`.

## Gotchas learned the hard way
- **Windows Smart App Control** on the dev PC blocks some unsigned DLLs:
  - That's why `pycryptodome` is used instead of `cryptography`, and pure-Python `chardet` instead of
    charset-normalizer.
  - lxml can fail to load, so `document.py` falls back to `html.parser`.
  - Brand-new unsigned exes may be blocked from running outright.
- **Long paths.** Keep the repo in a short path (pip and git hit the 260-char limit). Git needs `core.longpaths true`.
- **Headless Edge** (desktop JS rendering, `linkbinder/core/headless.py`) silently fails inside a sandboxed Bash
  shell. Test it from PowerShell.
- **APK size.** Keep it small (about 5.4 MB): R8 on, BouncyCastle `org/bouncycastle/pqc/**` excluded, no new
  heavy dependencies.
- **Kotlin.** Property setters clash with `setX()` functions of the same name (JVM signature). Avoid APIs newer
  than API 29 (for example `InputStream.readNBytes`).
- **Detection rules** (a fix for a Wikipedia bug):
  - Numbered links must look like "1. Title".
  - Links inside references, footnotes, cite, sup and navboxes are ignored.
  - A long article is an index only when its links say "Chapter/Part N".
  - Discovered pages respect robots.txt.

## Commits
End commit messages with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`. Commit author:
`EHRaihan <326508422+EHRaihan@users.noreply.github.com>` (the noreply address keeps the real email private).
