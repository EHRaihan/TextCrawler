# LinkBinder access procedure

One procedure for every website. No per-site modes: the app recognises **what kind of problem** a page has and
applies the standard answer to it. Where a step is built into the Android engine, the file is named.

## The ladder (in order, per link)

| # | Step | When it's used | Where |
|---|---|---|---|
| 1 | **Plain request**: per-site pacing with jitter, honest identity for sites whose policy asks for it (Wikimedia), cookies from earlier checks | Always first (fastest) | `Fetcher.static` |
| 2 | **Classify the answer** (table below) | Every response | `Fetcher.diagnose`, `isBotCheck`, `looksJsDependent` |
| 3 | **Wait and retry** for transient errors only: 5xx, timeouts, 429 with a `Retry-After` up to 3 min | Transient | `Fetcher.static` |
| 4 | **Browser engine** (the phone's WebView, same identity and cookies) for bot checks, blocks, login walls, JavaScript shells, near-empty pages. The site then **stays** in the browser engine for the rest of the run | Not readable as plain HTML | `Fetcher.fetch`, `renderHosts` |
| 5 | **Content warning / age gate**: follow the page's own "Yes, continue" / "I am over 18" link once | Short page with a warning | `Fetcher.passInterstitial` |
| 6 | **Whole text on one page**: if the page links to "Entire work", "View all", "Single page" or "Print version", read that one page instead of every chapter (fewer requests, fewer 429s) | First page of a link | `Detect.wholeTextLink`, `Crawler.processDetected` |
| 7 | **Structure**: thread platforms (Stack Exchange, XenForo, phpBB, Discourse), Reddit, JSON-LD (recipes, FAQ, how-to), chapter lists, "next" chains (kept inside the series folder), sitemaps and feeds for Scan | Readable page | `Forums`, `Threads`, `Structured`, `Detect`, `Discover` |
| 8 | **User step: Verify in browser / Sign in**. The page opens visibly; the user passes the check or signs in; the cookies are used for a retry and cleared after the run | Still blocked after 4 | Build tab failure card |
| 9 | **Report**: the error names every step tried and what to do next, e.g. *"Bot check / CAPTCHA. Tried: plain request: bot check → browser engine: bot check. Next: tap Verify in browser."* | Anything left | `Fetcher.fetch` (`fail`) |

## Error catalogue

| What happens | How it's recognised | What the app does |
|---|---|---|
| **HTTP 429, real rate limit** | 429 without a bot page | Slow down for that site (5–60 s, at least the `Retry-After`), retry; give up with a clear message if the site asks to wait more than 3 min |
| **HTTP 429 that is a bot queue** (AO3: "you may be a robot") | 429 + bot-page text | Bot check: no retries, go to the browser engine (4), then Verify (8) |
| **Cloudflare / DDoS-Guard challenge** (Encyclopedia Dramatica, AO3, many story sites) | 403/503/52x + "Just a moment", `cf-chl`, challenge-platform, waiting room, hCaptcha/reCAPTCHA markers | Browser engine, stay in it for that site; then Verify |
| **Plain 403 "Forbidden"** | 403 without markers | Browser engine; then Verify |
| **Login / paywall** | 401/402, password form, "sign in to continue", redirect to a login page | Browser engine; then "Sign in in browser" |
| **JavaScript-only page** (SPA shell, "enable JavaScript") | Little text with many scripts, `#root/#app/#__next`, `<noscript>` wall | Browser engine (also auto-scroll / "click load more" from Website settings) |
| **Near-empty after reading** | < 200 characters of text | Retry in the browser engine once; else "No readable text" with *Retry with JS* |
| **Content warning / age gate** (AO3 adult works, Literotica) | Short page mentioning adult/mature content or 18+ with a proceed link | Follow that link once (5) |
| **Cookie-consent wall** | Overlay hiding the text | Ignored when the text is in the page; the browser engine blocks most consent scripts |
| **Infinite scroll / "load more"** | Only part of a list appears | Auto-scroll and Click-selector (Website settings) |
| **Pagination of one text** | "Next page", `?page=2` | Followed as one part (chain), stays in the series folder |
| **Chapters as separate pages** (story sites, docs) | Chapter list or "next chapter" links | Whole-text link first (6), else chapter list / chain |
| **Endless comments** (Stack Exchange, Reddit, forums) | Thread platforms | Question + accepted + top answers (default 5), first 3 comments per post with "N more not included"; forum quotes shortened |
| **Footnotes, edit links, heading ¶** (Wikipedia, Sphinx) | `sup.reference`, `[edit]`, `a.headerlink` | Removed |
| **Lazy images** | `data-src`, `srcset` | Real image URL used (largest from srcset) |
| **robots.txt disallows** | Site's robots.txt | Discovered pages skipped (the links you add are always read) |
| **404 / 410** | Status | "Page not found", no retries |
| **Timeouts / slow servers** | No answer in time | Retries with backoff; then "Network problem" with *Retry* |
| **Redirect loops** | > 10 redirects | Error, no retries |
| **Not a web page** (PDF, image, zip) | Content type | Skipped with a message |
| **Site changed its layout** | Saved content selector matches nothing | Self-healing selector (fingerprint) with a heads-up |

## The sites named in the brief

- **Wikipedia (and every Wikimedia site):** honest app identity (their robot policy), footnotes and `[edit]` removed, long articles kept as one page.
- **Archive of Our Own:** Cloudflare bot queue (429) → browser engine → Verify if shown. Adult-content warning → its own "Yes, Continue" link. "Entire Work" link → the whole work in one request.
- **Encyclopedia Dramatica:** Cloudflare challenge (503) → browser engine (stays for the site) → Verify if shown.
- **Literotica and other story sites:** age gate → proceed link; multi-page stories → "next page" chain kept inside the story; JavaScript pages → browser engine.
- **Stack Exchange:** question, accepted and top answers, a few comments each, code kept.
- **Forums (XenForo, phpBB, Discourse):** each post with author and date, quotes shortened, all pages of the thread.

## What isn't automated (on purpose)

- Solving CAPTCHAs or logging in for the user. These stay user steps (8).
- Disguising the app to get past blocks a site sets deliberately. If a site still refuses after step 8, the report says so.
