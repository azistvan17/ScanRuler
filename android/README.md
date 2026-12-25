<!-- SPDX-License-Identifier: AGPL-3.0-only -->
# ScanRuler for Android (this fork)

ScanRuler by Stefan Hermann (CNC Kitchen), wrapped as an Android app. The
web app is unchanged in what it measures; this folder is a plain WebView
shell around it — no Capacitor, no Tauri, no dependencies — so the whole
instrument installs as one APK and starts offline.

Licence: AGPL-3.0-only, like the rest of the repository (see `../LICENSE`).
The source of this shell is published with the app, and the modifications
to the web app are the ones listed in `../CHANGELOG.md` under Unreleased.

## How it works

- The built web app (`dist/`) is copied into
  `app/src/main/assets/www/` at build time and never committed.
- `MainActivity` serves those assets under `https://scanruler.local`,
  intercepted in the WebView, with the same Content-Security-Policy
  `public/_headers` sets on the real site — including the looser policy
  for the workers whose Emscripten bindings need `unsafe-eval`. A made-up
  HTTPS origin is what makes module workers, WASM and IndexedDB behave as
  they do in a browser; `file://` breaks all three.
- Opening a scan uses the page's own file inputs, answered by the Android
  document picker (several files at once, no type filter — Android's types
  for STL/PLY/OBJ/3MF/STEP are unreliable, and the app itself says what it
  cannot read).
- Saving goes over `window.ScanRulerAndroid`: the page sends the export in
  base64 chunks, the shell writes it to its cache and opens the share
  sheet, where saving to Files or Drive is one of the choices. In a
  browser the bridge is absent and the download works as before
  (`src/app/exports.ts`).
- External links open in the browser. The screen stays on while measuring.
  The window draws edge to edge: the system bars are transparent over the
  chassis grey and the root view pads for their insets (and the
  keyboard's), so there is no black strip above the top bar. Folding or
  rotating does not reload the app (`configChanges` in the manifest,
  `fullSensor`, resizable); `onConfigurationChanged` re-applies the
  insets, forces the WebView to remeasure and tells the page, so the
  layout follows the display's new edges with the scan still loaded.
- The `INTERNET` permission is only for opening a file from a link
  (`?open=`) and the optional agent connection. That connection is to
  127.0.0.1 unless a host is entered in Settings → Agents (android4):
  then the app connects out to that host's scanruler-mcp — an agent on
  another machine, over a private network or tailnet, or a `wss://`
  address behind TLS — presenting the same pairing token. Whoever holds
  the token and answers there can drive the app and read what the agent
  reads, and plain `ws://` encrypts neither, so it belongs on a network
  the owner trusts and never exposed to the open internet; `wss://`
  needs no cleartext. The shell therefore allows mixed content and
  cleartext for the bundled page (its only outbound connection is this
  opt-in link; navigation away goes to the browser). The server side is
  stock scanruler-mcp widened by hand: `SCANRULER_MCP_HOST` to listen
  beyond loopback and `--allow-origin https://scanruler.local` to accept
  this app's origin. Everything else is bundled and local.
- The shell also runs the MCP server itself, on the phone
  (`LocalMcpServer.java`, android6): a model running on the same phone —
  NodeLLM, say — reaches ScanRuler over loopback with nothing leaving the
  device. Two listeners, 127.0.0.1 only. Port 7317 is the page's end,
  plain HTTP/WebSocket exactly as scanruler-mcp serves it, so the page
  connects to its own shell when the agent connection is switched on from
  the NodeLLM setup card at the top of Settings → Agents: numbered steps
  in order, every value copy-ready under the field name NodeLLM's
  Administration → MCP form gives it (Server name, Server URL, Access
  token, Certificate trust pinned, the 64-character fingerprint with no
  colons or spaces, unencrypted connection off), then Add server →
  Refresh servers → Enable server and the tools to tick. Port 7318 is the model's end: MCP over
  Streamable HTTP at `https://127.0.0.1:7318/mcp`, stateless, the compact
  tool list a small local model can carry (`scanruler_status`,
  `scanruler_tools`, `scanruler_batch`, and the picture commands; every
  other command runs through the batch, or by its own tool name). HTTPS
  because an Android MCP client may refuse cleartext even to loopback,
  with a self-signed certificate made once in the Android keystore: the
  client pins it by the SHA-256 fingerprint Settings shows and presents
  the pairing token as its access token (Bearer). The token is made once
  and kept in the app's preferences; whoever holds it and is on the phone
  can drive the app while the connection is switched on, so it is shown
  only in Settings. A command that takes a file takes a `path` on the
  phone; a file a command hands back is written to the cache exports
  folder and named in the answer; a picture comes back as an MCP image.
  The server is dependency-free Java (its own JSON, WebSocket and HTTP),
  tested on a desktop JDK by `tests/LocalMcpServerTest.java` — a fake
  page and MCP calls; the TLS factory and the keystore are the shell's
  and are not covered there, and the whole path is untested on a device
  and against NodeLLM itself.

## Building

CI does it: `.github/workflows/android-apk.yml` builds the web app, copies
it into the shell and uploads `scanruler-android-debug-apk`. There is no
committed Gradle wrapper jar; the workflow's setup-gradle provides Gradle
8.14.3.

Locally, with Node 22+, JDK 17+ (21 in CI), Gradle 8.9+ and the Android
SDK (platform 34, build-tools 34):

```bash
npm ci
npm run build
rm -rf android/app/src/main/assets/www
mkdir -p android/app/src/main/assets/www
cp -r dist/. android/app/src/main/assets/www/
gradle -p android assembleDebug
# android/app/build/outputs/apk/debug/app-debug.apk
```

`gradle -p android wrapper` once generates a wrapper for local use; it is
not committed.

The version is the web app's (`package.json`) plus this shell's own count,
set by hand in `app/build.gradle` (`versionName`), with `versionCode`
raised whenever an APK goes out.

## Not yet

- A release build with a signing key; the debug APK installs by sideload.
- Play Store listing.
- Checking on a real foldable: the first device check (Honor Magic V5,
  android1) found a black strip at the status bar and content that did
  not follow the display's edges after rotating unfolded; the
  edge-to-edge and resize handling above is the fix. The android2 build
  of that fix then reportedly did not open on the same phone, so
  android3 makes every cosmetic window call fail-soft (the instrument
  opens even if the dressing throws) and awaits its retest. Note the
  CI debug key is regenerated per run, so each build must be installed
  over a removed previous one until a signing key is pinned. Still
  unchecked there: WebView/WASM behaviour under a large
  scan's memory, the document picker, the share sheet, and folding
  mid-measurement. The android4 agent-host connection is likewise
  untested on the device.
