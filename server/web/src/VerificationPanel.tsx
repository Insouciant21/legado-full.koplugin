import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import {
  api,
  ApiRequestError,
  type SourceVerificationInteraction,
  type SourceVerificationSession,
} from './api'
import { Icon } from './icons'
import {
  M3Alert,
  M3Button,
  M3Dialog,
  M3IconButton,
  M3Spinner,
  M3Tabs,
  M3Tag,
  M3TextField,
} from './ui/m3'

export const ACTIVE_VERIFICATION_STATES = ['queued', 'loading', 'interactive', 'evaluating'] as const

export const isActiveVerification = (session: SourceVerificationSession) =>
  (ACTIVE_VERIFICATION_STATES as readonly string[]).includes(session.state)

export const isManualVerification = (session: SourceVerificationSession) => session.mode === 'manual'

export const filterManualVerifications = (sessions: SourceVerificationSession[]) =>
  sessions.filter(isManualVerification)

const REMOTE_KEYS = new Set([
  'Enter', 'Tab', 'Backspace', 'Delete', 'Escape',
  'ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight',
  'Home', 'End', 'PageUp', 'PageDown',
])

const VIEWPORT_ZOOM_LEVELS = [1, 1.25, 1.5, 1.75, 2] as const
const MAX_REMOTE_VIEWPORT_EDGE = 1600

const formatVerificationLocation = (value: string | undefined, inlineLabel: string) => {
  if (!value) return inlineLabel
  if (value.startsWith('data:')) return inlineLabel
  try {
    const url = new URL(value)
    if (url.protocol !== 'http:' && url.protocol !== 'https:') return inlineLabel
    const path = url.pathname === '/' ? '' : url.pathname
    return `${url.host}${path}`
  } catch {
    return inlineLabel
  }
}

export function screenshotClickToPixel(
  clickX: number,
  clickY: number,
  rect: { left: number; top: number; width: number; height: number },
  natural: { width: number; height: number },
): { x: number; y: number } | null {
  if (rect.width <= 0 || rect.height <= 0 || natural.width <= 0 || natural.height <= 0) return null
  const x = (clickX - rect.left) * (natural.width / rect.width)
  const y = (clickY - rect.top) * (natural.height / rect.height)
  return { x: Math.round(x * 100) / 100, y: Math.round(y * 100) / 100 }
}

type ScreenshotState = {
  sessionId: string
  url: string
  loading: boolean
  error: string
}

type FramePoint = { x: number; y: number; width: number; height: number; scale: number }

function pointOnFrame(image: HTMLImageElement | null, clientX: number, clientY: number): FramePoint | null {
  if (!image?.naturalWidth || !image.naturalHeight) return null
  const { naturalWidth: width, naturalHeight: height } = image
  const rect = image.getBoundingClientRect()
  const scale = Math.min(rect.width / width, rect.height / height)
  const painted = {
    left: rect.left + (rect.width - width * scale) / 2,
    top: rect.top + (rect.height - height * scale) / 2,
    width: width * scale,
    height: height * scale,
  }
  const point = screenshotClickToPixel(clientX, clientY, painted, { width, height })
  if (!point || point.x < 0 || point.y < 0 || point.x >= width || point.y >= height) return null
  return { ...point, width, height, scale }
}

type RemoteScroll = Extract<SourceVerificationInteraction, { action: 'scroll' }>
type QueuedScroll = {
  command: RemoteScroll
  send: (interaction: SourceVerificationInteraction) => Promise<void>
}
type TouchDrag = { id: number; origin: FramePoint; x: number; y: number; moved: boolean }

type ResultSummary = { status: number; bytes: number } | { error: string } | null
type StreamStatus = 'fallback' | 'connecting' | 'live'

type StreamMessage = {
  type: 'ready' | 'state' | 'error' | 'closed'
  state?: string
  url?: string
  title?: string
  error?: string | null
}

export function VerificationPanel() {
  const { t } = useTranslation()
  const [sessions, setSessions] = useState<SourceVerificationSession[]>([])
  const [open, setOpen] = useState(false)
  const [selectedId, setSelectedId] = useState<string | null>(null)
  const [shot, setShot] = useState<ScreenshotState | null>(null)
  const [shotSeq, setShotSeq] = useState(0)
  const [busy, setBusy] = useState(false)
  const [actionError, setActionError] = useState('')
  const [textInput, setTextInput] = useState('')
  const [keyInput, setKeyInput] = useState('Enter')
  const [captchaInput, setCaptchaInput] = useState('')
  const [zoom, setZoom] = useState(1)
  const [streamStatus, setStreamStatus] = useState<StreamStatus>('fallback')
  const [streamAttempt, setStreamAttempt] = useState(0)
  const [results, setResults] = useState<Record<string, ResultSummary>>({})
  const [previewSize, setPreviewSize] = useState({ width: 0, height: 0 })
  const shotUrlRef = useRef<string | null>(null)
  const sawPendingRef = useRef(false)
  const browserViewRef = useRef<HTMLDivElement | null>(null)
  const frameRef = useRef<HTMLImageElement | null>(null)
  const interactionQueueRef = useRef<Promise<void>>(Promise.resolve())
  const interactionPendingRef = useRef(0)
  const directTypeBufferRef = useRef('')
  const directTypeTimerRef = useRef<number | null>(null)
  const pendingScrollRef = useRef<QueuedScroll | null>(null)
  const scrollTimerRef = useRef<number | null>(null)
  const touchDragRef = useRef<TouchDrag | null>(null)
  const suppressDragClickRef = useRef(false)
  const streamRef = useRef<WebSocket | null>(null)

  const manualSessions = useMemo(() => filterManualVerifications(sessions), [sessions])
  const activeSessions = useMemo(() => manualSessions.filter(isActiveVerification), [manualSessions])
  const selected = useMemo(
    () =>
      manualSessions.find(session => session.id === selectedId && isActiveVerification(session))
      ?? activeSessions[0]
      ?? manualSessions.find(session => session.id === selectedId)
      ?? manualSessions[0]
      ?? null,
    [manualSessions, selectedId, activeSessions],
  )
  const interactive = selected?.state === 'interactive'
  const interactivePage = interactive && selected.kind === 'page'
  const sessionId = selected?.id
  const sourceId = selected?.sourceId

  const revokeShotUrl = useCallback(() => {
    if (shotUrlRef.current) {
      URL.revokeObjectURL(shotUrlRef.current)
      shotUrlRef.current = null
    }
  }, [])

  useEffect(() => revokeShotUrl, [revokeShotUrl])
  useEffect(() => { setZoom(1) }, [selected?.id])

  useEffect(() => () => {
    directTypeBufferRef.current = ''
    pendingScrollRef.current = null
    touchDragRef.current = null
    suppressDragClickRef.current = false
    if (directTypeTimerRef.current !== null) {
      window.clearTimeout(directTypeTimerRef.current)
      directTypeTimerRef.current = null
    }
    if (scrollTimerRef.current !== null) {
      window.clearTimeout(scrollTimerRef.current)
      scrollTimerRef.current = null
    }
  }, [open, selected?.id, selected?.state])

  useEffect(() => {
    setStreamStatus('fallback')
    if (!open || !selected || selected.state !== 'interactive') return

    let stopped = false
    let retryTimer: number | null = null
    const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
    const socket = new WebSocket(`${protocol}//${window.location.host}${api.verificationStreamUrl(selected.sourceId, selected.id)}`)
    socket.binaryType = 'arraybuffer'
    streamRef.current = socket
    setStreamStatus('connecting')

    const updateFromMessage = (message: StreamMessage) => {
      if (stopped) return
      if (message.type === 'ready') setStreamStatus('live')
      if (message.type === 'error' && message.error) {
        setActionError(message.error)
        return
      }
      if (message.type === 'closed') setStreamStatus('fallback')
      setSessions(prev => prev.map(item => item.id !== selected.id ? item : {
        ...item,
        state: message.state ?? item.state,
        url: message.url ?? item.url,
        title: message.title ?? item.title,
        error: message.error ?? item.error,
      }))
    }

    socket.onmessage = event => {
      if (stopped) return
      if (typeof event.data === 'string') {
        const message = (() => { try { return JSON.parse(event.data) as StreamMessage } catch { return null } })()
        if (message) updateFromMessage(message)
        return
      }
      const blob = new Blob([event.data], { type: 'image/jpeg' })
      const url = URL.createObjectURL(blob)
      setStreamStatus('live')
      revokeShotUrl()
      shotUrlRef.current = url
      setShot({ sessionId: selected.id, url, loading: false, error: '' })
    }
    socket.onopen = () => { if (!stopped) setActionError('') }
    socket.onerror = () => { if (!stopped) socket.close() }
    socket.onclose = () => {
      if (stopped) return
      setStreamStatus('fallback')
      retryTimer = window.setTimeout(() => setStreamAttempt(value => value + 1), 1800)
    }

    return () => {
      stopped = true
      if (retryTimer !== null) window.clearTimeout(retryTimer)
      if (streamRef.current === socket) streamRef.current = null
      socket.close()
    }
  }, [open, selected?.id, selected?.state, streamAttempt, revokeShotUrl])

  useEffect(() => {
    let cancelled = false
    const tick = async () => {
      try {
        const list = await api.verifications()
        if (!cancelled) setSessions(filterManualVerifications(list))
      } catch {
        // ignore polling error
      }
    }
    void tick()
    const timer = setInterval(() => void tick(), 2500)
    return () => { cancelled = true; clearInterval(timer) }
  }, [])

  useEffect(() => {
    if (activeSessions.length > 0 && !sawPendingRef.current) {
      sawPendingRef.current = true
      setOpen(true)
    }
    if (activeSessions.length === 0) sawPendingRef.current = false
  }, [activeSessions.length])

  useEffect(() => {
    if (!open || activeSessions.length > 0) return
    const timer = setTimeout(() => setOpen(false), 5000)
    return () => clearTimeout(timer)
  }, [open, activeSessions.length])

  useEffect(() => {
    if (selectedId && !manualSessions.some(session => session.id === selectedId)) setSelectedId(null)
  }, [manualSessions, selectedId])

  useEffect(() => {
    if (!open || !selected || streamStatus === 'live') return
    const streamSocket = streamRef.current
    if (selected.state === 'interactive' && streamSocket && streamSocket.readyState !== WebSocket.CLOSED) return
    let cancelled = false
    setShot(prev => (prev?.sessionId === selected.id
      ? { ...prev, loading: true, error: '' }
      : { sessionId: selected.id, url: '', loading: true, error: '' }))
    void api.verificationScreenshot(selected.sourceId, selected.id)
      .then(blob => {
        if (cancelled) return
        const url = URL.createObjectURL(blob)
        const image = new Image()
        image.onload = () => {
          if (cancelled) { URL.revokeObjectURL(url); return }
          revokeShotUrl()
          shotUrlRef.current = url
          setShot({ sessionId: selected.id, url, loading: false, error: '' })
        }
        image.onerror = () => {
          URL.revokeObjectURL(url)
          if (!cancelled) setShot({ sessionId: selected.id, url: '', loading: false, error: '截图加载失败' })
        }
        image.src = url
      })
      .catch((error: unknown) => {
        if (!cancelled) setShot({ sessionId: selected.id, url: '', loading: false, error: error instanceof Error ? error.message : '截图加载失败' })
      })
    return () => { cancelled = true }
  }, [open, selected?.id, shotSeq, streamStatus, revokeShotUrl])

  useEffect(() => {
    if (!open || !selected || streamStatus === 'live' || !isActiveVerification(selected)) return
    const streamSocket = streamRef.current
    if (selected.state === 'interactive' && streamSocket && streamSocket.readyState !== WebSocket.CLOSED) return
    const retryFailedInteractiveShot = selected.state === 'interactive' && Boolean(shot?.error)
    if (selected.state === 'interactive' && !retryFailedInteractiveShot) return
    const delay = selected.state === 'interactive' ? 1200 : 2600
    const timer = setInterval(() => setShotSeq(value => value + 1), delay)
    return () => clearInterval(timer)
  }, [open, selected?.id, selected?.state, shot?.error, streamStatus])

  useEffect(() => {
    if (!selected || selected.state !== 'completed' || results[selected.id] !== undefined) return
    let cancelled = false
    void api.verificationResult(selected.sourceId, selected.id)
      .then(result => {
        if (!cancelled) setResults(prev => ({ ...prev, [selected.id]: result ? { status: result.status, bytes: result.body.length } : null }))
      })
      .catch((error: unknown) => {
        if (!cancelled) setResults(prev => ({ ...prev, [selected.id]: { error: error instanceof Error ? error.message : '操作失败' } }))
      })
    return () => { cancelled = true }
  }, [selected?.id, selected?.state, results])

  // Native ResizeObserver for viewport dimensions
  useEffect(() => {
    const el = browserViewRef.current
    if (!open || !el || typeof ResizeObserver === 'undefined') return
    const update = () => setPreviewSize({ width: el.clientWidth, height: el.clientHeight })
    update()
    const observer = new ResizeObserver(update)
    observer.observe(el)
    return () => observer.disconnect()
  }, [open, selected?.id])

  const runInteraction = useCallback((interaction: SourceVerificationInteraction): Promise<void> => {
    if (!sourceId || !sessionId) return Promise.resolve()
    const stream = streamRef.current
    if (streamStatus === 'live' && stream?.readyState === WebSocket.OPEN && stream.bufferedAmount < 256 * 1024) {
      try {
        stream.send(JSON.stringify(interaction))
        setActionError('')
        return Promise.resolve()
      } catch {
        setStreamStatus('fallback')
      }
    }
    const task = interactionQueueRef.current.then(async () => {
      interactionPendingRef.current += 1
      setBusy(true)
      setActionError('')
      try {
        await api.verificationInteract(sourceId, sessionId, interaction)
        setShotSeq(value => value + 1)
        if (interaction.action === 'back' || interaction.action === 'forward' || interaction.action === 'reload'
          || interaction.action === 'navigate' || interaction.action === 'click') {
          const next = await api.verification(sourceId, sessionId)
          setSessions(prev => prev.map(item => item.id === next.id ? next : item))
        }
      } catch (error) {
        setActionError(error instanceof Error ? error.message : '操作失败')
      } finally {
        interactionPendingRef.current = Math.max(0, interactionPendingRef.current - 1)
        if (interactionPendingRef.current === 0) setBusy(false)
      }
    })
    interactionQueueRef.current = task.catch(() => undefined)
    return task
  }, [sessionId, sourceId, streamStatus])

  useEffect(() => {
    if (!open || !interactive || streamStatus === 'connecting' || !previewSize.width || !previewSize.height) return
    const scale = Math.max(zoom, previewSize.width / MAX_REMOTE_VIEWPORT_EDGE, previewSize.height / MAX_REMOTE_VIEWPORT_EDGE)
    const timer = window.setTimeout(() => {
      void runInteraction({
        action: 'resize',
        width: Math.max(1, Math.round(previewSize.width / scale)),
        height: Math.max(1, Math.round(previewSize.height / scale)),
      })
    }, 120)
    return () => window.clearTimeout(timer)
  }, [open, interactive, streamStatus, previewSize.width, previewSize.height, zoom, runInteraction])

  const flushDirectType = () => {
    if (directTypeTimerRef.current !== null) {
      window.clearTimeout(directTypeTimerRef.current)
      directTypeTimerRef.current = null
    }
    const text = directTypeBufferRef.current
    directTypeBufferRef.current = ''
    if (text) void runInteraction({ action: 'type', text })
  }

  const scheduleDirectType = (text: string) => {
    directTypeBufferRef.current += text
    if (directTypeTimerRef.current !== null) window.clearTimeout(directTypeTimerRef.current)
    directTypeTimerRef.current = window.setTimeout(flushDirectType, 120)
  }

  const handleScreenshotKeyDown = (event: React.KeyboardEvent<HTMLDivElement>) => {
    if (!selected || selected.state !== 'interactive' || (busy && interactionPendingRef.current === 0) || event.nativeEvent.isComposing) return
    if (event.ctrlKey || event.metaKey || event.altKey) return
    if (event.key.length === 1) {
      event.preventDefault()
      scheduleDirectType(event.key)
      return
    }
    if (!REMOTE_KEYS.has(event.key)) return
    event.preventDefault()
    flushDirectType()
    void runInteraction({ action: 'key', key: event.key })
  }

  const flushScroll = useCallback(function flushScroll() {
    const pending = pendingScrollRef.current
    pendingScrollRef.current = null
    if (!pending) { scrollTimerRef.current = null; return }
    const timer = scrollTimerRef.current
    const { command, send } = pending
    const finished = () => {
      if (scrollTimerRef.current !== timer) return
      scrollTimerRef.current = pendingScrollRef.current ? window.setTimeout(flushScroll, 32) : null
    }
    void send(command).then(finished, finished)
  }, [])

  const queueScroll = useCallback((point: FramePoint, deltaX: number, deltaY: number) => {
    const { x, y, width, height, scale } = point
    const pending = pendingScrollRef.current
    const previous = pending?.send === runInteraction && pending.command.width === width && pending.command.height === height
      ? pending.command : undefined
    pendingScrollRef.current = {
      send: runInteraction,
      command: {
        action: 'scroll', x, y, width, height,
        deltaX: Math.max(-1200, Math.min(1200, (previous?.deltaX ?? 0) + deltaX / scale)),
        deltaY: Math.max(-1200, Math.min(1200, (previous?.deltaY ?? 0) + deltaY / scale)),
      },
    }
    if (scrollTimerRef.current === null) scrollTimerRef.current = window.setTimeout(flushScroll, 32)
  }, [flushScroll, runInteraction])

  useEffect(() => {
    const el = browserViewRef.current
    if (!open || !el) return
    const onWheel = (event: WheelEvent) => {
      if (!interactivePage || (busy && interactionPendingRef.current === 0) || event.ctrlKey || event.metaKey) return
      const point = pointOnFrame(frameRef.current, event.clientX, event.clientY)
      if (!point) return
      const { deltaMode, deltaX, deltaY } = event
      const shifted = event.shiftKey && deltaX === 0
      const unit = deltaMode === WheelEvent.DOM_DELTA_LINE ? 16 : 1
      const unitX = deltaMode === WheelEvent.DOM_DELTA_PAGE ? (el.clientWidth || 1) : unit
      const unitY = deltaMode === WheelEvent.DOM_DELTA_PAGE ? (el.clientHeight || 1) : unit
      event.preventDefault()
      queueScroll(point, (shifted ? deltaY : deltaX) * unitX, (shifted ? 0 : deltaY) * unitY)
    }
    el.addEventListener('wheel', onWheel, { passive: false })
    return () => el.removeEventListener('wheel', onWheel)
  }, [open, selected?.id, busy, interactivePage, queueScroll])

  const handleTouchStart = (event: React.PointerEvent<HTMLImageElement>) => {
    if (!event.isPrimary) return
    suppressDragClickRef.current = false
    if (event.pointerType !== 'touch' || !interactivePage || busy) return
    const origin = pointOnFrame(event.currentTarget, event.clientX, event.clientY)
    if (!origin) return
    touchDragRef.current = { id: event.pointerId, origin, x: event.clientX, y: event.clientY, moved: false }
    event.currentTarget.setPointerCapture(event.pointerId)
  }

  const handleTouchMove = (event: React.PointerEvent<HTMLImageElement>) => {
    const drag = touchDragRef.current
    if (!drag || drag.id !== event.pointerId) return
    const dx = drag.x - event.clientX
    const dy = drag.y - event.clientY
    if (!drag.moved && Math.hypot(dx, dy) < 6) return
    drag.moved = true
    drag.x = event.clientX
    drag.y = event.clientY
    suppressDragClickRef.current = true
    queueScroll(drag.origin, dx, dy)
  }

  const handleTouchEnd = (event: React.PointerEvent<HTMLImageElement>) => {
    if (touchDragRef.current?.id === event.pointerId) touchDragRef.current = null
  }

  const handleScreenshotClick = (event: React.MouseEvent<HTMLImageElement>) => {
    if (suppressDragClickRef.current || !interactivePage || busy) return
    const point = pointOnFrame(event.currentTarget, event.clientX, event.clientY)
    if (!point) return
    browserViewRef.current?.focus({ preventScroll: true })
    const { x, y, width, height } = point
    void runInteraction({ action: 'click', x, y, width, height })
  }

  const waitForSessionToSettle = useCallback(async (session: SourceVerificationSession) => {
    const deadline = Date.now() + 12_000
    while (Date.now() < deadline) {
      try {
        const next = await api.verification(session.sourceId, session.id)
        setSessions(prev => prev.map(item => item.id === next.id ? next : item))
        if (!isActiveVerification(next)) return next
      } catch (error) {
        if (error instanceof ApiRequestError && error.status === 404) return null
      }
      await new Promise(resolve => setTimeout(resolve, 300))
    }
    return null
  }, [])

  const handleComplete = async () => {
    if (!selected) return
    const captcha = selected.kind === 'captcha'
    if (captcha && !captchaInput.trim()) return
    setBusy(true)
    setActionError('')
    try {
      await api.verificationComplete(selected.sourceId, selected.id, captcha ? captchaInput.trim() : undefined)
      await waitForSessionToSettle(selected)
    } catch (error) {
      setActionError(error instanceof Error ? error.message : '操作失败')
    } finally {
      setBusy(false)
    }
  }

  const handleCancel = async () => {
    if (!selected) return
    setBusy(true)
    setActionError('')
    try {
      await api.verificationCancel(selected.sourceId, selected.id)
      await waitForSessionToSettle(selected)
    } catch (error) {
      setActionError(error instanceof Error ? error.message : '操作失败')
    } finally {
      setBusy(false)
    }
  }

  if (activeSessions.length === 0 && !open) return null

  const stateLabel = (session: SourceVerificationSession) => {
    if (session.state === 'queued') return '排队中'
    if (session.state === 'loading' || session.state === 'evaluating') return '加载中'
    if (session.state === 'interactive') return '等待操作'
    if (session.state === 'completed') return '已完成'
    if (session.state === 'canceled') return '已取消'
    return '失败'
  }

  const resultSummary = selected ? results[selected.id] : undefined
  const currentShot = shot?.sessionId === selected?.id ? shot : null
  const canInteract = Boolean(selected && selected.state === 'interactive' && !busy)
  const selectedTitle = selected?.title?.trim() || t('verification.title', '书源验证')
  const locationLabel = formatVerificationLocation(selected?.url, '书源内置页面')
  const zoomIndex = VIEWPORT_ZOOM_LEVELS.indexOf(zoom as typeof VIEWPORT_ZOOM_LEVELS[number])
  const changeZoom = (direction: -1 | 1) => {
    const current = zoomIndex < 0 ? 0 : zoomIndex
    const next = Math.max(0, Math.min(VIEWPORT_ZOOM_LEVELS.length - 1, current + direction))
    setZoom(VIEWPORT_ZOOM_LEVELS[next])
  }

  return (
    <>
      {activeSessions.length > 0 && (
        <mdui-fab
          extended
          className="legado-verification-fab"
          onClick={() => setOpen(value => !value)}
        >
          <span slot="icon" className="m3-slot-icon">
            <Icon name="activity" size={18} />
          </span>
          待处理 {activeSessions.length} 个
        </mdui-fab>
      )}
      {open && selected && (
        <M3Dialog
          open
          onClose={() => setOpen(false)}
          size="xl"
          zIndex={2700}
          headline={
            <div className="m3-between">
              <div className="m3-row-wrap" style={{ gap: 8 }}>
                <span className="m3-truncate">{selectedTitle}</span>
                <M3Tag tone={isActiveVerification(selected) ? 'primary' : selected.state === 'completed' ? 'success' : 'neutral'} size="xs">
                  {stateLabel(selected)}
                </M3Tag>
                <span className="m3-body-xs m3-muted">待处理 {activeSessions.length} 个</span>
              </div>
              <M3IconButton size="sm" onClick={() => setOpen(false)} title="关闭">
                <Icon name="close" size={18} />
              </M3IconButton>
            </div>
          }
          actions={
            <>
              <M3Button variant="outlined" tone="neutral" disabled={busy || !isActiveVerification(selected)} onClick={() => void handleCancel()}>
                关闭并取消
              </M3Button>
              <M3Button
                variant="filled"
                loading={busy}
                disabled={!canInteract || (selected.kind === 'captcha' && captchaInput.trim().length === 0)}
                onClick={() => void handleComplete()}
              >
                {selected.kind === 'captcha' ? '提交验证码' : '完成并继续'}
              </M3Button>
            </>
          }
        >
          <div className="m3-stack" style={{ gap: 12 }}>
            {manualSessions.length > 1 && (
              <M3Tabs
                value={selected.id}
                onChange={setSelectedId}
                variant="secondary"
                tabs={manualSessions.map(session => ({
                  value: session.id,
                  label: `${session.title || session.sourceId} (${stateLabel(session)})`,
                }))}
              />
            )}

            <div
              style={{
                display: 'grid',
                gridTemplateColumns: 'repeat(auto-fit, minmax(min(100%, 300px), 1fr))',
                gap: 12,
                alignItems: 'start',
              }}
            >
              {/* Remote Viewport */}
              <div className="m3-surface-box" style={{ padding: 0, overflow: 'hidden', gridColumn: 'span 1' }}>
                <div className="m3-row-wrap" style={{ padding: '6px 10px', borderBottom: '1px solid var(--line)', gap: 6 }}>
                  <M3IconButton size="sm" disabled={!canInteract} onClick={() => void runInteraction({ action: 'back' })} title="后退">
                    <Icon name="arrowLeft" size={15} />
                  </M3IconButton>
                  <M3IconButton size="sm" disabled={!canInteract} onClick={() => void runInteraction({ action: 'forward' })} title="前进">
                    <Icon name="arrowRight" size={15} />
                  </M3IconButton>
                  <M3IconButton size="sm" disabled={!canInteract} onClick={() => void runInteraction({ action: 'reload' })} title="刷新">
                    <Icon name="refresh" size={15} />
                  </M3IconButton>
                  <span className="m3-body-xs m3-mono m3-truncate" style={{ flex: 1 }} title={selected.url}>
                    {locationLabel}
                  </span>
                  <div className="m3-row" style={{ gap: 4 }}>
                    <M3IconButton size="sm" disabled={!interactive || zoomIndex <= 0} onClick={() => changeZoom(-1)} title="缩小">-</M3IconButton>
                    <span className="m3-body-xs">{zoom === 1 ? '100%' : `${Math.round(zoom * 100)}%`}</span>
                    <M3IconButton size="sm" disabled={!interactive || zoomIndex >= VIEWPORT_ZOOM_LEVELS.length - 1} onClick={() => changeZoom(1)} title="放大">+</M3IconButton>
                  </div>
                  {streamStatus === 'live' ? (
                    <M3Tag tone="success" size="xs">实时</M3Tag>
                  ) : streamStatus === 'connecting' ? (
                    <M3Tag tone="primary" size="xs">连接中</M3Tag>
                  ) : (
                    <M3Button size="xs" variant="text" onClick={() => setShotSeq(v => v + 1)}>刷新画面</M3Button>
                  )}
                </div>

                <div
                  ref={browserViewRef}
                  className="legado-verification-viewport"
                  role="region"
                  aria-label="网页画面"
                  tabIndex={interactive ? 0 : -1}
                  onKeyDown={handleScreenshotKeyDown}
                  style={{ height: 'min(54dvh, 480px)', backgroundColor: 'var(--canvas)', overflow: 'hidden', position: 'relative' }}
                >
                  {currentShot?.loading && !currentShot.url && (
                    <div className="m3-row" style={{ padding: 14 }}>
                      <M3Spinner size={16} />
                      <span className="m3-body-xs m3-muted">正在加载截图…</span>
                    </div>
                  )}
                  {currentShot?.error && (
                    <div style={{ padding: 14 }}>
                      <M3Alert tone="error">{currentShot.error}</M3Alert>
                    </div>
                  )}
                  {currentShot?.url && (
                    <img
                      ref={frameRef}
                      src={currentShot.url}
                      alt={selectedTitle}
                      style={{
                        display: 'block',
                        width: '100%',
                        height: '100%',
                        objectFit: 'contain',
                        cursor: interactivePage ? 'pointer' : 'default',
                        touchAction: interactivePage ? 'none' : undefined,
                      }}
                      onClick={handleScreenshotClick}
                      onPointerDown={handleTouchStart}
                      onPointerMove={handleTouchMove}
                      onPointerUp={handleTouchEnd}
                      onPointerCancel={handleTouchEnd}
                      draggable={false}
                    />
                  )}
                </div>
              </div>

              {/* Control Sidebar */}
              <div className="m3-stack" style={{ gap: 10 }}>
                <div className="m3-row-wrap" style={{ gap: 6 }}>
                  <M3Tag tone="primary">{selected.sourceId}</M3Tag>
                  {selected.kind === 'captcha' && <M3Tag tone="warning">验证码</M3Tag>}
                </div>

                {selected.error && <M3Alert tone="error">{selected.error}</M3Alert>}
                {actionError && <M3Alert tone="error">{actionError}</M3Alert>}

                {selected.state === 'completed' && resultSummary && (
                  <M3Alert tone="success">
                    {'status' in resultSummary ? `HTTP ${resultSummary.status} · ${resultSummary.bytes} 字节` : '结果尚未就绪'}
                  </M3Alert>
                )}

                {selected.kind === 'captcha' ? (
                  <div className="m3-surface-box">
                    <M3TextField
                      label="验证码"
                      value={captchaInput}
                      onChange={setCaptchaInput}
                      placeholder="输入验证码"
                      disabled={!canInteract}
                      autoComplete="off"
                    />
                  </div>
                ) : (
                  <>
                    <div className="m3-surface-box m3-stack" style={{ gap: 8 }}>
                      <span className="m3-title-sm">输入文本</span>
                      <M3TextField
                        value={textInput}
                        onChange={setTextInput}
                        onKeyDown={event => {
                          if (event.key === 'Enter' && textInput.length > 0 && canInteract) {
                            event.preventDefault()
                            void runInteraction({ action: 'type', text: textInput })
                          }
                        }}
                        placeholder="点按网页输入框后发送文字"
                        disabled={!canInteract}
                        autoComplete="off"
                      />
                      <M3Button
                        size="sm"
                        variant="filled"
                        fullWidth
                        disabled={!canInteract || textInput.length === 0}
                        onClick={() => void runInteraction({ action: 'type', text: textInput })}
                      >
                        发送文本
                      </M3Button>
                    </div>

                    <div className="m3-surface-box m3-stack" style={{ gap: 8 }}>
                      <span className="m3-title-sm">快捷按键</span>
                      <div className="m3-grid-2" style={{ gap: 6 }}>
                        {['Enter', 'Tab', 'Backspace', 'Escape'].map(key => (
                          <M3Button
                            key={key}
                            size="xs"
                            variant="outlined"
                            tone="neutral"
                            disabled={!canInteract}
                            onClick={() => void runInteraction({ action: 'key', key })}
                          >
                            {key}
                          </M3Button>
                        ))}
                      </div>
                    </div>

                    <div className="m3-surface-box m3-stack" style={{ gap: 8 }}>
                      <span className="m3-title-sm">页面工具</span>
                      <div className="m3-grid-2" style={{ gap: 6 }}>
                        <M3Button size="xs" variant="outlined" tone="neutral" icon={<Icon name="arrowUp" size={14} />} disabled={!canInteract} onClick={() => void runInteraction({ action: 'scroll', deltaY: -480 })}>
                          向上滚动
                        </M3Button>
                        <M3Button size="xs" variant="outlined" tone="neutral" icon={<Icon name="arrowDown" size={14} />} disabled={!canInteract} onClick={() => void runInteraction({ action: 'scroll', deltaY: 480 })}>
                          向下滚动
                        </M3Button>
                      </div>
                      <div className="m3-row">
                        <M3TextField value={keyInput} onChange={setKeyInput} placeholder="Enter" disabled={!canInteract} style={{ flex: 1 }} />
                        <M3Button size="xs" variant="tonal" disabled={!canInteract || !keyInput.trim()} onClick={() => void runInteraction({ action: 'key', key: keyInput.trim() })}>
                          发送
                        </M3Button>
                      </div>
                    </div>
                  </>
                )}
              </div>
            </div>
          </div>
        </M3Dialog>
      )}
    </>
  )
}
