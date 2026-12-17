export type MediaAction = 'play' | 'pause' | 'toggle' | 'next' | 'previous'

export interface BridgeConfig {
  /** WSS endpoint of the media bridge, e.g. wss://127.0.0.1:8765/media */
  wsUrl: string
  /** Lowercase 64-char hex SHA-256 certificate fingerprint for self-signed LAN/local WSS */
  certificateSha256?: string
  /** Connection timeout in milliseconds */
  timeoutMs: number
}

export interface BridgeCommandResult {
  ok: boolean
  action: MediaAction
  message: string
  nowPlaying?: NowPlayingStatus
}

export interface NowPlayingStatus {
  title?: string
  artist?: string
  playing?: boolean
  lyric?: string
  nextLyric?: string
  caption?: string
  /** Base64-encoded PNG/JPEG album art bytes pushed over WSS */
  coverBase64?: string
  /** Raw SVG markup for lightweight album art */
  coverSvg?: string
  /** Optional HTTPS cover URL (must match manifest networkHosts) */
  coverUrl?: string
}

export type BridgeConnectionState = 'unknown' | 'connected' | 'disconnected'

export type VoicePhase = 'idle' | 'starting' | 'listening' | 'processing' | 'unavailable' | 'error'

export interface VoiceSnapshot {
  phase: VoicePhase
  transcript: string
  hint: string
}
