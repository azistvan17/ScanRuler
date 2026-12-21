// SPDX-License-Identifier: AGPL-3.0-only
// The agent connection's host (this fork): empty is this computer, as
// upstream; a host entered in Settings sends the link there instead —
// the Android app driven by an agent on another machine. The token and
// the hello are the server's business, as before.

import { afterEach, describe, expect, it, vi } from 'vitest'
import { useAgentLink } from '../src/commands/agentLink'
import { agentTarget, nothingAnswersAt, startBridge } from '../src/commands/bridge'

describe('agentTarget', () => {
  it('empty and loopback hosts are this computer, as before', () => {
    for (const host of [undefined, '', '  ', '127.0.0.1', 'localhost', 'LOCALHOST', '[::1]']) {
      const target = agentTarget(host, 7317)
      expect(target?.loopback).toBe(true)
      expect(target?.helloUrl).toContain('/scanruler-mcp')
    }
    expect(agentTarget('', 7317)?.wsUrl).toBe('ws://127.0.0.1:7317/')
    expect(agentTarget(undefined, 7400)?.helloUrl).toBe('http://127.0.0.1:7400/scanruler-mcp')
  })

  it('a plain host is ws, a wss host is TLS, the port stays the Settings port', () => {
    expect(agentTarget('100.101.102.103', 7317)).toEqual({
      wsUrl: 'ws://100.101.102.103:7317/',
      helloUrl: 'http://100.101.102.103:7317/scanruler-mcp',
      loopback: false,
      label: '100.101.102.103:7317',
    })
    expect(agentTarget('wss://muse.example.ts.net', 443)).toEqual({
      wsUrl: 'wss://muse.example.ts.net:443/',
      helloUrl: 'https://muse.example.ts.net:443/scanruler-mcp',
      loopback: false,
      label: 'muse.example.ts.net:443',
    })
    expect(agentTarget('ws://box.local/', 7317)?.wsUrl).toBe('ws://box.local:7317/')
  })

  it('a path, a port in the host, credentials or spaces are no host', () => {
    for (const host of ['box.local:7317', 'box.local/path', 'user@box.local', 'box local', 'http://box.local', 'https://box.local', 'box.local?x=1']) {
      expect(agentTarget(host, 7317)).toBeNull()
    }
  })
})

/** A WebSocket the test drives, as in agentBridge.test.ts. */
class FakeSocket {
  static made: FakeSocket[] = []
  readyState = 0
  binaryType = 'blob'
  sent: (string | Uint8Array)[] = []
  onopen: ((e: unknown) => void) | null = null
  onmessage: ((e: { data: unknown }) => void) | null = null
  onclose: ((e: { code: number }) => void) | null = null
  constructor(readonly url: string) {
    FakeSocket.made.push(this)
  }
  send(frame: string | Uint8Array) {
    this.sent.push(frame)
  }
  close(code = 1000) {
    if (this.readyState === 3) return
    this.readyState = 3
    this.onclose?.({ code })
  }
  open() {
    this.readyState = 1
    this.onopen?.({})
  }
}

const until = async <T>(read: () => T | undefined | null | false, what: string): Promise<T> => {
  for (let i = 0; i < 400; i++) {
    const v = read()
    if (v) return v
    await new Promise((r) => setTimeout(r, 10))
  }
  throw new Error(`timed out waiting for ${what}`)
}

let stop: (() => void) | null = null
afterEach(() => {
  stop?.()
  stop = null
  FakeSocket.made = []
  vi.unstubAllGlobals()
})

describe('the bridge to an entered host', () => {
  it('asks the hello there, unmarked as loopback, and connects there', async () => {
    const asked: [string, boolean][] = []
    stop = startBridge({
      host: '100.101.102.103',
      port: 7317,
      token: 'the-token',
      socket: (url) => new FakeSocket(url) as unknown as WebSocket,
      reach: async (url, loopback) => {
        asked.push([url, loopback])
        return true
      },
    })
    const socket = await until(() => FakeSocket.made[0], 'the socket')
    expect(asked).toEqual([['http://100.101.102.103:7317/scanruler-mcp', false]])
    expect(socket.url).toBe('ws://100.101.102.103:7317/')
  })

  it('says nothing answers at that host, by its address', async () => {
    stop = startBridge({
      host: 'wss://muse.example.ts.net',
      port: 443,
      token: 'the-token',
      socket: (url) => new FakeSocket(url) as unknown as WebSocket,
      reach: async () => false,
    })
    await until(() => useAgentLink.getState().detail === nothingAnswersAt('muse.example.ts.net:443'), 'the detail')
    expect(FakeSocket.made).toHaveLength(0)
  })

  it('a value that is no host is refused at once, with no socket and no retry', async () => {
    stop = startBridge({
      host: 'box.local:7317',
      port: 7317,
      token: 'the-token',
      socket: (url) => new FakeSocket(url) as unknown as WebSocket,
      reach: async () => true,
    })
    await until(() => useAgentLink.getState().status === 'refused', 'the refusal')
    expect(useAgentLink.getState().detail).toContain('not a host')
    expect(FakeSocket.made).toHaveLength(0)
  })

  it('the entered host is remembered, per tab and for the browser', async () => {
    const items = new Map<string, string>()
    const storage = {
      get length() {
        return items.size
      },
      clear: () => items.clear(),
      getItem: (key: string) => items.get(key) ?? null,
      key: (i: number) => [...items.keys()][i] ?? null,
      removeItem: (key: string) => void items.delete(key),
      setItem: (key: string, value: string) => void items.set(key, String(value)),
    }
    vi.stubGlobal('localStorage', storage)
    vi.stubGlobal('sessionStorage', storage)
    vi.resetModules()
    const { usePrefs } = await import('../src/state/prefsStore')
    expect(usePrefs.getState().agentHost).toBe('')
    usePrefs.getState().setAgentHost(' 100.101.102.103 ')
    expect(usePrefs.getState().agentHost).toBe('100.101.102.103')
    expect(items.get('scanruler.agenthost')).toBe('100.101.102.103')
  })
})
