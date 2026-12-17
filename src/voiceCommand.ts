import { logger, speechRecognition, type SpeechError, type SpeechResult, type SpeechSession } from 'rapp'
import type { MediaAction, VoiceSnapshot } from './types'

/**
 * Deterministic Chinese & English voice command parser for media playback.
 */
export function parseVoiceCommand(rawText: string): MediaAction | null {
  const text = rawText.trim().toLowerCase().replace(/[，。！？、,.!?~\s]+/g, '')
  if (!text) return null

  // Next track
  if (
    text.includes('下一首') ||
    text.includes('下一个') ||
    text.includes('下一曲') ||
    text.includes('切歌') ||
    text.includes('换一首') ||
    text.includes('跳过') ||
    text.includes('next') ||
    text.includes('skip')
  ) {
    return 'next'
  }

  // Previous track
  if (
    text.includes('上一首') ||
    text.includes('上一个') ||
    text.includes('上一曲') ||
    text.includes('前一首') ||
    text.includes('上一集') ||
    text.includes('previous') ||
    text.includes('prev')
  ) {
    return 'previous'
  }

  // Toggle
  if (text.includes('播放暂停') || text.includes('暂停播放') || text.includes('切换播放') || text.includes('toggle')) {
    return 'toggle'
  }

  // Pause
  if (
    text.includes('暂停') ||
    text.includes('停止') ||
    text.includes('停一下') ||
    text.includes('别放了') ||
    text.includes('关掉音乐') ||
    text.includes('pause') ||
    text.includes('stop')
  ) {
    return 'pause'
  }

  // Play / Resume
  if (
    text.includes('播放') ||
    text.includes('继续') ||
    text.includes('开始') ||
    text.includes('恢复') ||
    text.includes('play') ||
    text.includes('resume')
  ) {
    return 'play'
  }

  return null
}

export interface VoiceControllerCallbacks {
  onUpdate: (snapshot: VoiceSnapshot) => void
  onCommand: (action: MediaAction, transcript: string) => void
}

export class VoiceCommandController {
  private readonly callbacks: VoiceControllerCallbacks
  private activeSessionId: string | null = null
  private phase: VoiceSnapshot['phase'] = 'idle'
  private transcript = ''
  private finishing = false
  private pendingResults: SpeechResult[] = []
  private pendingCompleted = false
  private unsubscribers: Array<() => void> = []

  constructor(callbacks: VoiceControllerCallbacks) {
    this.callbacks = callbacks
  }

  get isActive(): boolean {
    return this.phase === 'starting' || this.phase === 'listening' || this.phase === 'processing'
  }

  async toggleListening(): Promise<void> {
    if (this.phase === 'starting' || this.phase === 'processing') {
      return
    }
    if (this.phase === 'listening') {
      await this.finishSession()
      return
    }
    await this.startSession()
  }

  async startSession(): Promise<void> {
    this.cleanupListeners()
    this.activeSessionId = null
    this.transcript = ''
    this.finishing = false
    this.pendingResults = []
    this.pendingCompleted = false

    let caps
    try {
      caps = await speechRecognition.capabilities()
    } catch (err) {
      this.emit('error', '', `语音能力检查失败：${this.formatError(err)}`)
      return
    }

    if (!caps.available) {
      this.emit('unavailable', '', '请先在手机 DevTool → 语音输入 配置语音服务')
      return
    }

    this.emit('starting', '', '正在开启语音识别...')

    // Subscribe BEFORE start() per official SDK contract
    const offResult = speechRecognition.onResult(result => this.handleResult(result))
    const offState = speechRecognition.onState(session => this.handleState(session))
    const offError = speechRecognition.onError(error => this.handleError(error))
    this.unsubscribers = [offResult, offState, offError]

    try {
      const session = await speechRecognition.start({
        source: 'default',
        language: 'zh-CN',
      })
      this.activeSessionId = session.sessionId
      this.emit('listening', this.transcript, '请说出指令：播放 / 暂停 / 下一首 / 上一首（再按结束）')

      // Flush buffered events that arrived before start() resolved
      for (const buffered of this.pendingResults) {
        this.applyResult(buffered)
      }
      this.pendingResults = []

      if (this.pendingCompleted) {
        this.pendingCompleted = false
        await this.finishSession()
      }
    } catch (err) {
      this.cleanupListeners()
      this.activeSessionId = null
      this.emit('error', '', this.humanizeSpeechError(err))
    }
  }

  async finishSession(): Promise<void> {
    const sessionId = this.activeSessionId
    if (!sessionId || this.finishing) return
    this.finishing = true
    this.emit('processing', this.transcript, '正在识别语音指令...')

    try {
      const finalRes = await speechRecognition.finish(sessionId)
      const finalText = (finalRes.text || this.transcript || '').trim()
      this.cleanupListeners()
      this.activeSessionId = null
      this.finishing = false

      if (!finalText) {
        this.emit('idle', '', '未识别到语音，请再试一次')
        return
      }

      const action = parseVoiceCommand(finalText)
      if (action) {
        this.emit('idle', finalText, `识别指令：「${finalText}」`)
        this.callbacks.onCommand(action, finalText)
      } else {
        this.emit('idle', finalText, `未匹配指令：「${finalText}」`)
      }
    } catch (err) {
      this.cleanupListeners()
      this.activeSessionId = null
      this.finishing = false
      this.emit('idle', this.transcript, this.humanizeSpeechError(err))
    }
  }

  dispose(): void {
    const sessionId = this.activeSessionId
    this.activeSessionId = null
    this.cleanupListeners()
    if (sessionId) {
      void speechRecognition.cancel(sessionId).catch(() => {})
    }
  }

  private handleResult(result: SpeechResult): void {
    if (!this.activeSessionId) {
      this.pendingResults.push(result)
      return
    }
    this.applyResult(result)
  }

  private applyResult(result: SpeechResult): void {
    if (this.activeSessionId && result.sessionId !== this.activeSessionId) return
    if (result.text) {
      this.transcript = result.text
      this.emit('listening', this.transcript, '聆听中...（再按语音键结束并执行）')
    }
  }

  private handleState(session: SpeechSession): void {
    if (!this.activeSessionId) {
      if (session.state === 'completed') {
        this.pendingCompleted = true
      }
      return
    }
    if (session.sessionId !== this.activeSessionId) return

    if (session.state === 'completed') {
      void this.finishSession()
    } else if (session.state === 'cancelled') {
      this.cleanupListeners()
      this.activeSessionId = null
      this.finishing = false
      this.emit('idle', this.transcript, '语音识别已取消')
    }
  }

  private handleError(error: SpeechError): void {
    if (this.activeSessionId && error.sessionId !== this.activeSessionId) return
    void logger.warn(`[VoiceCommand] error ${error.code}: ${error.message}`)
    this.cleanupListeners()
    this.activeSessionId = null
    this.finishing = false
    this.emit('error', this.transcript, this.humanizeSpeechCode(error.code, error.message))
  }

  private cleanupListeners(): void {
    for (const off of this.unsubscribers) {
      try {
        off()
      } catch {
        // ignore unsubscribe errors
      }
    }
    this.unsubscribers = []
  }

  private emit(phase: VoiceSnapshot['phase'], transcript: string, hint: string): void {
    this.phase = phase
    this.callbacks.onUpdate({ phase, transcript, hint })
  }

  private formatError(err: unknown): string {
    return err instanceof Error ? err.message : String(err)
  }

  private humanizeSpeechError(err: unknown): string {
    const raw = this.formatError(err)
    const code = (err as { code?: string } | null)?.code ?? ''
    return this.humanizeSpeechCode(code, raw)
  }

  private humanizeSpeechCode(code: string, fallback: string): string {
    if (code === 'ASR_NO_SPEECH' || fallback.includes('ASR_NO_SPEECH')) {
      return '未检测到说话声，请靠近麦克风重试'
    }
    if (code === 'ASR_UNCONFIGURED' || fallback.includes('ASR_UNCONFIGURED')) {
      return '请先在手机 DevTool → 语音输入 配置语音服务'
    }
    if (code === 'PERMISSION_DENIED' || fallback.includes('PERMISSION_DENIED')) {
      return '需要麦克风权限才能使用语音控制'
    }
    if (code === 'SOURCE_UNAVAILABLE' || fallback.includes('SOURCE_UNAVAILABLE')) {
      return '麦克风不可用（模拟器可在 DevTool 切手机麦克风）'
    }
    if (code === 'BUSY' || fallback.includes('BUSY')) {
      return '语音通道忙碌中，请稍后再试'
    }
    return `语音识别失败：${fallback}`
  }
}
