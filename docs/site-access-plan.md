# Plan (TBD): general "access tools" instead of per-site modes

Status: **idea, not started.** Written 2026-12-03 after testing on Archive of Our Own, Encyclopedia Dramatica
and Wikipedia, where crawls hit HTTP 429 / 503, long retry loops and slow runs.

## Why

Per-site code (an AO3 "whole work" mode, a Reddit reader, …) keeps growing and breaks whenever a site changes.
The goal instead: a small set of **general tools** the crawler tries in order, so almost any site works, and when
one can't be read, a **precise reason** saying which tools were tried and why each failed.

## What we learned from the failing sites

| Site | What actually happened | Lesson |
|---|---|---|
| Wikipedia / Wikimedia | HTTP 429 for clients that look like a browser but behave like a script. Their robot policy asks for an honest app identity. | Some sites reward an honest User-Agent. Already done for Wikimedia hosts. |
| Archive of Our Own | Cloudflare sends non-browser clients to a "bot servers are overloaded, you may be a robot" queue with **HTTP 429**. In the in-app browser the check ("Shields are up!") passed on its own; after that AO3 itself was very slow (30 s timeouts). | A 429 can be a bot check, not a rate limit. Retrying never helps; the browser engine or the user does. |
| Encyclopedia Dramatica | Cloudflare challenge, answered as HTTP 503, retried 3x with backoff. | Same: detect challenge pages and stop retrying at once. |
| Reddit | JSON API and old.reddit refuse scripts; the main site serves a JavaScript proof-of-work page. | The browser engine is the general answer. |

## The tools (escalation ladder)

Each tool is generic. The crawler moves up the ladder per **site**, remembers which tool worked for that site
(for this run and in saved site rules), and starts there next time.

1. **Plain HTTP**: fast. Per-site pacing, honours `Retry-After`, slows down and speeds back up (done).
2. **Plain HTTP, honest identity**: for sites whose policy prefers it (done for Wikimedia; could become a
   learned per-site switch instead of a list).
3. **Lighter page variants**, found generically rather than per site:
   - `<link rel="alternate">` feeds, AMP pages (`<link rel="amphtml">`), "print" / "view all" / "full work"
     links on the page, `?view_full_work`-style query patterns, JSON-LD, sitemaps.
   - The idea: if a page offers "show all chapters on one page", use it. AO3 is just one case of that.
4. **Browser engine (WebView)**, same identity and cookies as plain HTTP so cookies it earns are reused (done).
   Auto-scroll, click "load more", asset blocker (done).
5. **Browser engine, visible ("Verify in browser")**: the user passes a check or signs in; cookies are used for
   the retry and cleared after the run (done). Could be offered *during* the run (pause until verified) instead of
   only afterwards.
6. **Archive fallback (optional, off by default)**: read the page from the Wayback Machine
   (`web.archive.org/web/2/<url>`) when the live site refuses, clearly marked as "archived copy from <date>".

## Precise failure reasons (one per failed link)

Replace "Failed" with what happened at each step, for example:

> **archiveofourown.org/works/123: not read.**
> Plain HTTP: Cloudflare bot queue (HTTP 429, "you may be a robot"). · Browser engine: check shown, didn't pass in
> 20 s. · Next step: tap *Verify in browser*.

Categories (some exist as `Diagnosis` already): rate-limited (with the wait the site asked for), bot check
(Cloudflare / DDoS-Guard / reCAPTCHA / hCaptcha), login or paywall, needs JavaScript, geo-blocked, not found,
site down / timing out (AO3 slow case), robots.txt disallows, empty page after all tools.

## Speed

- Different sites in one run could be fetched **in parallel**, one queue per site, each with its own polite delay.
  Today a slow site holds up the others.
- Remember "this site needs the browser engine" across runs (site rules), so the slow failed plain attempt isn't
  repeated every time.
- A shorter timeout for the first plain attempt when the site is known to be slow, then let the browser engine wait.

## Already done in the app (2026-12-03)

- Bot checks, including AO3's 429 bot queue and Cloudflare 503s, are detected and **not retried**. Auto mode moves
  straight to the browser engine and stays on it for that site.
- Per-site pacing; the site's `Retry-After` honoured (up to 3 min), with a clear message if it asks for longer.
- Plain requests use the phone's WebView identity + cookies, so a passed check also speeds up later pages.
- Honest identity for Wikimedia: 10 Wikipedia articles in 17 s with no 429 (live test).
- "Verify in browser" tested on the emulator with AO3: the Cloudflare check passed on its own.
- The AO3-only "whole work" mode was **removed** again in favour of tool 3 above.

## Open questions for tomorrow

- Should the archive fallback be in at all (accuracy, legality, user expectation)?
- Parallel per-site queues: how much speed is worth the extra complexity?
- Where to show the per-tool reasons: the failure card, the run log, or both?
