import { WebSocketClient, logger, storage } from 'rapp'
import type { BridgeCommandResult, BridgeConfig, BridgeConnectionState, MediaAction, NowPlayingStatus } from './types'

const STORAGE_KEY_BRIDGE_WS_URL = 'sonic_caption_bridge_ws_url'
const STORAGE_KEY_BRIDGE_FP = 'sonic_caption_bridge_fp'

export const DEFAULT_BRIDGE_CONFIG: BridgeConfig = {
  wsUrl: 'wss://127.0.0.1:8765/media',
  certificateSha256: undefined,
  timeoutMs: 6000,
}

export const ACTION_LABELS: Record<MediaAction, string> = {
  play: '开始播放',
  pause: '暂停播放',
  toggle: '播放 / 暂停',
  next: '下一首',
  previous: '上一首',
}

export interface ParsedBridgePairing {
  wsUrl: string
  certificateSha256: string
}

/**
 * Parses pairing string copied from Sonic Bridge Android app:
 *   sonic-bridge://wss://<host>:<port>/media#<64-char-lowercase-hex-sha256>
 */
export function parseBridgePairing(raw: string | null | undefined): ParsedBridgePairing | null {
  if (!raw) return null
  const trimmed = raw.trim()
  const prefix = 'sonic-bridge://'
  if (!trimmed.startsWith(prefix)) return null
  const rest = trimmed.slice(prefix.length)
  const hashIdx = rest.lastIndexOf('#')
  if (hashIdx <= 0) return null
  const wsUrl = rest.slice(0, hashIdx).trim()
  const fp = rest.slice(hashIdx + 1).trim().toLowerCase()
  if (!wsUrl.startsWith('wss://')) return null
  if (!/^[0-9a-f]{64}$/.test(fp)) return null
  return { wsUrl, certificateSha256: fp }
}

export interface MediaBridgeCallbacks {
  onStatus?: (status: NowPlayingStatus) => void
  onConnectionChange?: (state: BridgeConnectionState, detail?: string) => void
}

/**
 * Real-time WSS media bridge client for RayNeo iO.
 *
 * Uses `WebSocketClient` with optional self-signed `certificateSha256` trust
 * so it works on official production RayNeo AI App Hosts over LAN or local bridge
 * (and supports real-time push for both track metadata and future live captions).
 */
export class PhoneMediaBridge {
  private config: BridgeConfig
  private callbacks: MediaBridgeCallbacks = {}
  private client: WebSocketClient | null = null
  private unsubscribers: Array<() => void> = []
  private connecting: Promise<boolean> | null = null
  private connected = false
  private disposed = false

  constructor(config: Partial<BridgeConfig> = {}) {
    this.config = {
      ...DEFAULT_BRIDGE_CONFIG,
      ...config,
    }
  }

  setCallbacks(callbacks: MediaBridgeCallbacks): void {
    this.callbacks = callbacks
  }

  get wsUrl(): string {
    return this.config.wsUrl
  }

  get isConnected(): boolean {
    return this.connected && this.client?.state === 'open'
  }

  async loadSavedConfig(): Promise<BridgeConfig> {
    try {
      const savedUrl = await storage.get<string>(STORAGE_KEY_BRIDGE_WS_URL)
      const savedFp = await storage.get<string>(STORAGE_KEY_BRIDGE_FP)
      if (typeof savedUrl === 'string' && savedUrl.startsWith('wss://')) {
        this.config.wsUrl = savedUrl.trim()
      }
      if (typeof savedFp === 'string' && savedFp.trim().length === 64) {
        this.config.certificateSha256 = savedFp.trim().toLowerCase()
      }
    } catch (err) {
      void logger.warn(`[MediaBridge] Failed to load config: ${String(err)}`)
    }
    return this.config
  }

  async saveConfig(wsUrl: string, certificateSha256?: string): Promise<void> {
    this.config.wsUrl = wsUrl.trim()
    this.config.certificateSha256 = certificateSha256?.trim().toLowerCase()
    try {
      await storage.set(STORAGE_KEY_BRIDGE_WS_URL, this.config.wsUrl)
      if (this.config.certificateSha256) {
        await storage.set(STORAGE_KEY_BRIDGE_FP, this.config.certificateSha256)
      }
    } catch (err) {
      void logger.warn(`[MediaBridge] Failed to persist config: ${String(err)}`)
    }
  }

  async connect(): Promise<boolean> {
    if (this.disposed) return false
    if (this.isConnected) return true
    if (this.connecting) return this.connecting

    this.connecting = this.openSocket()
    try {
      return await this.connecting
    } finally {
      this.connecting = null
    }
  }

  async requestStatus(): Promise<boolean> {
    const ok = await this.connect()
    if (!ok || !this.client) return false
    try {
      await this.client.send(JSON.stringify({ type: 'status' }))
      return true
    } catch (err) {
      void logger.warn(`[MediaBridge] status send failed: ${String(err)}`)
      return false
    }
  }

  async sendAction(action: MediaAction): Promise<BridgeCommandResult> {
    const ok = await this.connect()
    if (!ok || !this.client) {
      return {
        ok: false,
        action,
        message: '桥接未连接',
      }
    }

    try {
      await this.client.send(JSON.stringify({ type: 'action', action }))
      return {
        ok: true,
        action,
        message: ACTION_LABELS[action],
      }
    } catch (err) {
      const detail = err instanceof Error ? err.message : String(err)
      void logger.warn(`[MediaBridge] action ${action} failed: ${detail}`)
      this.teardownSocket('disconnected', detail)
      return {
        ok: false,
        action,
        message: '桥接已断开',
      }
    }
  }

  dispose(): void {
    this.disposed = true
    this.teardownSocket('disconnected')
  }

  private async openSocket(): Promise<boolean> {
    this.teardownSocket('unknown')
    const client = new WebSocketClient()
    this.client = client

    const offMsg = client.onMessage(msg => {
      if (typeof msg === 'string') {
        this.handleMessage(msg)
      }
    })
    const offErr = client.onError(err => {
      void logger.warn(`[MediaBridge] WS error ${err.code}: ${err.message}`)
      this.teardownSocket('disconnected', err.code || err.message)
    })
    const offClose = client.onClose(ev => {
      void logger.info(`[MediaBridge] WS closed: ${ev.reason ?? 'closed'}`)
      this.teardownSocket('disconnected', ev.reason || 'closed')
    })
    this.unsubscribers = [offMsg, offErr, offClose]

    try {
      await client.connect({
        url: this.config.wsUrl,
        certificateSha256: this.config.certificateSha256,
        connectTimeoutMs: this.config.timeoutMs,
      })
      if (this.disposed) {
        this.teardownSocket('disconnected')
        return false
      }
      this.connected = true
      this.callbacks.onConnectionChange?.('connected')
      void logger.info(`[MediaBridge] Connected to ${this.config.wsUrl}`)
      return true
    } catch (err) {
      const code = (err as { code?: string } | null)?.code
      const detail = code || (err instanceof Error ? err.message : String(err))
      void logger.warn(`[MediaBridge] Connect failed: ${detail}`)
      this.teardownSocket('disconnected', detail)
      return false
    }
  }

  private handleMessage(raw: string): void {
    try {
      const parsed = JSON.parse(raw) as Record<string, unknown>
      const title = typeof parsed.title === 'string' ? parsed.title.trim() : undefined
      const artist = typeof parsed.artist === 'string' ? parsed.artist.trim() : undefined
      const lyric = typeof parsed.lyric === 'string' ? parsed.lyric.trim() : undefined
      const nextLyric = typeof parsed.nextLyric === 'string' ? parsed.nextLyric.trim() : undefined
      const caption = typeof parsed.caption === 'string' ? parsed.caption.trim() : undefined
      const playing = typeof parsed.playing === 'boolean' ? parsed.playing : undefined
      const coverBase64 = typeof parsed.coverBase64 === 'string' ? parsed.coverBase64.trim() : undefined
      const coverSvg = typeof parsed.coverSvg === 'string' ? parsed.coverSvg.trim() : undefined
      const coverUrl = typeof parsed.coverUrl === 'string' ? parsed.coverUrl.trim() : undefined
      if (
        title !== undefined ||
        artist !== undefined ||
        lyric !== undefined ||
        nextLyric !== undefined ||
        caption !== undefined ||
        playing !== undefined ||
        coverBase64 ||
        coverSvg ||
        coverUrl
      ) {
        this.callbacks.onStatus?.({
          title,
          artist,
          lyric,
          nextLyric,
          caption,
          playing,
          coverBase64,
          coverSvg,
          coverUrl,
        })
      }
    } catch {
      const trimmed = raw.trim()
      if (trimmed) {
        this.callbacks.onStatus?.({ title: trimmed })
      }
    }
  }

  private teardownSocket(nextState: BridgeConnectionState, detail?: string): void {
    const prev = this.client
    this.client = null
    this.connected = false
    for (const off of this.unsubscribers) {
      try {
        off()
      } catch {
        // ignore
      }
    }
    this.unsubscribers = []
    if (prev && (prev.state === 'open' || prev.state === 'connecting')) {
      void prev.close({ code: 1000, reason: 'reset' }).catch(() => {})
    }
    if (nextState === 'disconnected') {
      this.callbacks.onConnectionChange?.('disconnected', detail)
    }
  }
}
