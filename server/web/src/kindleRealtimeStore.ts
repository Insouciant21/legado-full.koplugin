import { useCallback, useEffect, useSyncExternalStore } from 'react'
import {
  api,
  ApiRequestError,
  getCsrfToken,
  onCsrfTokenChange,
  type KindleAutoPublishStatus,
  type KindleDevice,
  type KindleDraftResponse,
  type KindleProgressConflict,
  type KindleRealtimeEnvelope,
  type KindleRealtimeTopic,
} from './api'

export type KindleAuthErrorKind = 'unauthorized' | 'forbidden'
export type KindleAuthErrorSource = 'ws' | 'http'

export type KindleAuthErrorEvent = {
  kind: KindleAuthErrorKind
  source: KindleAuthErrorSource
  message: string
}

export type KindleRealtimeState = {
  autoStatus: KindleAutoPublishStatus | null
  draft: KindleDraftResponse | null
  devices: KindleDevice[]
  conflicts: KindleProgressConflict[]
  loaded: Record<KindleRealtimeTopic, boolean>
  topicRevisions: Record<KindleRealtimeTopic, number>
  topicErrors: Record<KindleRealtimeTopic, string>
  connected: boolean
  authError: boolean
  epoch: string | null
  revision: number
  error: string
}

const ALL_TOPICS: KindleRealtimeTopic[] = ['auto', 'draft', 'devices', 'conflicts']
const RECONNECT_BACKOFF_MS = [1_000, 2_000, 4_000, 8_000, 16_000, 30_000]
const FALLBACK_POLL_MS = 30_000
const DISCONNECT_GRACE_MS = 1_500
const CLIENT_PING_MS = 25_000
const PONG_DEADLINE_MS = 4_000

const CLOSE_UNAUTHORIZED = 4401
const CLOSE_FORBIDDEN = 4403

function emptyLoaded(): Record<KindleRealtimeTopic, boolean> {
  return { auto: false, draft: false, devices: false, conflicts: false }
}

function emptyTopicRevisions(): Record<KindleRealtimeTopic, number> {
  return { auto: 0, draft: 0, devices: 0, conflicts: 0 }
}

function emptyTopicErrors(): Record<KindleRealtimeTopic, string> {
  return { auto: '', draft: '', devices: '', conflicts: '' }
}

function initialState(): KindleRealtimeState {
  return {
    autoStatus: null,
    draft: null,
    devices: [],
    conflicts: [],
    loaded: emptyLoaded(),
    topicRevisions: emptyTopicRevisions(),
    topicErrors: emptyTopicErrors(),
    connected: false,
    authError: false,
    epoch: null,
    revision: 0,
    error: '',
  }
}

function isAuthHttpError(err: unknown): err is ApiRequestError {
  return err instanceof ApiRequestError && (err.status === 401 || err.status === 403)
}

class KindleRealtimeStore {
  private state: KindleRealtimeState = initialState()
  private listeners = new Set<() => void>()
  private authErrorListeners = new Set<(event: KindleAuthErrorEvent) => void>()
  private topicRefs: Record<KindleRealtimeTopic, number> = {
    auto: 0,
    draft: 0,
    devices: 0,
    conflicts: 0,
  }
  private socket: WebSocket | null = null
  private lastSentTopicsKey = ''
  private subscribedOnWire = new Set<KindleRealtimeTopic>()
  private wsDisabled = false
  private sessionGen = 0
  private connectionGen = 0
  private reconnectAttempt = 0
  private reconnectTimer: number | null = null
  private fallbackTimer: number | null = null
  private graceTimer: number | null = null
  private pingTimer: number | null = null
  private pongDeadlineTimer: number | null = null
  private fallbackAbort: AbortController | null = null
  private manualRefreshAbort: AbortController | null = null
  private visibilityBound = false

  constructor() {
    if (typeof window !== 'undefined') {
      onCsrfTokenChange(token => this.handleSessionChange(token))
    }
  }

  subscribeListener = (listener: () => void) => {
    this.listeners.add(listener)
    return () => {
      this.listeners.delete(listener)
    }
  }

  onAuthError(listener: (event: KindleAuthErrorEvent) => void): () => void {
    this.authErrorListeners.add(listener)
    return () => {
      this.authErrorListeners.delete(listener)
    }
  }

  getSnapshot = (): KindleRealtimeState => this.state

  private emit() {
    this.listeners.forEach(listener => listener())
  }

  private setState(updater: (prev: KindleRealtimeState) => KindleRealtimeState) {
    const next = updater(this.state)
    if (next === this.state) return
    this.state = next
    this.emit()
  }

  private activeTopics(): KindleRealtimeTopic[] {
    return ALL_TOPICS.filter(topic => this.topicRefs[topic] > 0)
  }

  private hasSubscribers(): boolean {
    return this.activeTopics().length > 0
  }

  retainTopics(topics: KindleRealtimeTopic[]): () => void {
    const unique = Array.from(new Set(topics))
    if (unique.length === 0) return () => undefined

    const wasInGrace = this.graceTimer !== null
    this.clearGraceTimer()
    const prevKey = this.activeTopics().join(',')
    for (const topic of unique) {
      this.topicRefs[topic] += 1
    }
    const nextTopics = this.activeTopics()
    const nextKey = nextTopics.join(',')

    this.bindVisibility()

    if (!this.state.authError && getCsrfToken()) {
      if (this.wsDisabled) {
        if (this.fallbackTimer === null) {
          this.startFallbackPolling()
        } else if (nextKey !== prevKey) {
          // Immediately fetch newly added topics instead of waiting up to 30s for the next poll tick.
          void this.fetchFallbackSnapshot()
        }
      } else if (this.socket && this.socket.readyState === WebSocket.OPEN) {
        if (nextKey !== prevKey || (wasInGrace && nextKey !== this.lastSentTopicsKey)) {
          this.sendSubscribe(this.socket, nextTopics)
        }
        if (!this.state.connected && this.fallbackTimer !== null && nextKey !== prevKey) {
          void this.fetchFallbackSnapshot()
        }
      } else {
        if (this.fallbackTimer !== null && nextKey !== prevKey) {
          void this.fetchFallbackSnapshot()
        }
        if (
          this.reconnectTimer === null &&
          (!this.socket || this.socket.readyState === WebSocket.CLOSED || this.socket.readyState === WebSocket.CLOSING)
        ) {
          this.connect()
        }
      }
    }

    let released = false
    return () => {
      if (released) return
      released = true
      const beforeKey = this.activeTopics().join(',')
      for (const topic of unique) {
        this.topicRefs[topic] = Math.max(0, this.topicRefs[topic] - 1)
      }
      const remaining = this.activeTopics()
      if (remaining.length === 0) {
        this.scheduleDisconnectGrace()
      } else if (
        remaining.join(',') !== beforeKey &&
        this.socket &&
        this.socket.readyState === WebSocket.OPEN
      ) {
        this.sendSubscribe(this.socket, remaining)
      }
    }
  }

  /**
   * Recover when the app re-verifies `/api/auth/session` and confirms the HTTP session is still valid
   * (even when the CSRF token string did not change).
   */
  recoverAuthenticatedSession(
    mode: 'realtime' | 'fallback_only' | 'deferred_fallback' = 'realtime',
    errorMessage?: string,
  ) {
    if (!getCsrfToken()) return
    if (mode === 'realtime' && !this.state.authError && !this.wsDisabled) return
    this.sessionGen += 1
    this.connectionGen += 1
    this.teardownConnection(false)
    this.reconnectAttempt = 0
    this.wsDisabled = mode !== 'realtime'
    this.state = {
      ...initialState(),
      authError: false,
      error: mode === 'deferred_fallback' ? (errorMessage || '访问被拒绝') : '',
    }
    this.emit()

    if (!this.hasSubscribers()) return
    if (mode === 'fallback_only') {
      this.startFallbackPolling(true)
    } else if (mode === 'deferred_fallback') {
      // Arm periodic recovery polling without firing an immediate retry loop.
      this.startFallbackPolling(false)
    } else {
      this.connect()
    }
  }

  async refresh(topics?: KindleRealtimeTopic[]): Promise<void> {
    if (typeof window === 'undefined' || this.state.authError || !getCsrfToken()) return
    const targetTopics = topics && topics.length > 0 ? topics : this.activeTopics()
    if (targetTopics.length === 0) return

    this.manualRefreshAbort?.abort()
    const controller = new AbortController()
    this.manualRefreshAbort = controller
    const sGen = this.sessionGen
    const cGen = this.connectionGen

    try {
      const envelope = await api.kindleSnapshot(targetTopics, {
        refresh: true,
        signal: controller.signal,
      })
      if (controller.signal.aborted || sGen !== this.sessionGen || cGen !== this.connectionGen) return
      this.applyEnvelope(envelope, 'http', sGen, cGen)
      this.setState(prev => (prev.error ? { ...prev, error: '' } : prev))
    } catch (err) {
      if (controller.signal.aborted || sGen !== this.sessionGen) return
      if (err instanceof Error && err.name === 'AbortError') return
      if (isAuthHttpError(err)) {
        if (err.status === 403 && this.wsDisabled) {
          // Already confirmed valid session in HTTP-only fallback mode; surface error without re-triggering session loop.
          this.setState(prev => ({ ...prev, error: err.message || '访问被拒绝' }))
          return
        }
        this.handleAuthFailure(err.status === 403 ? 'forbidden' : 'unauthorized', 'http', err.message)
        return
      }
      const message = err instanceof Error ? err.message : '读取 Kindle 状态失败'
      this.setState(prev => ({ ...prev, error: message }))
    } finally {
      if (this.manualRefreshAbort === controller) {
        this.manualRefreshAbort = null
      }
    }
  }

  private handleSessionChange(token: string | null) {
    this.sessionGen += 1
    this.connectionGen += 1
    this.wsDisabled = false
    this.teardownConnection(false)
    this.reconnectAttempt = 0
    this.state = initialState()
    this.emit()

    if (token && this.hasSubscribers()) {
      this.connect()
    }
  }

  private handleAuthFailure(kind: KindleAuthErrorKind, source: KindleAuthErrorSource, message?: string) {
    const resolvedMessage = message || '登录会话已失效，请重新登录'
    this.sessionGen += 1
    this.connectionGen += 1
    this.teardownConnection(false)
    this.reconnectAttempt = 0
    this.state = {
      ...initialState(),
      authError: true,
      error: resolvedMessage,
    }
    this.emit()
    const event: KindleAuthErrorEvent = { kind, source, message: resolvedMessage }
    this.authErrorListeners.forEach(listener => {
      try {
        listener(event)
      } catch {
        // Ignore listener errors
      }
    })
  }

  private bindVisibility() {
    if (this.visibilityBound || typeof document === 'undefined') return
    this.visibilityBound = true
    document.addEventListener('visibilitychange', this.handleVisibilityChange)
  }

  private handleVisibilityChange = () => {
    if (document.visibilityState !== 'visible') return
    if (!this.hasSubscribers() || this.state.authError || !getCsrfToken()) return

    if (this.wsDisabled) {
      void this.fetchFallbackSnapshot()
      return
    }

    if (this.socket && this.socket.readyState === WebSocket.OPEN) {
      this.sendPing(this.socket)
      this.armPongDeadline(this.sessionGen, this.connectionGen, this.socket)
      return
    }
    this.reconnectAttempt = 0
    this.clearReconnectTimer()
    this.connect()
    void this.fetchFallbackSnapshot()
  }

  private armPongDeadline(sGen: number, cGen: number, ws: WebSocket) {
    this.clearPongDeadline()
    if (typeof window === 'undefined') return
    this.pongDeadlineTimer = window.setTimeout(() => {
      this.pongDeadlineTimer = null
      if (sGen !== this.sessionGen || cGen !== this.connectionGen || this.socket !== ws) return
      // Half-open socket did not reply with pong within deadline: tear down and recover immediately.
      this.connectionGen += 1
      this.teardownConnection(true)
      if (!this.hasSubscribers() || this.state.authError || !getCsrfToken()) return
      this.reconnectAttempt = 0
      this.connect()
      this.startFallbackPolling()
    }, PONG_DEADLINE_MS)
  }

  private clearPongDeadline() {
    if (this.pongDeadlineTimer !== null) {
      window.clearTimeout(this.pongDeadlineTimer)
      this.pongDeadlineTimer = null
    }
  }

  private scheduleDisconnectGrace() {
    this.clearGraceTimer()
    if (typeof window === 'undefined') return
    this.graceTimer = window.setTimeout(() => {
      this.graceTimer = null
      if (!this.hasSubscribers()) {
        this.connectionGen += 1
        this.teardownConnection(true)
      }
    }, DISCONNECT_GRACE_MS)
  }

  private clearGraceTimer() {
    if (this.graceTimer !== null) {
      window.clearTimeout(this.graceTimer)
      this.graceTimer = null
    }
  }

  private clearReconnectTimer() {
    if (this.reconnectTimer !== null) {
      window.clearTimeout(this.reconnectTimer)
      this.reconnectTimer = null
    }
  }

  private clearPingTimer() {
    if (this.pingTimer !== null) {
      window.clearInterval(this.pingTimer)
      this.pingTimer = null
    }
  }

  private abortPendingHttp() {
    if (this.fallbackAbort) {
      this.fallbackAbort.abort()
      this.fallbackAbort = null
    }
    if (this.manualRefreshAbort) {
      this.manualRefreshAbort.abort()
      this.manualRefreshAbort = null
    }
  }

  private stopFallbackPolling() {
    if (this.fallbackTimer !== null) {
      window.clearInterval(this.fallbackTimer)
      this.fallbackTimer = null
    }
    if (this.fallbackAbort) {
      this.fallbackAbort.abort()
      this.fallbackAbort = null
    }
  }

  private startFallbackPolling(immediate = true) {
    if (typeof window === 'undefined' || this.fallbackTimer !== null) return
    if (!this.hasSubscribers() || this.state.authError || !getCsrfToken()) return
    if (immediate) void this.fetchFallbackSnapshot()
    this.fallbackTimer = window.setInterval(() => {
      void this.fetchFallbackSnapshot()
    }, FALLBACK_POLL_MS)
  }

  private async fetchFallbackSnapshot() {
    if (!this.hasSubscribers() || this.state.authError || !getCsrfToken()) return
    if (!this.wsDisabled && this.socket && this.socket.readyState === WebSocket.OPEN && this.state.connected) return

    const topics = this.activeTopics()
    if (topics.length === 0) return

    this.fallbackAbort?.abort()
    const controller = new AbortController()
    this.fallbackAbort = controller
    const sGen = this.sessionGen
    const cGen = this.connectionGen

    try {
      const envelope = await api.kindleSnapshot(topics, { signal: controller.signal })
      if (controller.signal.aborted || sGen !== this.sessionGen || cGen !== this.connectionGen) return
      this.applyEnvelope(envelope, 'http', sGen, cGen)
      this.setState(prev => (prev.error ? { ...prev, error: '' } : prev))
    } catch (err) {
      if (controller.signal.aborted || sGen !== this.sessionGen) return
      if (err instanceof Error && err.name === 'AbortError') return
      if (isAuthHttpError(err)) {
        if (err.status === 403 && this.wsDisabled) {
          // Already confirmed valid session in HTTP-only fallback mode; surface error without re-triggering session loop.
          this.setState(prev => ({ ...prev, error: err.message || '访问被拒绝' }))
          return
        }
        this.handleAuthFailure(err.status === 403 ? 'forbidden' : 'unauthorized', 'http', err.message)
        return
      }
      const message = err instanceof Error ? err.message : '读取 Kindle 状态失败'
      this.setState(prev => ({ ...prev, error: message }))
    } finally {
      if (this.fallbackAbort === controller) {
        this.fallbackAbort = null
      }
    }
  }

  private detachSocket(existing: WebSocket | null, closeIfActive: boolean) {
    if (!existing) return
    try {
      existing.onopen = null
      existing.onmessage = null
      existing.onerror = null
      existing.onclose = null
      if (closeIfActive && (existing.readyState === WebSocket.OPEN || existing.readyState === WebSocket.CONNECTING)) {
        existing.close(1000, 'client_disconnect')
      }
    } catch {
      // Ignore close errors
    }
  }

  private teardownConnection(markDisconnectedState: boolean) {
    this.clearGraceTimer()
    this.clearReconnectTimer()
    this.clearPingTimer()
    this.clearPongDeadline()
    this.stopFallbackPolling()
    this.abortPendingHttp()
    this.lastSentTopicsKey = ''
    this.subscribedOnWire.clear()
    const existing = this.socket
    this.socket = null
    this.detachSocket(existing, true)
    if (markDisconnectedState && this.state.connected) {
      this.setState(prev => (prev.connected ? { ...prev, connected: false } : prev))
    }
  }

  private connect() {
    if (typeof window === 'undefined' || this.wsDisabled) return
    const csrf = getCsrfToken()
    if (!csrf || this.state.authError || !this.hasSubscribers()) return
    if (this.socket && (this.socket.readyState === WebSocket.OPEN || this.socket.readyState === WebSocket.CONNECTING)) {
      return
    }

    // Reset all connection-scoped state before replacing any CLOSING/CLOSED socket so the new
    // WebSocket always sends its initial subscribe handshake and never inherits stale state.
    this.clearReconnectTimer()
    this.clearPingTimer()
    this.clearPongDeadline()
    this.abortPendingHttp()
    this.lastSentTopicsKey = ''
    this.subscribedOnWire.clear()
    if (this.socket) {
      this.detachSocket(this.socket, false)
      this.socket = null
    }
    if (this.state.connected) {
      this.setState(prev => (prev.connected ? { ...prev, connected: false } : prev))
    }

    this.connectionGen += 1
    const sGen = this.sessionGen
    const cGen = this.connectionGen

    let ws: WebSocket
    try {
      ws = new WebSocket(api.kindleStreamUrl())
    } catch {
      this.scheduleReconnect(sGen, cGen)
      this.startFallbackPolling()
      return
    }
    this.socket = ws

    ws.onopen = () => {
      if (sGen !== this.sessionGen || cGen !== this.connectionGen || this.socket !== ws) {
        try { ws.close(1000) } catch { /* ignore */ }
        return
      }
      const topics = this.activeTopics()
      if (topics.length === 0) {
        try { ws.close(1000) } catch { /* ignore */ }
        return
      }
      this.sendSubscribe(ws, topics)
      this.clearPingTimer()
      this.pingTimer = window.setInterval(() => {
        if (
          sGen === this.sessionGen &&
          cGen === this.connectionGen &&
          this.socket === ws &&
          ws.readyState === WebSocket.OPEN
        ) {
          this.sendPing(ws)
        }
      }, CLIENT_PING_MS)
    }

    ws.onmessage = event => {
      if (sGen !== this.sessionGen || cGen !== this.connectionGen || this.socket !== ws) return
      if (typeof event.data !== 'string') return
      let envelope: KindleRealtimeEnvelope
      try {
        envelope = JSON.parse(event.data) as KindleRealtimeEnvelope
      } catch {
        return
      }
      if (envelope.type === 'pong') {
        this.clearPongDeadline()
        return
      }
      if (envelope.type === 'error') {
        if (envelope.message) {
          this.setState(prev => ({ ...prev, error: envelope.message ?? prev.error }))
        }
        return
      }
      if (envelope.type === 'snapshot' || envelope.type === 'update') {
        this.reconnectAttempt = 0
        this.stopFallbackPolling()
        if (envelope.type === 'snapshot' && this.manualRefreshAbort) {
          this.manualRefreshAbort.abort()
          this.manualRefreshAbort = null
        }
        this.applyEnvelope(envelope, 'ws', sGen, cGen)
      }
    }

    ws.onerror = () => {
      // Browser always fires onclose after onerror; handle recovery in onclose
    }

    ws.onclose = event => {
      if (sGen !== this.sessionGen || cGen !== this.connectionGen || this.socket !== ws) return
      this.socket = null
      this.lastSentTopicsKey = ''
      this.subscribedOnWire.clear()
      this.clearPingTimer()
      this.clearPongDeadline()

      if (event.code === CLOSE_UNAUTHORIZED || event.code === CLOSE_FORBIDDEN) {
        this.handleAuthFailure(
          event.code === CLOSE_FORBIDDEN ? 'forbidden' : 'unauthorized',
          'ws',
          event.reason || '登录会话已失效，请重新登录',
        )
        return
      }

      this.setState(prev => (prev.connected ? { ...prev, connected: false } : prev))
      if (!this.hasSubscribers()) return
      this.startFallbackPolling()
      this.scheduleReconnect(sGen, cGen)
    }
  }

  private scheduleReconnect(sGen: number, cGen: number) {
    if (typeof window === 'undefined' || this.reconnectTimer !== null || this.wsDisabled) return
    if (sGen !== this.sessionGen || cGen !== this.connectionGen || this.state.authError || !this.hasSubscribers()) {
      return
    }
    const baseDelay = RECONNECT_BACKOFF_MS[Math.min(this.reconnectAttempt, RECONNECT_BACKOFF_MS.length - 1)]
    this.reconnectAttempt += 1
    const jitter = baseDelay * (0.8 + Math.random() * 0.4)
    this.reconnectTimer = window.setTimeout(() => {
      this.reconnectTimer = null
      if (sGen !== this.sessionGen || cGen !== this.connectionGen || this.state.authError || !this.hasSubscribers()) {
        return
      }
      this.connect()
    }, Math.round(jitter))
  }

  private sendSubscribe(ws: WebSocket, topics: KindleRealtimeTopic[]) {
    const csrf = getCsrfToken()
    if (!csrf || ws.readyState !== WebSocket.OPEN) return
    const key = topics.join(',')
    if (key === this.lastSentTopicsKey) return
    this.lastSentTopicsKey = key
    this.subscribedOnWire = new Set(topics)
    try {
      ws.send(JSON.stringify({ type: 'subscribe', csrf, topics }))
    } catch {
      this.lastSentTopicsKey = ''
      this.subscribedOnWire.clear()
    }
  }

  private sendPing(ws: WebSocket) {
    if (ws.readyState !== WebSocket.OPEN) return
    try {
      ws.send(JSON.stringify({ type: 'ping' }))
    } catch {
      // Will reconnect on close
    }
  }

  private applyEnvelope(
    envelope: KindleRealtimeEnvelope,
    source: 'ws' | 'http',
    reqSessionGen: number,
    reqConnectionGen: number,
  ) {
    if (reqSessionGen !== this.sessionGen || this.state.authError) return
    if (source === 'http' && reqConnectionGen !== this.connectionGen) return
    const data = envelope.data
    const topicErrors = envelope.topic_errors
    if (!data && !topicErrors) return

    // During the 1.5s disconnect grace period, retain updates for the open wire subscription so
    // returning within grace never misses state transitions; once actively subscribed, strictly
    // filter both snapshot and update frames to active topics so unsubscribed topics never leak back.
    const active = this.activeTopics()
    const allowedSet = this.graceTimer !== null && active.length === 0
      ? this.subscribedOnWire
      : new Set(active)

    this.setState(prev => {
      if (prev.authError) return prev
      const sameEpoch = prev.epoch === envelope.epoch
      // An HTTP response from an older server instance must never revert a live WebSocket epoch.
      if (source === 'http' && !sameEpoch && prev.connected && prev.epoch !== null) {
        return prev
      }

      const nextLoaded = sameEpoch ? { ...prev.loaded } : emptyLoaded()
      const nextTopicRevs = sameEpoch ? { ...prev.topicRevisions } : emptyTopicRevisions()
      const nextTopicErrors = sameEpoch ? { ...prev.topicErrors } : emptyTopicErrors()

      let autoStatus = sameEpoch ? prev.autoStatus : null
      let draft = sameEpoch ? prev.draft : null
      let devices = sameEpoch ? prev.devices : []
      let conflicts = sameEpoch ? prev.conflicts : []
      let appliedAny = !sameEpoch

      const canApplyTopic = (topic: KindleRealtimeTopic): number | null => {
        if (source === 'ws' && !allowedSet.has(topic)) {
          return null
        }
        const incomingRev = envelope.topic_revisions?.[topic] ?? envelope.revision
        if (!sameEpoch || !nextLoaded[topic] || incomingRev >= nextTopicRevs[topic]) {
          return incomingRev
        }
        return null
      }

      if (data?.auto !== undefined) {
        const rev = canApplyTopic('auto')
        if (rev !== null) {
          autoStatus = data.auto
          nextLoaded.auto = true
          nextTopicRevs.auto = rev
          nextTopicErrors.auto = ''
          appliedAny = true
        }
      }
      if (data?.draft !== undefined) {
        const rev = canApplyTopic('draft')
        if (rev !== null) {
          draft = data.draft
          nextLoaded.draft = true
          nextTopicRevs.draft = rev
          nextTopicErrors.draft = ''
          appliedAny = true
        }
      }
      if (data?.devices !== undefined) {
        const rev = canApplyTopic('devices')
        if (rev !== null) {
          devices = data.devices
          nextLoaded.devices = true
          nextTopicRevs.devices = rev
          nextTopicErrors.devices = ''
          appliedAny = true
        }
      }
      if (data?.conflicts !== undefined) {
        const rev = canApplyTopic('conflicts')
        if (rev !== null) {
          conflicts = data.conflicts
          nextLoaded.conflicts = true
          nextTopicRevs.conflicts = rev
          nextTopicErrors.conflicts = ''
          appliedAny = true
        }
      }

      if (topicErrors) {
        for (const topic of ALL_TOPICS) {
          const msg = topicErrors[topic]
          if (!msg || (source === 'ws' && !allowedSet.has(topic))) continue
          const incomingRev = envelope.topic_revisions?.[topic] ?? envelope.revision
          if (!sameEpoch || incomingRev >= nextTopicRevs[topic]) {
            nextTopicErrors[topic] = msg
            nextTopicRevs[topic] = incomingRev
            appliedAny = true
          }
        }
      }

      if (!appliedAny && (source !== 'ws' || prev.connected)) {
        return prev
      }

      return {
        ...prev,
        autoStatus,
        draft,
        devices,
        conflicts,
        loaded: nextLoaded,
        topicRevisions: nextTopicRevs,
        topicErrors: nextTopicErrors,
        connected: source === 'ws' ? true : prev.connected,
        epoch: envelope.epoch,
        revision: sameEpoch ? Math.max(prev.revision, envelope.revision) : envelope.revision,
        error: source === 'ws' ? '' : prev.error,
      }
    })
  }
}

export const kindleRealtimeStore = new KindleRealtimeStore()

const AUTO_ONLY_TOPICS: KindleRealtimeTopic[] = ['auto']

export function useKindleAutoStatus(enabled = true): KindleAutoPublishStatus | null {
  useEffect(() => {
    if (!enabled) return
    return kindleRealtimeStore.retainTopics(AUTO_ONLY_TOPICS)
  }, [enabled])

  const state = useSyncExternalStore(
    kindleRealtimeStore.subscribeListener,
    kindleRealtimeStore.getSnapshot,
    kindleRealtimeStore.getSnapshot,
  )
  return enabled ? state.autoStatus : null
}

export function useKindleRealtime(topics: KindleRealtimeTopic[] = ALL_TOPICS) {
  const topicsKey = topics.join(',')

  useEffect(() => {
    const parsed = topicsKey.split(',').filter(Boolean) as KindleRealtimeTopic[]
    return kindleRealtimeStore.retainTopics(parsed)
  }, [topicsKey])

  const state = useSyncExternalStore(
    kindleRealtimeStore.subscribeListener,
    kindleRealtimeStore.getSnapshot,
    kindleRealtimeStore.getSnapshot,
  )

  const refresh = useCallback(
    (targetTopics?: KindleRealtimeTopic[]) => kindleRealtimeStore.refresh(targetTopics),
    [],
  )

  return {
    ...state,
    refresh,
  }
}
