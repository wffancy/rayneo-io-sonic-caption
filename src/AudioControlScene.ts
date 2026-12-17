import {
  Buffer,
  Column,
  Image,
  Row,
  Space,
  Text,
  UIScene,
  imageLoader,
  logger,
  state,
  type ImageLoadTask,
  type Size,
  type UI,
} from 'rapp'
import { ACTION_LABELS, PhoneMediaBridge } from './mediaBridge'
import type { BridgeConnectionState, MediaAction, NowPlayingStatus, VoiceSnapshot } from './types'
import { VoiceCommandController } from './voiceCommand'

const COLORS = {
  background: 0x060d0b,
  surface: 0x0e1e19,
  coverBg: 0x152e26,
  text: 0xf4fff9,
  muted: 0x9cc4b4,
  btnNormal: 0x152c25,
  btnFocused: 0x2a7a5f,
  btnPrimaryNormal: 0x1e4739,
  btnPrimaryFocused: 0x359c78,
  btnVoiceNormal: 0x182b3b,
  btnVoiceFocused: 0x2b6594,
}

const DEFAULT_COVER_RES = '@icons/cover_default.svg'

export class AudioControlScene extends UIScene {
  private readonly bridge = new PhoneMediaBridge()
  private readonly voice: VoiceCommandController

  // Responsive layout states (default RayNeo iO viewport: 540x220)
  private readonly width = state(540)
  private readonly height = state(220)
  private readonly contentWidth = state(512)
  private readonly nowPlayingBoxHeight = state(112)
  private readonly metaColumnWidth = state(382)
  private readonly metaTextWidth = state(348)
  private readonly coverSize = state(82)
  private readonly buttonWidth = state(68)

  // Minimal icon states, structured now-playing fields, and dynamic album cover
  private readonly linkIcon = state('@icons/link_off.svg')
  private readonly playIcon = state('@icons/play.svg')
  private readonly voiceIcon = state('@icons/mic.svg')
  private readonly trackTitle = state('')
  private readonly trackArtist = state('')
  private readonly coverRes = state(DEFAULT_COVER_RES)

  private isPlaying = false
  private busyAction = false
  private activeCoverTask: ImageLoadTask | null = null
  private lastCoverKey = ''
  private coverLoadSeq = 0

  constructor(container: ConstructorParameters<typeof UIScene>[0]) {
    super(container)
    this.bridge.setCallbacks({
      onStatus: status => this.applyNowPlaying(status),
      onConnectionChange: (connState, detail) => {
        this.updateBridgeState(connState)
        if (connState === 'disconnected' && !this.trackTitle.get() && detail) {
          this.trackTitle.set(detail === 'PERMISSION_DENIED' ? '请在手机允许连接' : '桥接未连接')
          this.trackArtist.set('')
        }
      },
    })
    this.voice = new VoiceCommandController({
      onUpdate: snapshot => this.handleVoiceUpdate(snapshot),
      onCommand: (action, transcript) => {
        void this.executeMediaAction(action, transcript)
      },
    })
  }

  protected override onCreate(): void {
    this.container.registerSceneCleanup(() => {
      this.voice.dispose()
      this.bridge.dispose()
      this.disposeCoverTask()
    })
    void this.initBridge()
  }

  protected override onResize(size: Size): void {
    super.onResize(size)
    const w = Math.max(320, size.width)
    const h = Math.max(160, size.height)
    const pad = 14
    const innerW = Math.max(280, w - pad * 2)
    const innerH = Math.max(132, h - pad * 2)
    // Reserve: 20 (top bar) + 8 (gap) + 12 (gap) + 40 (compact icon dock) = 80px
    const boxH = Math.max(76, innerH - 80)
    const cardInnerW = Math.max(240, innerW - 32)
    const coverDim = Math.min(84, Math.max(56, boxH - 28))
    const leftW = Math.max(160, cardInnerW - coverDim - 14)
    const btnW = Math.min(72, Math.max(52, Math.floor((innerW - 14 * 3) / 4)))

    this.width.set(w)
    this.height.set(h)
    this.contentWidth.set(innerW)
    this.nowPlayingBoxHeight.set(boxH)
    this.coverSize.set(coverDim)
    this.metaColumnWidth.set(leftW)
    // 22px icon slot + 12px gap = 34px
    this.metaTextWidth.set(Math.max(120, leftW - 34))
    this.buttonWidth.set(btnW)
  }

  protected override buildContent(): UI {
    this.setFocusWrapEnabled(true)

    return Column({}, [
      // Minimal icon-only top status bar
      Row({ align: 'center', justify: 'between' }, [
        Image({ res: '@icons/wave.svg' }).style({ width: 16, height: 16 }),
        Image({ res: this.linkIcon }).style({ width: 16, height: 16 }),
      ]).style({ width: this.contentWidth, height: 20 }),

      Space(8),

      // Primary now-playing card: left song+artist metadata, right album cover art
      Row({ align: 'center', justify: 'between' }, [
        Column({ justify: 'center' }, [
          Row({ align: 'center' }, [
            Column({ align: 'center', justify: 'center' }, [
              Image({ res: '@icons/music.svg' }).style({ width: 20, height: 20 }),
            ]).style({ width: 22, height: 28 }),
            Space(12),
            Text({ maxLines: 1, gravity: 'centerStart', str: this.trackTitle }).style({
              width: this.metaTextWidth,
              height: 32,
              fontSize: 22,
              textColor: COLORS.text,
            }),
          ]).style({ width: this.metaColumnWidth, height: 32 }),

          Space(10),

          Row({ align: 'center' }, [
            Column({ align: 'center', justify: 'center' }, [
              Image({ res: '@icons/artist.svg' }).style({ width: 16, height: 16 }),
            ]).style({ width: 22, height: 22 }),
            Space(12),
            Text({ maxLines: 1, gravity: 'centerStart', str: this.trackArtist }).style({
              width: this.metaTextWidth,
              height: 22,
              fontSize: 15,
              textColor: COLORS.muted,
            }),
          ]).style({ width: this.metaColumnWidth, height: 22 }),
        ]).style({ width: this.metaColumnWidth, height: this.coverSize }),

        Space(14),

        Column({ align: 'center', justify: 'center' }, [
          Image({ res: this.coverRes }).style({
            width: this.coverSize,
            height: this.coverSize,
            borderRadius: 12,
          }),
        ]).style({
          width: this.coverSize,
          height: this.coverSize,
          background: COLORS.coverBg,
          borderRadius: 12,
        }),
      ]).style({
        width: this.contentWidth,
        height: this.nowPlayingBoxHeight,
        padding: 16,
        background: COLORS.surface,
        borderRadius: 16,
      }),

      Space(12),

      // Compact, centered pure-icon knob control dock
      Row({ align: 'center', justify: 'center' }, [
        this.iconButton('@icons/prev.svg', COLORS.btnNormal, COLORS.btnFocused, () => {
          void this.executeMediaAction('previous')
        }),
        Space(14),
        this.iconButton(this.playIcon, COLORS.btnPrimaryNormal, COLORS.btnPrimaryFocused, () => {
          void this.executeMediaAction('toggle')
        }),
        Space(14),
        this.iconButton('@icons/next.svg', COLORS.btnNormal, COLORS.btnFocused, () => {
          void this.executeMediaAction('next')
        }),
        Space(14),
        this.iconButton(this.voiceIcon, COLORS.btnVoiceNormal, COLORS.btnVoiceFocused, () => {
          void this.voice.toggleListening()
        }),
      ]).style({ width: this.contentWidth, height: 40 }),
    ]).style({
      width: this.width,
      height: this.height,
      padding: 14,
      background: COLORS.background,
    })
  }

  private iconButton(
    res: string | typeof this.playIcon,
    normalBg: number,
    focusedBg: number,
    onClick: () => void,
  ): UI {
    return Column({ align: 'center', justify: 'center' }, [
      Image({ res }).style({ width: 18, height: 18 }),
    ])
      .style({
        width: this.buttonWidth,
        height: 38,
        focusable: true,
        background: { normal: normalBg, focused: focusedBg },
        borderRadius: 12,
      })
      .onClick(onClick)
  }

  private async initBridge(): Promise<void> {
    await this.bridge.loadSavedConfig()
    await this.bridge.connect()
  }

  private applyNowPlaying(status: NowPlayingStatus): void {
    if (typeof status.playing === 'boolean') {
      this.isPlaying = status.playing
      this.playIcon.set(this.isPlaying ? '@icons/pause.svg' : '@icons/play.svg')
    }
    if (status.caption) {
      this.trackTitle.set(status.caption)
      if (status.title || status.artist) {
        this.trackArtist.set([status.title, status.artist].filter(Boolean).join(' · '))
      }
    } else {
      if (status.title !== undefined) {
        this.trackTitle.set(status.title)
      }
      if (status.artist !== undefined) {
        this.trackArtist.set(status.artist)
      }
    }

    if (status.coverBase64 || status.coverSvg || status.coverUrl) {
      void this.updateCoverArt(status)
    }
  }

  private async updateCoverArt(status: NowPlayingStatus): Promise<void> {
    const key = status.coverBase64
      ? `b64:${status.coverBase64.length}:${status.coverBase64.slice(0, 32)}`
      : status.coverSvg
        ? `svg:${status.coverSvg.length}:${status.coverSvg.slice(0, 32)}`
        : status.coverUrl
          ? `url:${status.coverUrl}`
          : ''

    if (!key || key === this.lastCoverKey) return
    const seq = ++this.coverLoadSeq

    let task: ImageLoadTask
    try {
      if (status.coverBase64) {
        const bytes = Buffer.from(status.coverBase64, 'base64')
        task = imageLoader.registerImage(new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength))
      } else if (status.coverSvg) {
        task = imageLoader.registerImage(status.coverSvg)
      } else {
        task = imageLoader.load(status.coverUrl!)
      }
    } catch (err) {
      void logger.warn(`[AudioControl] Failed to prepare cover art: ${String(err)}`)
      return
    }

    try {
      const resourceId = await task.result
      if (seq !== this.coverLoadSeq) {
        task.dispose()
        return
      }
      const prevTask = this.activeCoverTask
      this.activeCoverTask = task
      this.lastCoverKey = key
      this.coverRes.set(resourceId)
      if (prevTask) {
        prevTask.dispose()
      }
    } catch (err) {
      task.dispose()
      void logger.warn(`[AudioControl] Cover art load error: ${String(err)}`)
    }
  }

  private disposeCoverTask(): void {
    this.coverLoadSeq++
    if (this.activeCoverTask) {
      this.activeCoverTask.dispose()
      this.activeCoverTask = null
    }
    this.lastCoverKey = ''
  }

  private updateBridgeState(next: BridgeConnectionState): void {
    this.linkIcon.set(next === 'connected' ? '@icons/link_on.svg' : '@icons/link_off.svg')
  }

  private async executeMediaAction(action: MediaAction, voiceText?: string): Promise<void> {
    if (this.busyAction) return
    this.busyAction = true

    try {
      const result = await this.bridge.sendAction(action)
      if (result.ok) {
        this.updateBridgeState('connected')
        this.applyOptimisticPlayState(action)
        if (!this.trackTitle.get()) {
          this.trackTitle.set(voiceText || ACTION_LABELS[action])
        }
      } else {
        this.updateBridgeState('disconnected')
        this.trackTitle.set(result.message)
        this.trackArtist.set('')
      }
      void logger.info(`[AudioControl] action=${action} ok=${result.ok}`)
    } finally {
      this.busyAction = false
    }
  }

  private applyOptimisticPlayState(action: MediaAction): void {
    if (action === 'play' || action === 'next' || action === 'previous') {
      this.isPlaying = true
    } else if (action === 'pause') {
      this.isPlaying = false
    } else if (action === 'toggle') {
      this.isPlaying = !this.isPlaying
    }
    this.playIcon.set(this.isPlaying ? '@icons/pause.svg' : '@icons/play.svg')
  }

  private handleVoiceUpdate(snapshot: VoiceSnapshot): void {
    if (snapshot.phase === 'starting' || snapshot.phase === 'listening' || snapshot.phase === 'processing') {
      this.voiceIcon.set('@icons/mic_active.svg')
      this.trackTitle.set(snapshot.transcript || '…')
      return
    }

    this.voiceIcon.set('@icons/mic.svg')
    if (snapshot.transcript) {
      this.trackTitle.set(snapshot.transcript)
    } else if (snapshot.phase === 'unavailable') {
      this.trackTitle.set('未配置语音')
    } else if (snapshot.phase === 'error') {
      this.trackTitle.set('语音不可用')
    }
  }
}
