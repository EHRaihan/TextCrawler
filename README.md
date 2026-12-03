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

It needs Android 10 or newer. The source is in `android/`.

The app is native Kotlin with Jetpack Compose, with no Python inside, which keeps it to a few MB. It has four
tabs:

- **Build:** paste links (any messy text works: messages, e-mails, markdown or HTML lists; duplicates and
  `utm_*`/`fbclid` tracking are dropped), share a page to LinkBinder from your browser, **import** a file
  (.txt/.csv incl. Pocket exports, browser bookmarks, saved .html pages, .zip HTML exports such as Notion), or
  **scan a page** for its chapter links, RSS/Atom feed and sitemap and tick what you want. The queue is kept
  between launches: tick what to build now, tap a link to rename its chapter, drag ≡ to reorder. **Test 1st link**
  shows what a run will find before a long crawl. **Save as** PDF, EPUB or Markdown (one file, or one per link
  in a .zip with front matter for AI/RAG tools), with images off, compressed, full or grayscale (e-ink).
  **Website settings** choose how pages are read (fast, JavaScript when needed, always JavaScript; auto-scroll;
  click "load more"), what is kept (full text, outline, code only, keyword sections; remove elements; recipe
  cards with a servings multiplier), URL filters and delays, and can be saved per site. Builds keep running in
  the background with a progress notification. Failed links say why (needs JavaScript, bot check, login,
  rate-limited, not found) with a one-tap fix, and **Retry failed** fetches only those. An optional **AI step**
  (off by default) can add TL;DR boxes, distill, clean fluff or run your own instruction through any
  OpenAI-compatible endpoint (Ollama, LM Studio, OpenRouter, Groq…).
- **Format:** one-tap presets (Book, Clean Modern, Phone Reader, Compact Print) and a **live page preview** that
  updates as you change anything (tap it for full-screen, pinch to zoom). Fonts include your own `.ttf`/`.otf`.
  Contents with clickable or plain links, sidebar bookmarks, clickable web links (links between pages of the
  book jump inside it), capture date, continuous-scroll paper and a wide notes margin. PDFs are always black
  text on white. Options are remembered; the password never is.
- **History:** one compact card per run. Open, Share or delete its file(s), **rebuild** it in another format, or
  **check a series for new chapters** (full updated book or new chapters only), from cached pages.
- **Recipes:** one-tap setups for web novels and stories, e-readers, wikis, Q&A threads, forums, docs, code cheat
  sheets, cooking, AI bundles, weekend digests and research archives. All of them read pages with JavaScript on.
  Save your current settings as your own recipe, and apply or delete it later.
- **Guide** (the i button on every tab): quick start, what each feature does, and troubleshooting.
- **Build tab layout:** the link box, the queue and the Build button. Everything else (output, website settings,
  following links, AI) sits in one **Build settings** sheet. While a build runs, ants march along the progress bar.
- **Threads:** Stack Exchange sites, Reddit and forums (XenForo, phpBB, Discourse) keep who wrote what. Q&A keeps
  the accepted and top-voted answers (5 by default) with their first 3 comments, and counts the rest. Forum quotes
  are shortened.
- **Access procedure:** every link goes through the same steps: plain request, then the browser engine, then
  content-warning pages, "Entire work / View all" pages, and finally Verify in browser. A failed link lists every
  step tried and what to do next. See `docs/access-procedure.md`.

How it works:

- **Engine:** a Kotlin port of the desktop engine, using Jsoup with CSS and XPath selectors, plus schema.org
  (JSON-LD) recipe/FAQ/how-to extraction and Reddit thread reading. JavaScript pages are rendered on the phone in
  an off-screen WebView (ads, trackers, fonts and media blocked), whose cookies and cache are cleared after every run.
- **PDF:** pages are drawn with Android's own PDF engine (justification, hyphenation, any script the phone can
  show, code in grey boxes, figures kept with captions, nested comment threads). PDFBox then adds the clickable
  contents, bookmarks, links, images as compact JPEGs, metadata, and AES-256 with print/copy permissions.
- **Saving:** files go to **Downloads/LinkBinder**.
- **Builds:** every push rebuilds the app on GitHub Actions, and the engine's unit tests run against the same
  offline test site as the desktop. A separate opt-in suite (`LIVE_SITES=1`) checks real websites.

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

Both apps offer the same options. They are based on what Calibre and Pressbooks expose:

| Group | Options |
|---|---|
| Document | Title, author (saved in the PDF properties), cover page, clickable table of contents (optionally listing every part), new page per link, part headings, source link under each title |
| Page | A4, US Letter, A5, US Legal, B5 or 6×9 in; portrait or landscape; margins |
| Text | Serif, sans or mono font; font size; line spacing; justified or left; spaced or first-line-indent paragraphs; hyphenation (Android) |
| Look | White, sepia or dark page colour |
| Header & footer | Page numbers on or off; bottom centre, bottom right or top right; "3", "Page 3", "3 / 20" or "Page 3 of 20"; running header (document title or current section) |
| Watermark | Your own text, diagonal, with adjustable opacity |
| Protection | AES-256 password; allow or block printing and copying text |

Each link starts on a new page by default. Parts appear as sub-headings with no blank pages between them, and
the PDF also has bookmarks. Bold, italics, headings, lists, quotes and code blocks are preserved. On the desktop,
options live under **PDF layout & style** and are remembered in `%APPDATA%\LinkBinder\pdf_options.json`. Only
style options are saved: never links, selectors or passwords.

## 4. Privacy & security design

- **No outbound data except the page requests.** No analytics, crash reporting, update checks or telemetry. The
  headless browser (if used) is started with background networking, sync, component updates and metrics turned off.
- **Nothing sensitive is persisted.** Passwords are never saved. On the desktop the queue and selectors aren't saved either; on Android the queue, website rules and run history (with cached page text for rebuilds) stay in the app's private storage and can be cleared. The optional AI key stays on the phone. Scraped text stays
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
  security/                scratch.py (secure wipe), encryption.py (AES-256, permissions, atomic write)
android/                   native Kotlin Android app (engine, PDF, Compose UI, unit tests)
assets/fonts/              optional bundled fonts
tests/smoke_test.py        offline end-to-end test
LinkBinder.spec            PyInstaller spec
build_app.py, build.bat, build.sh
```

Please respect each site's terms of service and copyright, and use this for content you are allowed to keep a
personal copy of. Keep the polite delay switched on.
