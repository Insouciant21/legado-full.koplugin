import { useEffect, useRef, useState } from 'react'
import { api, type RssArticleSummary, type RssDebugEvent } from '../../api'
import { Icon } from '../../icons'
import {
  M3Alert,
  M3Button,
  M3Card,
  M3Dialog,
  M3IconButton,
  M3Spinner,
  M3Tag,
  M3TextField,
} from '../../ui/m3'

type Props = {
  sourceId: string
  sourceName: string
  initialKey?: string
  onClose: () => void
}

export function RssDebugModal({ sourceId, sourceName, initialKey = '', onClose }: Props) {
  const [key, setKey] = useState(initialKey)
  const [runId, setRunId] = useState<string | null>(null)
  const [running, setRunning] = useState(false)
  const [events, setEvents] = useState<RssDebugEvent[]>([])
  const [error, setError] = useState('')
  const esRef = useRef<EventSource | null>(null)
  const runIdRef = useRef<string | null>(null)
  const reqSeqRef = useRef(0)
  const mountedRef = useRef(true)

  const stopStream = (cancelRemote = false) => {
    reqSeqRef.current += 1
    esRef.current?.close()
    esRef.current = null
    if (cancelRemote && runIdRef.current) {
      const targetRunId = runIdRef.current
      runIdRef.current = null
      void api.cancelRssDebug(targetRunId).catch(() => undefined)
    }
    if (mountedRef.current) {
      setRunning(false)
    }
  }

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      reqSeqRef.current += 1
      esRef.current?.close()
      esRef.current = null
      if (runIdRef.current) {
        const targetRunId = runIdRef.current
        runIdRef.current = null
        void api.cancelRssDebug(targetRunId).catch(() => undefined)
      }
    }
  }, [])

  const startDebug = async () => {
    stopStream(true)
    const seq = ++reqSeqRef.current
    setEvents([])
    setError('')
    setRunning(true)
    try {
      const resp = await api.startRssDebug(sourceId, key.trim())
      if (!mountedRef.current || seq !== reqSeqRef.current) {
        void api.cancelRssDebug(resp.runId).catch(() => undefined)
        return
      }
      setRunId(resp.runId)
      runIdRef.current = resp.runId
      const es = new EventSource(api.rssDebugEventsUrl(resp.runId), { withCredentials: true })
      esRef.current = es
      es.addEventListener('debug', ev => {
        if (!mountedRef.current || seq !== reqSeqRef.current) {
          es.close()
          return
        }
        try {
          const parsed = JSON.parse((ev as MessageEvent<string>).data) as RssDebugEvent
          setEvents(prev => (prev.some(item => item.seq === parsed.seq) ? prev : [...prev, parsed]))
          if (parsed.finished) {
            es.close()
            if (esRef.current === es) esRef.current = null
            setRunning(false)
          }
        } catch {
          // ignore malformed event frame
        }
      })
      es.onerror = () => {
        es.close()
        if (esRef.current === es) esRef.current = null
        if (mountedRef.current && seq === reqSeqRef.current) setRunning(false)
      }
    } catch (err) {
      if (!mountedRef.current || seq !== reqSeqRef.current) return
      setRunning(false)
      setError(err instanceof Error ? err.message : '启动调试失败')
    }
  }

  const lastWithArticles = [...events].reverse().find(e => (e.previewArticles?.length ?? 0) > 0)
  const previewArticles: RssArticleSummary[] = lastWithArticles?.previewArticles ?? []
  const lastContentSrc = [...events].reverse().find(e => e.contentSrc)?.contentSrc ?? null
  const lastListSrc = [...events].reverse().find(e => e.listSrc)?.listSrc ?? null

  return (
    <M3Dialog
      open
      onClose={() => {
        stopStream(true)
        onClose()
      }}
      size="lg"
      zIndex={2660}
      headline={
        <div className="m3-between" style={{ gap: 8 }}>
          <div className="m3-row" style={{ gap: 8 }}>
            <Icon name="bug" size={18} />
            <span className="m3-truncate">调试订阅源 · {sourceName}</span>
          </div>
          <M3IconButton
            size="sm"
            aria-label="关闭"
            onClick={() => {
              stopStream(true)
              onClose()
            }}
          >
            <Icon name="close" size={18} />
          </M3IconButton>
        </div>
      }
      actions={
        <M3Button
          variant="outlined"
          tone="neutral"
          onClick={() => {
            stopStream(true)
            onClose()
          }}
        >
          关闭
        </M3Button>
      }
    >
      <div className="m3-stack" style={{ gap: 12 }}>
        <div className="m3-row" style={{ gap: 8, alignItems: 'flex-end' }}>
          <M3TextField
            label="调试入口（分类名或指定 URL，留空自动从首分类开始）"
            value={key}
            placeholder="例如：默认 或 https://example.com/feed.xml"
            onChange={setKey}
            style={{ flex: 1 }}
            onKeyDown={e => {
              if (e.key === 'Enter' && !running) {
                e.preventDefault()
                void startDebug()
              }
            }}
          />
          {running ? (
            <M3Button
              variant="outlined"
              tone="danger"
              icon={<Icon name="stop" size={15} />}
              onClick={() => stopStream(true)}
            >
              停止
            </M3Button>
          ) : (
            <M3Button
              variant="filled"
              icon={<Icon name="play" size={15} />}
              onClick={() => void startDebug()}
            >
              开始调试
            </M3Button>
          )}
        </div>

        {error && (
          <M3Alert tone="error" icon={<Icon name="alert" size={18} />}>
            {error}
          </M3Alert>
        )}

        <M3Card variant="outlined" style={{ padding: 12, maxHeight: 260, overflowY: 'auto' }}>
          {events.length === 0 ? (
            <div className="m3-body-sm m3-muted" style={{ padding: '12px 4px' }}>
              {running ? (
                <div className="m3-row" style={{ gap: 8 }}>
                  <M3Spinner size={16} />
                  <span>正在运行调试（任务 {runId}）…</span>
                </div>
              ) : (
                '点击「开始调试」查看分类解析、列表抓取、条目标签与正文提取日志。'
              )}
            </div>
          ) : (
            <div className="m3-stack" style={{ gap: 6 }}>
              {events.map(ev => (
                <div key={ev.seq} className="m3-row" style={{ gap: 8, alignItems: 'flex-start' }}>
                  <M3Tag tone={ev.state < 0 ? 'error' : ev.finished ? 'success' : 'neutral'}>
                    {ev.stage}
                  </M3Tag>
                  <span className="m3-body-xs m3-mono" style={{ whiteSpace: 'pre-wrap', wordBreak: 'break-word', flex: 1 }}>
                    {ev.message}
                  </span>
                </div>
              ))}
              {running && (
                <div className="m3-row m3-body-xs m3-muted" style={{ gap: 8, paddingTop: 4 }}>
                  <M3Spinner size={14} />
                  <span>持续接收调试事件…</span>
                </div>
              )}
            </div>
          )}
        </M3Card>

        {previewArticles.length > 0 && (
          <div className="m3-stack" style={{ gap: 6 }}>
            <span className="m3-title-sm">列表预览（{previewArticles.length} 条）</span>
            <div className="m3-stack" style={{ gap: 6, maxHeight: 160, overflowY: 'auto' }}>
              {previewArticles.slice(0, 8).map(item => (
                <M3Card key={item.id} variant="outlined" style={{ padding: '8px 10px' }}>
                  <div className="m3-title-sm m3-truncate">{item.title}</div>
                  <div className="m3-body-xs m3-muted m3-mono m3-truncate">{item.link}</div>
                </M3Card>
              ))}
            </div>
          </div>
        )}

        {(lastListSrc || lastContentSrc) && (
          <details>
            <summary className="m3-body-xs m3-muted" style={{ cursor: 'pointer' }}>
              查看原始抓取片段（调试）
            </summary>
            <div className="m3-stack" style={{ gap: 8, marginTop: 8 }}>
              {lastListSrc && (
                <pre className="m3-body-xs m3-mono" style={{ maxHeight: 140, overflow: 'auto', padding: 8, borderRadius: 8, background: 'rgb(var(--mdui-color-surface-container-low))', whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>
                  {lastListSrc.slice(0, 3000)}
                </pre>
              )}
              {lastContentSrc && (
                <pre className="m3-body-xs m3-mono" style={{ maxHeight: 140, overflow: 'auto', padding: 8, borderRadius: 8, background: 'rgb(var(--mdui-color-surface-container-low))', whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>
                  {lastContentSrc.slice(0, 3000)}
                </pre>
              )}
            </div>
          </details>
        )}
      </div>
    </M3Dialog>
  )
}
