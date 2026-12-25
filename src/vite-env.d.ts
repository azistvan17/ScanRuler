// SPDX-License-Identifier: AGPL-3.0-only
/// <reference types="vite/client" />

/** `version` from package.json, substituted at build time by vite.config.ts.
 *  Read it through src/version.ts rather than here. */
declare const __APP_VERSION__: string

/** The Android shell's save bridge (android/ in this fork), present only
 *  when the app runs inside it. A file goes over in base64 chunks and the
 *  last one hands it to the share sheet; see app/exports.saveFile. */
interface ScanRulerAndroidBridge {
  /** The chassis the page is wearing, so the shell paints the strips
   *  behind the system bars the same colour (state/prefsStore). */
  setDarkChassis(dark: boolean): void
  /** The on-phone MCP server's pairing as JSON — { url, token, pagePort,
   *  fingerprint } — or null when it did not start (Settings → Agents). */
  localMcpInfo(): string | null
  saveFileBegin(name: string, mimeType: string): string
  saveFileChunk(token: string, base64: string): void
  saveFileEnd(token: string): void
  saveFileAbort(token: string): void
}

interface Window {
  ScanRulerAndroid?: ScanRulerAndroidBridge
}
