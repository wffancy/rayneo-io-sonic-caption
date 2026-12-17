import {
  Buffer,
  Column,
  Image,
  Row,
  Space,
  Text,
  UIScene,
  clipboard,
  imageLoader,
  logger,
  state,
  type ImageLoadTask,
  type Size,
  type UI,
} from 'rapp'
import { ACTION_LABELS, PhoneMediaBridge, parseBridgePairing } from './mediaBridge'
import type { BridgeConnectionState, MediaAction, NowPlayingStatus, VoiceSnapshot } from './types'
import { VoiceCommandController } from './voiceCommand'

const COLORS = {
  background: 0x060d0b,
  stageBg: 0x0c1a16,
  barBg: 0x0f221d,
  coverBg: 0x163128,
  lyricPrimary: 0xf4fff9,
  lyricNext: 0x74a392,
  titleText: 0xeafbf2,
  artistText: 0x8fb5a6,
  btnNormal: 0x163028,
  btnFocused: 0x2b8264,
  btnPrimaryNormal: 0x1f4d3d,
  btnPrimaryFocused: 0x35a37d,
  btnVoiceNormal: 0x192d3e,
  btnVoiceFocused: 0x2c6999,
  btnLinkNormal: 0x122620,
  btnLinkFocused: 0x2b8264,
}

const DEFAULT_COVER_RES = '@icons/cover_default.svg'

export class AudioControlScene extends UIScene {
  private readonly bridge = new PhoneMediaBridge()
  private readonly voice: VoiceCommandController

  // Responsive layout states (default RayNeo iO viewport: 540x220)
  private readonly width = state(540)
  private readonly height = state(220)
  private readonly contentWidth = state(516)
  private readonly stageHeight = state(132)
  private readonly stageTextWidth = state(488)
  private readonly barInnerWidth = state(500)
  private readonly metaGroupWidth = state(226)
  private readonly metaTextWidth = state(160)

  // Live UI states
  private readonly linkIcon = state('@icons/link_off.svg')
  private readonly playIcon = state('@icons/play.svg')
  private readonly voiceIcon = state('@icons/mic.svg')
  private readonly primaryLyric = state('')
  private readonly nextLyric = state('')
  private readonly trackTitle = state('')
  private readonly trackArtist = state('')
  private readonly coverRes = state(DEFAULT_COVER_RES)

  private isPlaying = false
  private busyAction = false
  private lastKnownLyric = ''
  private lastKnownNextLyric = ''
  private activeCoverTask: ImageLoadTask | null = null
  private lastCoverKey = ''
  private coverLoadSeq = 0

  constructor(container: ConstructorParameters<typeof UIScene>[0]) {
    super(container)
    this.bridge.setCallbacks({
      onStatus: status => this.applyNowPlaying(status),
      onConnectionChange: (connState, detail) => {
        this.updateBridgeState(connState)
        if (connState === 'disconnected' && !this.primaryLyric.get() && !this.trackTitle.get() && detail) {
          this.primaryLyric.set(detail === 'PERMISSION_DENIED' ? '请在手机允许连接' : '桥接未连接')
          this.nextLyric.set('')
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
    const w = Math.max(360, size.width)
    const h = Math.max(168, size.height)
    const pad = 12
    const innerW = Math.max(336, w - pad * 2)
    const innerH = Math.max(144, h - pad * 2)
    // Reserve: 10px gap + 54px bottom mini player bar = 64px
    const stageH = Math.max(80, innerH - 64)
    const barInnerW = Math.max(320, innerW - 16)
    // Right controls dock fixed at 256px + 12px gap = 268px
    const leftGroupW = Math.max(110, barInnerW - 268)

    this.width.set(w)
    this.height.set(h)
    this.contentWidth.set(innerW)
    this.stageHeight.set(stageH)
    this.stageTextWidth.set(Math.max(280, innerW - 28))
    this.barInnerWidth.set(barInnerW)
    this.metaGroupWidth.set(leftGroupW)
    // 38px cover + 10px gap + 14px icon + 5px gap = 67px
    this.metaTextWidth.set(Math.max(60, leftGroupW - 67))
  }

  protected override buildContent(): UI {
    this.setFocusWrapEnabled(true)

    return Column({}, [
      // Top panoramic dual-line lyric / live caption stage
      Column({ align: 'center', justify: 'center' }, [
        Text({ maxLines: 2, gravity: 'center', str: this.primaryLyric }).style({
          width: this.stageTextWidth,
          height: 60,
          fontSize: 22,
          textColor: COLORS.lyricPrimary,
        }),
        Space(6),
        Text({ maxLines: 1, gravity: 'center', str: this.nextLyric }).style({
          width: this.stageTextWidth,
          height: 24,
          fontSize: 14,
          textColor: COLORS.lyricNext,
        }),
      ]).style({
        width: this.contentWidth,
        height: this.stageHeight,
        padding: 14,
        background: COLORS.stageBg,
        borderRadius: 16,
      }),

      Space(10),

      // Bottom full-width mini player & knob control bar
      Row({ align: 'center', justify: 'between' }, [
        // Left: mini album cover + compact title & artist
        Row({ align: 'center' }, [
          Column({ align: 'center', justify: 'center' }, [
            Image({ res: this.coverRes }).style({
              width: 38,
              height: 38,
              borderRadius: 8,
            }),
          ]).style({
            width: 38,
            height: 38,
            background: COLORS.coverBg,
            borderRadius: 8,
          }),
          Space(10),
          Column({ justify: 'center' }, [
            Row({ align: 'center' }, [
              Image({ res: '@icons/music.svg' }).style({ width: 13, height: 13 }),
              Space(5),
              Text({ maxLines: 1, gravity: 'centerStart', str: this.trackTitle }).style({
                width: this.metaTextWidth,
                height: 20,
                fontSize: 14,
                textColor: COLORS.titleText,
              }),
            ]).style({ height: 20 }),
            Row({ align: 'center' }, [
              Image({ res: '@icons/artist.svg' }).style({ width: 11, height: 11 }),
              Space(6),
              Text({ maxLines: 1, gravity: 'centerStart', str: this.trackArtist }).style({
                width: this.metaTextWidth,
                height: 16,
                fontSize: 11,
                textColor: COLORS.artistText,
              }),
            ]).style({ height: 16 }),
          ]).style({ height: 38 }),
        ]).style({ width: this.metaGroupWidth, height: 38 }),

        Space(12),

        // Right: 5 compact pure-icon knob buttons (prev, play/pause, next, voice, link/pair)
        Row({ align: 'center', justify: 'end' }, [
          this.iconButton('@icons/prev.svg', 46, 16, COLORS.btnNormal, COLORS.btnFocused, () => {
            void this.executeMediaAction('previous')
          }),
          Space(7),
          this.iconButton(this.playIcon, 52, 16, COLORS.btnPrimaryNormal, COLORS.btnPrimaryFocused, () => {
            void this.executeMediaAction('toggle')
          }),
          Space(7),
          this.iconButton('@icons/next.svg', 46, 16, COLORS.btnNormal, COLORS.btnFocused, () => {
            void this.executeMediaAction('next')
          }),
          Space(7),
          this.iconButton(this.voiceIcon, 46, 16, COLORS.btnVoiceNormal, COLORS.btnVoiceFocused, () => {
            void this.voice.toggleListening()
          }),
          Space(7),
          this.iconButton(this.linkIcon, 38, 15, COLORS.btnLinkNormal, COLORS.btnLinkFocused, () => {
            void this.pairOrReconnect()
          }),
        ]).style({ width: 256, height: 38 }),
      ]).style({
        width: this.contentWidth,
        height: 54,
        padding: 8,
        background: COLORS.barBg,
        borderRadius: 14,
      }),
    ]).style({
      width: this.width,
      height: this.height,
      padding: 12,
      background: COLORS.background,
    })
  }

  private iconButton(
    res: string | typeof this.playIcon,
    btnWidth: number,
    iconSize: number,
    normalBg: number,
    focusedBg: number,
    onClick: () => void,
  ): UI {
    return Column({ align: 'center', justify: 'center' }, [
      Image({ res }).style({ width: iconSize, height: iconSize }),
    ])
      .style({
        width: btnWidth,
        height: 34,
        focusable: true,
        background: { normal: normalBg, focused: focusedBg },
        borderRadius: 10,
      })
      .onClick(onClick)
  }

  private async initBridge(): Promise<void> {
    await this.bridge.loadSavedConfig()
    await this.bridge.connect()
  }

  private async pairOrReconnect(): Promise<void> {
    try {
      const clip = await clipboard.read()
      const parsed = parseBridgePairing(clip)
      if (parsed) {
        await this.bridge.saveConfig(parsed.wsUrl, parsed.certificateSha256)
        this.primaryLyric.set('正在配对手机桥接...')
        this.nextLyric.set('')
      }
    } catch (err) {
      void logger.warn(`[AudioControl] Clipboard read skipped: ${String(err)}`)
    }
    const ok = await this.bridge.connect()
    if (ok) {
      await this.bridge.requestStatus()
    }
  }

  private applyNowPlaying(status: NowPlayingStatus): void {
    this.updateBridgeState('connected')

    if (typeof status.playing === 'boolean') {
      this.isPlaying = status.playing
      this.playIcon.set(this.isPlaying ? '@icons/pause.svg' : '@icons/play.svg')
    }
    if (status.title !== undefined) {
      this.trackTitle.set(status.title)
    }
    if (status.artist !== undefined) {
      this.trackArtist.set(status.artist)
    }

    if (status.caption !== undefined) {
      this.lastKnownLyric = status.caption
      this.primaryLyric.set(status.caption)
      if (status.nextLyric !== undefined) {
        this.lastKnownNextLyric = status.nextLyric
        this.nextLyric.set(status.nextLyric)
      }
    } else if (status.lyric !== undefined || status.nextLyric !== undefined) {
      const mainLine = status.lyric ?? this.lastKnownLyric
      const upcomingLine = status.nextLyric ?? ''
      this.lastKnownLyric = mainLine
      this.lastKnownNextLyric = upcomingLine

      if (mainLine) {
        this.primaryLyric.set(mainLine)
        this.nextLyric.set(upcomingLine)
      } else if (upcomingLine) {
        // Intro before first lyric line: show upcoming line gently
        this.primaryLyric.set(this.trackTitle.get() || upcomingLine)
        this.nextLyric.set(this.trackTitle.get() ? upcomingLine : '')
      } else if (this.trackTitle.get()) {
        this.primaryLyric.set(this.trackTitle.get())
        this.nextLyric.set(this.trackArtist.get())
      }
    } else if (!this.lastKnownLyric && this.trackTitle.get()) {
      this.primaryLyric.set(this.trackTitle.get())
      this.nextLyric.set(this.trackArtist.get())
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
        if (!this.primaryLyric.get()) {
          this.primaryLyric.set(voiceText || ACTION_LABELS[action])
        }
      } else {
        this.updateBridgeState('disconnected')
        this.primaryLyric.set(result.message)
        this.nextLyric.set('')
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
      this.primaryLyric.set(snapshot.transcript || '…')
      this.nextLyric.set('')
      return
    }

    this.voiceIcon.set('@icons/mic.svg')
    if (snapshot.transcript) {
      this.primaryLyric.set(snapshot.transcript)
    } else if (snapshot.phase === 'unavailable') {
      this.primaryLyric.set('未配置语音')
    } else if (snapshot.phase === 'error') {
      this.primaryLyric.set('语音不可用')
    } else if (this.lastKnownLyric) {
      this.primaryLyric.set(this.lastKnownLyric)
      this.nextLyric.set(this.lastKnownNextLyric)
    }
  }
}
