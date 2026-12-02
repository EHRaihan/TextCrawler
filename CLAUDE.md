# LinkBinder (repo: EHRaihan/TextCrawler)

This app compiles an ordered list of web links into one clean, optionally AES-256-encrypted PDF, 100% locally.
It has two apps that share the same behaviour, each with its own engine port:

| | Path | Stack |
|---|---|---|
| Android (primary) | `android/` | Kotlin + Jetpack Compose, Jsoup, Android `PdfDocument` + PDFBox-Android. minSdk 29. |
| Windows desktop | `linkbinder/`, `run_app.py` | Python 3.12, PySide6, requests/bs4/lxml, ReportLab, pypdf + pycryptodome. PyInstaller one-file exe. |

## Android layout (`android/app/src/main/java/app/linkbinder/`)
- `engine/` is pure Kotlin with no Android imports, so it is unit-testable on the JVM:
  - `Urls` (normalize, isLikelyPage), `Extractor` (noise removal and blocks)
  - `Detect` (hub/chapter lists, next links, `contentLinks` for follow mode), `Robots` (robots.txt)
  - `Fetcher` (HttpURLConnection, retries, 429 slow-down, `RateLimitedException`, pluggable `Renderer`)
  - `Crawler`: hub / chain / follow-every-link modes, `LinkWarning` + `FollowDecision` confirm callback,
    and a `warnings` list
- `pdf/PdfBuilder.kt` lays out and draws the pages (all PdfOptions). `pdf/PdfFinisher.kt` adds TOC links,
  bookmarks, metadata and AES-256 with print/copy permissions via PDFBox.
- `platform/`: `WebViewRenderer` (JS pages in an off-screen WebView), `Files` (MediaStore Downloads/LinkBinder,
  open/share), `Stores` (history JSON, prefs; the password is never saved).
- `MainViewModel.kt` and `ui/`: Build / Format / History / Guide tabs. `Components.kt` holds the design tokens
  (warm `CanvasBg`, borderless white `Panel`s, one `Accent`) and the setting widgets (`Group`, collapsed `Drawer`).
  `OptionsScreen.kt` is the Format tab: `LayoutPreset` chips plus a live preview drawn by `PdfBuilder.preview()`.
- `Urls.extractLinks` turns any pasted text into an ordered, de-duplicated, tracking-free list of links.
- Unit tests: `android/app/src/test/.../` (`CrawlerTest`, `UrlsTest`, `ExtractorLinkTest`). They use a plain-socket fixture HTTP server, because
  `com.sun.net.httpserver` is not on Android's test classpath.

## Build and test
- **CI is the build machine.** `.github/workflows/build.yml` runs on every push to `main`:
  - Python smoke and regression tests
  - Windows exe, plus its `--selftest`
  - Android: `gradle testDebugUnitTest assembleRelease`, with R8 and the signing key cached in Actions
  - Then it publishes a Release with `LinkBinder.exe` and `LinkBinder.apk`. Phone link:
    `https://github.com/EHRaihan/TextCrawler/releases/latest/download/LinkBinder.apk`
- Watch runs with `gh run list/view --repo EHRaihan/TextCrawler`. Get failures with `gh run view <id> --log-failed`.
- There is no Android SDK/JDK on the dev PC. Kotlin compile errors only show up in CI, so read the `e:` lines there.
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
