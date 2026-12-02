# LinkBinder

A local desktop app that takes an **ordered list of web links**, works out on its own whether each one is a
single article, an index of parts (Part 1…N), or a chain of "Next" pages, extracts the clean body text **in exactly
your queue order**, and compiles it into one book-style PDF. The PDF has a clickable table of contents and can
optionally be protected with an **AES-256 password**.

Everything runs on your computer. There are no analytics, no telemetry, no accounts and no cloud. The only network
traffic is to the pages you list.

---

## ⬇️ Downloads

| Platform | Link | |
|---|---|---|
| **Windows** | [LinkBinder.exe](https://github.com/EHRaihan/TextCrawler/releases/latest/download/LinkBinder.exe) | Double-click to run; no install. About 34 MB. |
| **Android** | [LinkBinder.apk](https://github.com/EHRaihan/TextCrawler/releases/latest/download/LinkBinder.apk) | Open the link on your phone (see below). |

Both are rebuilt by GitHub Actions on every push to `main` (`.github/workflows/build.yml`). The Windows `.exe` is
self-tested on GitHub's Windows machine before it is published, including rendering a JavaScript page. The app
isn't code-signed, so Windows SmartScreen may warn you; click **More info → Run anyway**.

## 📱 Android app

**Download on your phone:** https://github.com/EHRaihan/TextCrawler/releases/latest/download/LinkBinder.apk

1. Open the link above on the phone. The APK downloads.
2. Open the downloaded file. If Android asks, allow your browser or file app to **Install unknown apps**.
3. Tap **Install**. The app isn't from the Play Store, so Android warns you first; this is normal for sideloaded apps.

The Android app uses the same extraction, PDF and encryption engine as the desktop app (`linkbinder/`). Its
phone UI is in `linkbinder_mobile/` (BeeWare Toga). Finished PDFs are saved to **Downloads/LinkBinder** and can be
opened or shared from the app. Every push to `main` rebuilds the APK on GitHub Actions
(`.github/workflows/build.yml`) and publishes it as a new Release.

JavaScript pages are supported. They are rendered on the phone with Android's built-in WebView (the Chrome
engine), in the "Render JavaScript pages" box at the bottom of the app. The app waits until the page's text stops
changing, then extracts it. WebView cookies and cache are cleared after each run. Plain `http://` sites work too.
Each build is signed with a fresh debug key, so uninstall the old version before installing a new build.

---

## 1. Run from source

Requires **Python 3.9 or newer** ([python.org](https://www.python.org/downloads/)). On Windows, tick
*"Add python.exe to PATH"* during setup.

**Windows (PowerShell)**

```powershell
python -m venv .venv
```
```powershell
.venv\Scripts\python -m pip install -r requirements.txt
```
```powershell
.venv\Scripts\python run_app.py
```

**macOS / Linux**

```bash
python3 -m venv .venv && .venv/bin/pip install -r requirements.txt && .venv/bin/python run_app.py
```

### JavaScript-rendered sites

These work out of the box. When a page comes back with almost no text, the app re-loads it in the **Microsoft Edge
or Google Chrome already installed** on the computer, running headless (invisible). It lets the page's scripts
run, then extracts the finished text. No extra download or library is needed; Brave and Chromium also work. The
browser profile is created in the wiped temporary folder, with sync, telemetry and extensions turned off.

Playwright is still supported as a fallback for machines with no Chromium-based browser
(`pip install -r requirements-js.txt`), but it is not needed on Windows, where Edge is always present.

### Offline self-test

```powershell
.venv\Scripts\python tests\smoke_test.py
```

This starts a small local website and checks single pages, part indexes, multi-page chapters, Next-part chains,
noise removal, queue order, the TOC and bookmarks, AES-256 encryption, and scratch wiping.

---

## 2. Build the standalone app (double-click `.exe` / `.app`)

| Platform | Command | Output |
|---|---|---|
| Windows | `build.bat` | `dist\LinkBinder.exe` (single file, no console) |
| macOS | `./build.sh` | `dist/LinkBinder.app` |
| Linux | `./build.sh` | `dist/LinkBinder` |

The script creates a `.venv`, installs the requirements and PyInstaller, and builds from `LinkBinder.spec`.
The spec is windowed (`console=False`), bundles `assets/`, and lists the hidden imports for lxml, ReportLab and
pypdf. Extra flags are passed through to `build_app.py`:

- The `.exe` is about 34 MB and renders JavaScript pages with the installed Edge/Chrome. To keep it small, the
  spec leaves out Qt modules, plugins and translations the app doesn't use, Qt's 20 MB software-OpenGL DLL, and
  Pillow's optional image codecs.
- `build.bat --with-js` additionally bundles Playwright (about 40 MB more). It is only useful on machines with no
  Chromium-based browser.
- `build.bat --test` runs the smoke test before building.
- `build.bat --skip-install` builds with packages you have already installed.
- `build.bat --onedir` builds a folder (`dist\LinkBinder\LinkBinder.exe` plus DLLs) instead of one file. It starts
  faster and never unpacks to `%TEMP%`.
- `build.bat --debug` builds `LinkBinder-debug.exe` with a console window, so you can see startup errors.

**Check a build on any machine:** `LinkBinder.exe --selftest report.txt` writes a PASS/FAIL report covering HTML
parsing, extraction, fonts, PDF output and AES-256. No network is used.

**Windows Smart App Control / WDAC:** on locked-down PCs, Windows may refuse to load some unsigned native libraries
or a newly built `.exe`. The app is built to cope with this:
- It uses `pycryptodome` instead of `cryptography` for encryption.
- It bundles pure-Python `chardet` instead of the compiled charset-normalizer.
- It falls back to Python's built-in HTML parser if `lxml` can't load. Only XPath selectors stop working; CSS
  selectors still work.

If Windows blocks the `.exe` itself, sign it with a code-signing certificate or use the `--onedir` build. Also keep
the project in a short path such as `C:\LinkBinder`: very deep folders can exceed Windows' 260-character path limit
while pip installs packages.

Notes:
- PyInstaller does not cross-compile. Build the Windows `.exe` on Windows and the `.app` on a Mac.
- To use your own icon, add `assets/app.ico` (Windows) or `assets/app.icns` (macOS). The spec picks it up.
- Unsigned executables can trigger Windows SmartScreen or macOS Gatekeeper warnings. Code-sign the app if you
  distribute it.

---

## 3. Using the app

1. Paste URLs (one per line) and click **Add to queue**.
2. Arrange the queue. The order from top to bottom is the order in the PDF. Drag rows, or use the ▲ ▼ ✕ buttons on
   each row.
3. Optional: set a document title, the output folder, a password, custom selectors or advanced settings.
4. Click **Start Extraction & Generate PDF**. The progress bar and log show which link and part is being processed.
5. When it finishes, use **Open PDF**, **Save As…** or **Show in folder**. By default PDFs go to
   `Documents\LinkBinder`.

### How links are handled

| Detected structure | What happens |
|---|---|
| **Single page** | The title and clean body text are added, then the app moves to the next queue link. |
| **Hub / index** (a list of *Chapter 1, Chapter 2…* or numbered sequential links) | Each sub-link is visited in reading order. A paginated index is followed to collect every part. Each part's own "page 2, 3…" is followed too. Any substantial intro text on the hub page is kept. |
| **Next-chain** (*Next part »*, *Next page*, `rel="next"`, or a link to *Part N+1*) | The chain is followed until it ends. |

Safety rails: visited-URL tracking prevents loops, links stay on the same site unless you supply a selector,
plain "Next" links are only followed when the URL looks like the same series, and **Max pages per link** (default
300) caps runaway crawls.

### Custom selectors (optional)

Use CSS (`div.entry-content`, `ul.toc a`), or XPath when the selector starts with `/` or `xpath:`
(`//a[contains(., 'Next')]`).

- **Sub-part links**: elements or `<a>` tags that list the parts on an index page.
- **Content body**: the element that holds the article text.
- **Next-page link**: the "next" link. When this is set, automatic next-link guessing is turned off.

### PDF layout

A cover page, then a clickable **Contents** page (optionally listing individual parts), then one section per queue
link. Each section starts on a new page with a large heading and its source URL. Parts appear as sub-headings with
no blank pages between them. The PDF also has bookmarks, page numbers, 1-inch margins and serif body text. Bold,
italics, headings, lists, quotes and code blocks are preserved.

Fonts come from the system (Georgia + Segoe UI/Arial on Windows and macOS, DejaVu/Liberation on Linux). For other
scripts such as CJK or Arabic, drop Noto fonts into `assets/fonts/` (see the README there).

---

## 4. Privacy & security design

- **No outbound data except the page requests.** No analytics, crash reporting, update checks or telemetry. The
  headless browser (if used) is started with background networking, sync, component updates and metrics turned off.
- **Nothing is persisted.** The queue, selectors and passwords are not saved between sessions. Scraped text stays
  in memory. The PDF is assembled in memory and encrypted in memory, so an unencrypted copy never touches the disk
  when a password is set.
- **Ephemeral scratch folder.** This holds only the headless browser profile. It is a private temp folder
  (`linkbinder_scratch_*`) that is overwritten with random bytes and deleted after every run and on exit. Folders
  left by a crash are purged at the next start.
- **AES-256 encryption.** This is the PDF 2.0 standard security handler (revision 6), implemented with `pypdf` and
  `pycryptodome`. Anyone opening the file needs the password. Use a strong one: the password is the only thing
  protecting the file.
- *Honest caveat:* on SSDs, overwriting a file does not guarantee the old blocks are physically erased (wear
  levelling). Full-disk encryption (BitLocker / FileVault) is the real protection for that threat. Python also
  cannot reliably zero strings in memory. Data is released and garbage-collected after each run.

---

## 5. Project layout

```
run_app.py                 entry point (also the PyInstaller script)
linkbinder/
  main.py                  Qt app bootstrap, scratch lifecycle
  pipeline.py              UI-independent job runner (crawl → PDF → wipe)
  models.py                Settings, Block/Part/ItemResult data classes
  resources.py             sys._MEIPASS-aware asset paths
  ui/                      main_window.py, worker.py (QThread), style.py
  core/                    fetcher.py (requests + Playwright), extractor.py (cleaning),
                           detect.py (hub / next detection), crawler.py, selectors.py, urls.py
  pdf/                     generator.py (ReportLab layout, TOC), fonts.py
  security/                scratch.py (secure wipe), encryption.py (AES-256, atomic write)
assets/fonts/              optional bundled fonts
tests/smoke_test.py        offline end-to-end test
LinkBinder.spec            PyInstaller spec
build_app.py, build.bat, build.sh
```

Please respect each site's terms of service and copyright, and use this for content you are allowed to keep a
personal copy of. Keep the polite delay switched on.
