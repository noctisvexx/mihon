# Mihon JS — Venera JavaScript comic sources in Mihon

This fork keeps Mihon as the reader (library, categories, downloads, reader,
trackers, backups) and adds a runtime for Venera/VeneraX-style JavaScript
comic sources, so sources are installed as `.js` files from an `index.json`
repository instead of APK extensions. Existing APK extensions still work.

The app is renamed to **Mihon JS** with application id `app.mihonjs`
(debug builds add the usual `.dev` suffix), so it installs alongside the
official Mihon instead of replacing it.

## How to use

1. Open **Browse → JS sources**.
2. The Venera source repository
   (`https://raw.githubusercontent.com/venera-app/venera-configs/master/index.json`)
   is prefilled; other `index.json` repository urls can be added.
3. Install a source, then use it from **Browse → Sources** like any other
   Mihon source: browse, search, add to library, read, download, update.

## Architecture

- `:source-js` module, modelled on `:source-local`.
  - `JsSourceStore` — repository urls and installed-source metadata in
    preferences, `.js` scripts as files under `filesDir/js_sources/`.
  - `JsSourceManager` — exposes installed sources as a `Flow<List<Source>>`;
    `AndroidSourceManager` merges it with local + APK extension sources.
  - `VeneraJsSource : HttpSource` — maps explore/search/loadInfo/loadEp to
    Mihon's suspend source API. The Venera comic id is stored in
    `SManga.url`; chapter urls encode `[comicId, epId]` as JSON.
    `onImageLoad` headers/method/body are applied in `imageRequest`.
  - `VeneraRuntime` — one QuickJS instance per source
    (`io.github.dokar3:quickjs-kt`), with a two-channel host bridge:
    synchronous calls (Convert, HtmlDocument, storage, settings) return plain
    values, network/timers return Promises, matching Venera semantics.
  - `assets/venera_api.js` — the Venera API surface (`ComicSource`,
    `Network`, `fetch`, `HtmlDocument`, `Convert`, `UI`, `APP`, ...) written
    for this runtime.
  - `assets/venera_bridge.js` — normalizes source return values (Comic
    instances vs plain objects, Map/object/nested chapters, the explore page
    types, search option defaults) into one JSON shape for Kotlin.
- Mihon's existing `JavaScriptEngine` (used by APK extensions) now runs on
  the same quickjs-kt binding; the previous QuickJS binding shipped a native
  library with the same file name (`libquickjs.so`), so the two could not be
  packaged together.
- Network goes through Mihon's `NetworkHelper` OkHttp client, so cookies,
  Cloudflare handling and the user agent are shared with the rest of the app.
  Source data/settings live in per-source SharedPreferences.
- `loadSetting` falls back to the default declared in the source's
  `settings` definition.

## Compatibility status

Validated end to end (explore → search → loadInfo → loadEp) against the live
sites using the same shim/bridge in a Node harness:

- 拷贝漫画 (copy_manga) — signing headers, device info, nested chapters.
- comick — nested chapters, `onImageLoad` headers.
- GoDa漫画 (goda) — HTML parsing, object chapters.

MangaDex and 包子漫画 could not be validated from the build machine's IP
(bot challenge / 403); that is a network restriction, not a known shim bug.

## Known limitations

- Source settings are read (with defaults) but there is no settings UI yet;
  password login is implemented in the runtime but not exposed in the UI.
  WebView/cookie login, favorites sync, comments and rankings are not wired
  up — Mihon's local library covers favorites.
- `ImageLoadingConfig.onResponse` / `modifyImage` (image decryption and
  unscrambling, e.g. 禁漫天堂) are not supported yet; those sources' pages
  will not render correctly.
- Category browsing is not mapped to Mihon filters yet; explore and search
  are the entry points.
- `UI.showDialog` / input / select dialogs return null instead of showing UI.
- Cover images use Mihon's standard cover fetching (source headers only);
  `onThumbnailLoad` is not applied.

## Licensing notes

Mihon is Apache-2.0. The Venera API shim here is an original implementation
of the documented source API; no Venera/VeneraX (GPL-3.0) code is copied.
JavaScript sources themselves are third-party code with network access —
only install sources from repositories you trust.
