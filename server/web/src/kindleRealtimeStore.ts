import { useCallback, useEffect, useSyncExternalStore } from 'react'
import {
  api,
  getCsrfToken,
  onCsrfTokenChange,
  type KindleAutoPublishStatus,
  type KindleDevice,
  type KindleDraftResponse,
  type KindleProgressConflict,
  type KindleRealtimeEnvelope,
  type KindleRealtimeTopic,
} from './api'

export type KindleRealtimeState = {
  autoStatus: KindleAutoPublishStatus | null
  draft: KindleDraftResponse | null
  devices: KindleDevice[]
  conflicts: KindleProgressConflict[]
  loaded: Record<KindleRealtimeTopic, boolean>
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

const CLOSE_UNAUTHORIZED = 4401
const CLOSE_FORBIDDEN = 4403

function initialState(): KindleRealtimeState {
  return {
    autoStatus: null,
    draft: null,
    devices: [],
    conflicts: [],
    loaded: {
      auto: false,
      draft: false,
      devices: false,
      conflicts: false,
    },
    connected: false,
    authError: false,
    epoch: null,
    revision: 0,
    error: '',
  }
}

class KindleRealtimeStore {
  private state: KindleRealtimeState = initialState()
  private listeners = new Set<() => void>()
  private topicRefs: Record<KindleRealtimeTopic, number> = {
    auto: 0,
    draft: 0,
    devices: 0,
    conflicts: 0,
  }
  private socket: WebSocket | null = null
  private lastSentTopicsKey = ''
  private generation = 0
  private reconnectAttempt = 0
  private reconnectTimer: number | null = null
  private fallbackTimer: number | null = null
  private graceTimer: number | null = null
  private pingTimer: number | null = null
  private fallbackAbort: AbortController | null = null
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

    this.clearGraceTimer()
    const prevKey = this.activeTopics().join(',')
    for (const topic of unique) {
      this.topicRefs[topic] += 1
    }
    const nextTopics = this.activeTopics()
    const nextKey = nextTopics.join(',')

    this.bindVisibility()

    if (!this.state.authError && getCsrfToken()) {
      if (this.socket && this.socket.readyState === WebSocket.OPEN) {
        if (nextKey !== prevKey) {
          this.sendSubscribe(this.socket, nextTopics)
        }
      } else if (!this.socket || this.socket.readyState === WebSocket.CLOSED) {
        this.connect()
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

  async refresh(topics?: KindleRealtimeTopic[]): Promise<void> {
    if (typeof window === 'undefined' || this.state.authError || !getCsrfToken()) return
    const targetTopics = topics && topics.length > 0 ? topics : this.activeTopics()
    if (targetTopics.length === 0) return

    const gen = this.generation
    try {
      const envelope = await api.kindleSnapshot(targetTopics, { refresh: true })
      if (gen !== this.generation) return
      this.applyEnvelope(envelope, targetTopics, 'http')
      this.setState(prev => (prev.error ? { ...prev, error: '' } : prev))
    } catch (err) {
      if (gen !== this.generation) return
      if (err instanceof Error && err.name === 'AbortError') return
      const message = err instanceof Error ? err.message : '读取 Kindle 状态失败'
      this.setState(prev => ({ ...prev, error: message }))
    }
  }

  private handleSessionChange(token: string | null) {
    this.generation += 1
    this.teardownConnection()
    this.reconnectAttempt = 0
    this.state = initialState()
    this.emit()

    if (token && this.hasSubscribers()) {
      this.connect()
    }
  }

  private bindVisibility() {
    if (this.visibilityBound || typeof document === 'undefined') return
    this.visibilityBound = true
    document.addEventListener('visibilitychange', this.handleVisibilityChange)
  }

  private handleVisibilityChange = () => {
    if (document.visibilityState !== 'visible') return
    if (!this.hasSubscribers() || this.state.authError || !getCsrfToken()) return

    if (this.socket && this.socket.readyState === WebSocket.OPEN) {
      this.sendPing(this.socket)
      return
    }
    this.reconnectAttempt = 0
    this.clearReconnectTimer()
    this.connect()
    void this.fetchFallbackSnapshot()
  }

  private scheduleDisconnectGrace() {
    this.clearGraceTimer()
    if (typeof window === 'undefined') return
    this.graceTimer = window.setTimeout(() => {
      this.graceTimer = null
      if (!this.hasSubscribers()) {
        this.generation += 1
        this.teardownConnection()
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

  private startFallbackPolling() {
    if (typeof window === 'undefined' || this.fallbackTimer !== null) return
    if (!this.hasSubscribers() || this.state.authError || !getCsrfToken()) return
    void this.fetchFallbackSnapshot()
    this.fallbackTimer = window.setInterval(() => {
      void this.fetchFallbackSnapshot()
    }, FALLBACK_POLL_MS)
  }

  private async fetchFallbackSnapshot() {
    if (!this.hasSubscribers() || this.state.authError || !getCsrfToken()) return
    if (this.socket && this.socket.readyState === WebSocket.OPEN && this.state.connected) return

    const topics = this.activeTopics()
    if (topics.length === 0) return

    this.fallbackAbort?.abort()
    const controller = new AbortController()
    this.fallbackAbort = controller
    const gen = this.generation

    try {
      const envelope = await api.kindleSnapshot(topics, { signal: controller.signal })
      if (gen !== this.generation || controller.signal.aborted) return
      this.applyEnvelope(envelope, topics, 'http')
    } catch {
      // Silent fallback error; WebSocket reconnect loop handles recovery
    }
  }

  private teardownConnection() {
    this.clearGraceTimer()
    this.clearReconnectTimer()
    this.clearPingTimer()
    this.stopFallbackPolling()
    this.lastSentTopicsKey = ''
    const existing = this.socket
    this.socket = null
    if (existing) {
      try {
        existing.onopen = null
        existing.onmessage = null
        existing.onerror = null
        existing.onclose = null
        if (existing.readyState === WebSocket.OPEN || existing.readyState === WebSocket.CONNECTING) {
          existing.close(1000, 'client_disconnect')
        }
      } catch {
        // Ignore close errors
      }
    }
  }

  private connect() {
    if (typeof window === 'undefined') return
    const csrf = getCsrfToken()
    if (!csrf || this.state.authError || !this.hasSubscribers()) return
    if (this.socket && (this.socket.readyState === WebSocket.OPEN || this.socket.readyState === WebSocket.CONNECTING)) {
      return
    }

    this.clearReconnectTimer()
    const gen = this.generation
    let ws: WebSocket
    try {
      ws = new WebSocket(api.kindleStreamUrl())
    } catch {
      this.scheduleReconnect(gen)
      this.startFallbackPolling()
      return
    }
    this.socket = ws

    ws.onopen = () => {
      if (gen !== this.generation || this.socket !== ws) {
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
        if (gen === this.generation && this.socket === ws && ws.readyState === WebSocket.OPEN) {
          this.sendPing(ws)
        }
      }, CLIENT_PING_MS)
    }

    ws.onmessage = event => {
      if (gen !== this.generation || this.socket !== ws) return
      if (typeof event.data !== 'string') return
      let envelope: KindleRealtimeEnvelope
      try {
        envelope = JSON.parse(event.data) as KindleRealtimeEnvelope
      } catch {
        return
      }
      if (envelope.type === 'pong') return
      if (envelope.type === 'error') {
        if (envelope.message) {
          this.setState(prev => ({ ...prev, error: envelope.message ?? prev.error }))
        }
        return
      }
      if (envelope.type === 'snapshot' || envelope.type === 'update') {
        this.reconnectAttempt = 0
        this.stopFallbackPolling()
        this.applyEnvelope(envelope, this.activeTopics(), 'ws')
      }
    }

    ws.onerror = () => {
      // Browser always fires onclose after onerror; handle recovery in onclose
    }

    ws.onclose = event => {
      if (gen !== this.generation || this.socket !== ws) return
      this.socket = null
      this.lastSentTopicsKey = ''
      this.clearPingTimer()

      if (event.code === CLOSE_UNAUTHORIZED || event.code === CLOSE_FORBIDDEN) {
        this.stopFallbackPolling()
        this.clearReconnectTimer()
        this.setState(prev => ({ ...prev, connected: false, authError: true }))
        return
      }

      this.setState(prev => (prev.connected ? { ...prev, connected: false } : prev))
      if (!this.hasSubscribers()) return
      this.startFallbackPolling()
      this.scheduleReconnect(gen)
    }
  }

  private scheduleReconnect(gen: number) {
    if (typeof window === 'undefined' || this.reconnectTimer !== null) return
    if (gen !== this.generation || this.state.authError || !this.hasSubscribers()) return
    const baseDelay = RECONNECT_BACKOFF_MS[Math.min(this.reconnectAttempt, RECONNECT_BACKOFF_MS.length - 1)]
    this.reconnectAttempt += 1
    const jitter = baseDelay * (0.8 + Math.random() * 0.4)
    this.reconnectTimer = window.setTimeout(() => {
      this.reconnectTimer = null
      if (gen !== this.generation || this.state.authError || !this.hasSubscribers()) return
      this.connect()
    }, Math.round(jitter))
  }

  private sendSubscribe(ws: WebSocket, topics: KindleRealtimeTopic[]) {
    const csrf = getCsrfToken()
    if (!csrf || ws.readyState !== WebSocket.OPEN) return
    const key = topics.join(',')
    if (key === this.lastSentTopicsKey) return
    this.lastSentTopicsKey = key
    try {
      ws.send(JSON.stringify({ type: 'subscribe', csrf, topics }))
    } catch {
      this.lastSentTopicsKey = ''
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
    requestedTopics: KindleRealtimeTopic[],
    source: 'ws' | 'http',
  ) {
    const data = envelope.data
    if (!data) return

    this.setState(prev => {
      const sameEpoch = prev.epoch === envelope.epoch
      const missingRequested = requestedTopics.some(topic => !prev.loaded[topic])
      if (source === 'http' && sameEpoch && envelope.revision < prev.revision && !missingRequested) {
        return prev
      }
      if (source === 'ws' && envelope.type === 'update' && sameEpoch && envelope.revision < prev.revision) {
        return prev
      }

      const nextLoaded = sameEpoch
        ? { ...prev.loaded }
        : { auto: false, draft: false, devices: false, conflicts: false }

      let autoStatus = prev.autoStatus
      let draft = prev.draft
      let devices = prev.devices
      let conflicts = prev.conflicts

      if (data.auto !== undefined) {
        autoStatus = data.auto
        nextLoaded.auto = true
      }
      if (data.draft !== undefined) {
        draft = data.draft
        nextLoaded.draft = true
      }
      if (data.devices !== undefined) {
        devices = data.devices
        nextLoaded.devices = true
      }
      if (data.conflicts !== undefined) {
        conflicts = data.conflicts
        nextLoaded.conflicts = true
      }

      return {
        ...prev,
        autoStatus,
        draft,
        devices,
        conflicts,
        loaded: nextLoaded,
        connected: source === 'ws' ? true : prev.connected,
        authError: false,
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
