import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { api, ApiRequestError, type BookshelfItem } from '../../api'
import { Icon } from '../../icons'
import { isLocalBook } from '../../localBook'
import { getShelfSnapshot } from '../../offlineStorage'
import { toast } from '../../Toast'
import {
  M3Button,
  M3Card,
  M3ChipSet,
  M3EmptyState,
  M3Progress,
  M3Spinner,
  M3Tag,
  type M3TagTone,
} from '../../ui/m3'

export type CacheTaskSummary = {
  total: number
  active: number
  issues: number
  loading: boolean
  error: string
}

type CacheFilter = 'all' | 'active' | 'issues'

type Props = {
  isActive: boolean
  refreshTick: number
  onOpenShelf?: () => void
  onSummaryChange?: (summary: CacheTaskSummary) => void
  onShelfItemsChange?: (items: BookshelfItem[]) => void
}

const STATE_ORDER: Record<string, number> = {
  caching: 0,
  pending: 1,
  failed: 2,
  paused: 3,
}

function isLocalEntry(item: BookshelfItem): boolean {
  return item.bookKind === 'local' || isLocalBook(item)
}

function isCacheTaskItem(item: BookshelfItem): boolean {
  if (isLocalEntry(item)) return false
  return item.cacheState === 'pending' ||
    item.cacheState === 'caching' ||
    item.cacheState === 'paused' ||
    item.cacheState === 'failed'
}

function isActiveTaskItem(item: BookshelfItem): boolean {
  return item.cacheState === 'pending' || item.cacheState === 'caching'
}

function isNovelItem(item: BookshelfItem): boolean {
  return !item.bookKind || item.bookKind === 'novel'
}

function taskKey(item: BookshelfItem): string {
  return `${item.sourceId}\u0000${item.bookUrl}`
}

function statusMeta(item: BookshelfItem): { label: string; tone: M3TagTone } {
  if (item.cacheState === 'caching') return { label: '缓存中', tone: 'primary' }
  if (item.cacheState === 'pending') return { label: '排队中', tone: 'primary' }
  if (item.cacheState === 'failed') return { label: '缓存中断', tone: 'error' }
  if (item.cacheState === 'paused') return { label: '已暂停', tone: 'warning' }
  return { label: item.cacheState, tone: 'neutral' }
}

function bookKindLabel(bookKind?: string): string | null {
  if (bookKind === 'comic') return '漫画'
  if (bookKind === 'audio') return '有声'
  return null
}

function progressPercent(item: BookshelfItem): number {
  const total = item.totalChapters || item.catalogChapters || 0
  if (total <= 0) return 0
  return Math.max(0, Math.min(100, Math.round((item.cachedChapters / total) * 100)))
}

export function CacheTasksPanel({
  isActive,
  refreshTick,
  onOpenShelf,
  onSummaryChange,
  onShelfItemsChange,
}: Props) {
  const [items, setItems] = useState<BookshelfItem[]>([])
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const [isOfflineSnapshot, setIsOfflineSnapshot] = useState(false)
  const [busyKey, setBusyKey] = useState('')
  const [filter, setFilter] = useState<CacheFilter>('all')

  const mountedRef = useRef(true)
  const mountGenRef = useRef(0)
  const hasLiveDataRef = useRef(false)
  const inFlightRef = useRef(false)
  const queuedRefreshRef = useRef<{ mode: 'none' | 'silent' | 'foreground'; preserveError: boolean }>({
    mode: 'none',
    preserveError: false,
  })
  const pollTimerRef = useRef<number | null>(null)
  const isActiveRef = useRef(isActive)
  const activeCountRef = useRef(0)
  const wasActiveRef = useRef(isActive)
  const lastRefreshTickRef = useRef(refreshTick)
  const onShelfItemsChangeRef = useRef(onShelfItemsChange)
  onShelfItemsChangeRef.current = onShelfItemsChange
  isActiveRef.current = isActive

  const clearPollTimer = useCallback(() => {
    if (pollTimerRef.current !== null) {
      window.clearTimeout(pollTimerRef.current)
      pollTimerRef.current = null
    }
  }, [])

  const schedulePoll = useCallback((runPoll: () => void) => {
    clearPollTimer()
    if (!mountedRef.current || !isActiveRef.current || activeCountRef.current === 0 || inFlightRef.current) {
      return
    }
    pollTimerRef.current = window.setTimeout(() => {
      pollTimerRef.current = null
      if (!mountedRef.current || !isActiveRef.current || activeCountRef.current === 0) return
      runPoll()
    }, 3000)
  }, [clearPollTimer])

  const loadTasks = useCallback(async (options?: { silent?: boolean; preserveError?: boolean }) => {
    const silent = options?.silent ?? false
    const preserveError = options?.preserveError ?? false

    if (inFlightRef.current) {
      const queued = queuedRefreshRef.current
      queuedRefreshRef.current = {
        mode: !silent || queued.mode === 'foreground' ? 'foreground' : 'silent',
        preserveError: queued.preserveError || preserveError,
      }
      if (!silent) setLoading(true)
      return
    }

    clearPollTimer()
    const gen = mountGenRef.current
    inFlightRef.current = true
    if (!silent) setLoading(true)

    try {
      const list = await api.bookshelfLive()
      if (!mountedRef.current || gen !== mountGenRef.current) return
      hasLiveDataRef.current = true
      setItems(list)
      setIsOfflineSnapshot(false)
      if (!preserveError) setError('')
      onShelfItemsChangeRef.current?.(list)
    } catch (err) {
      if (!mountedRef.current || gen !== mountGenRef.current) return
      const message = err instanceof Error ? err.message : '加载缓存任务失败'
      if (!preserveError) {
        setError(hasLiveDataRef.current ? `同步缓存状态失败：${message}` : message)
      }
      // Only show offline snapshot on initial load before any live response, and mark read-only.
      if (!hasLiveDataRef.current) {
        const snapshot = getShelfSnapshot()
        if (snapshot && snapshot.length > 0) {
          setItems(snapshot as BookshelfItem[])
          setIsOfflineSnapshot(true)
        }
      }
    } finally {
      if (gen === mountGenRef.current) {
        inFlightRef.current = false
        if (mountedRef.current) {
          const next = queuedRefreshRef.current
          queuedRefreshRef.current = { mode: 'none', preserveError: false }
          if (next.mode !== 'none') {
            void loadTasks({ silent: next.mode === 'silent', preserveError: next.preserveError })
          } else {
            setLoading(false)
            schedulePoll(() => {
              void loadTasks({ silent: true })
            })
          }
        }
      }
    }
  }, [clearPollTimer, schedulePoll])

  useEffect(() => {
    mountedRef.current = true
    mountGenRef.current += 1
    inFlightRef.current = false
    queuedRefreshRef.current = { mode: 'none', preserveError: false }
    void loadTasks({ silent: false })
    return () => {
      mountedRef.current = false
      mountGenRef.current += 1
      inFlightRef.current = false
      clearPollTimer()
    }
  }, [clearPollTimer, loadTasks])

  // Refresh when switching into the Cache tab (after initial mount)
  useEffect(() => {
    const wasActive = wasActiveRef.current
    wasActiveRef.current = isActive
    if (!wasActive && isActive) {
      void loadTasks({ silent: hasLiveDataRef.current })
    } else if (!isActive) {
      clearPollTimer()
    }
  }, [clearPollTimer, isActive, loadTasks])

  // Refresh when header manual refresh button is clicked
  useEffect(() => {
    if (refreshTick === lastRefreshTickRef.current) return
    lastRefreshTickRef.current = refreshTick
    void loadTasks({ silent: false })
  }, [loadTasks, refreshTick])

  const tasks = useMemo(() => {
    return items
      .filter(isCacheTaskItem)
      .sort((a, b) => {
        const orderDiff = (STATE_ORDER[a.cacheState] ?? 9) - (STATE_ORDER[b.cacheState] ?? 9)
        if (orderDiff !== 0) return orderDiff
        return a.name.localeCompare(b.name, 'zh-CN')
      })
  }, [items])

  const activeCount = useMemo(() => tasks.filter(isActiveTaskItem).length, [tasks])
  const issueCount = tasks.length - activeCount
  activeCountRef.current = activeCount

  useEffect(() => {
    onSummaryChange?.({
      total: tasks.length,
      active: activeCount,
      issues: issueCount,
      loading,
      error,
    })
  }, [activeCount, error, issueCount, loading, onSummaryChange, tasks.length])

  useEffect(() => {
    if (isActive && activeCount > 0 && !inFlightRef.current) {
      schedulePoll(() => {
        void loadTasks({ silent: true })
      })
    } else if (activeCount === 0 || !isActive) {
      clearPollTimer()
    }
  }, [activeCount, clearPollTimer, isActive, loadTasks, schedulePoll])

  const filteredTasks = useMemo(() => {
    if (filter === 'active') return tasks.filter(isActiveTaskItem)
    if (filter === 'issues') return tasks.filter(item => !isActiveTaskItem(item))
    return tasks
  }, [filter, tasks])

  const handlePause = async (item: BookshelfItem) => {
    if (isOfflineSnapshot || isLocalEntry(item)) return
    const key = taskKey(item)
    setBusyKey(key)
    setError('')
    try {
      const novel = isNovelItem(item)
      if (novel) {
        await api.pauseBookCache(item.sourceId, item.bookUrl)
        toast.info(`已暂停《${item.name}》的缓存任务`)
      } else {
        await api.cancelBookCache(item.sourceId, item.bookUrl)
        toast.info(`已取消《${item.name}》的缓存任务`)
      }
      if (!mountedRef.current) return
      setItems(prev => {
        const next = prev.map(row => taskKey(row) === key ? {
          ...row,
          cacheState: novel ? 'paused' as const : 'idle' as const,
          cacheError: undefined,
        } : row)
        if (hasLiveDataRef.current) onShelfItemsChangeRef.current?.(next)
        return next
      })
      await loadTasks({ silent: true })
    } catch (err) {
      if (!mountedRef.current) return
      const message = err instanceof Error ? err.message : (isNovelItem(item) ? '暂停缓存失败' : '取消缓存失败')
      setError(message)
      toast.error(message)
      if (err instanceof ApiRequestError && (err.status === 400 || err.status === 404)) {
        await loadTasks({ silent: true, preserveError: true })
      }
    } finally {
      if (mountedRef.current) setBusyKey(prev => (prev === key ? '' : prev))
    }
  }

  const handleRetry = async (item: BookshelfItem) => {
    if (isOfflineSnapshot || isLocalEntry(item)) return
    const key = taskKey(item)
    setBusyKey(key)
    setError('')
    try {
      const novel = isNovelItem(item)
      const result = novel
        ? await api.retryBookCache(item.sourceId, item.bookUrl)
        : await api.cacheBookshelfBook(item.sourceId, item.bookUrl)
      if (!mountedRef.current) return

      if (result?.status === 'prefetch_disabled') {
        const msg = '该媒体预取功能已关闭'
        setError(msg)
        toast.warning(msg)
        await loadTasks({ silent: true, preserveError: true })
        return
      }
      if (result?.status === 'nothing_to_prefetch') {
        const msg = '当前没有可预取的章节'
        toast.info(msg)
        await loadTasks({ silent: true })
        return
      }

      toast.success(`已重新加入缓存队列：《${item.name}》`)
      setItems(prev => {
        const next = prev.map(row => taskKey(row) === key ? {
          ...row,
          cacheState: 'pending' as const,
          cacheError: undefined,
        } : row)
        if (hasLiveDataRef.current) onShelfItemsChangeRef.current?.(next)
        return next
      })
      await loadTasks({ silent: true })
    } catch (err) {
      if (!mountedRef.current) return
      const message = err instanceof Error ? err.message : '重试缓存失败'
      setError(message)
      toast.error(message)
      if (err instanceof ApiRequestError && (err.status === 400 || err.status === 404)) {
        await loadTasks({ silent: true, preserveError: true })
      }
    } finally {
      if (mountedRef.current) setBusyKey(prev => (prev === key ? '' : prev))
    }
  }

  if (loading && tasks.length === 0) {
    return (
      <div className="m3-empty" style={{ minHeight: 160 }}>
        <M3Spinner size={24} />
        <div className="m3-body-sm m3-muted">正在加载缓存任务…</div>
      </div>
    )
  }

  if (tasks.length === 0) {
    return (
      <M3EmptyState
        icon={<Icon name="checkCircle" size={22} />}
        title={error ? '缓存任务加载失败' : '当前没有进行中或异常的缓存任务'}
        action={onOpenShelf ? (
          <M3Button size="sm" variant="tonal" icon={<Icon name="library" size={15} />} onClick={onOpenShelf}>
            前往书架
          </M3Button>
        ) : undefined}
      />
    )
  }

  return (
    <div className="m3-stack">
      <div className="m3-between m3-wrap m3-gap-2">
        <div className="m3-row-wrap m3-gap-1-5">
          <M3ChipSet
            selection="single"
            selectionRequired
            aria-label="筛选缓存任务"
            items={[
              { key: 'all', label: `全部 (${tasks.length})`, variant: 'filter', selected: filter === 'all', onClick: () => setFilter('all') },
              { key: 'active', label: `进行中 (${activeCount})`, variant: 'filter', selected: filter === 'active', onClick: () => setFilter('active') },
              { key: 'issues', label: `异常/暂停 (${issueCount})`, variant: 'filter', selected: filter === 'issues', onClick: () => setFilter('issues') },
            ]}
          />
          {isOfflineSnapshot && (
            <M3Tag tone="warning" size="xs">离线快照（只读）</M3Tag>
          )}
        </div>
        {onOpenShelf && (
          <M3Button size="xs" variant="text" endIcon={<Icon name="arrowRight" size={14} />} onClick={onOpenShelf}>
            前往书架
          </M3Button>
        )}
      </div>

      {filteredTasks.length === 0 ? (
        <M3EmptyState
          icon={<Icon name="checkCircle" size={20} />}
          title={filter === 'active' ? '当前没有进行中的缓存任务' : '当前没有异常或已暂停的任务'}
        />
      ) : (
        <div className="m3-stack m3-gap-2-5">
          {filteredTasks.map(item => {
            const key = taskKey(item)
            const meta = statusMeta(item)
            const kindLabel = bookKindLabel(item.bookKind)
            const total = item.totalChapters || item.catalogChapters || 0
            const pct = progressPercent(item)
            const isActiveTask = isActiveTaskItem(item)
            const isNovel = isNovelItem(item)
            const isBusy = busyKey === key
            const indeterminate = isActiveTask && total <= 0

            return (
              <M3Card key={key} variant="outlined" className="m3-cache-task-card">
                <div className="m3-stack" style={{ gap: 10, minWidth: 0 }}>
                  <div className="m3-between" style={{ alignItems: 'flex-start', gap: 12, flexWrap: 'wrap' }}>
                    <div className="m3-stack" style={{ gap: 4, minWidth: 0, flex: '1 1 200px' }}>
                      <div className="m3-row-wrap m3-gap-1-5">
                        <span className="m3-body-md m3-truncate m3-strong">
                          {item.name}
                        </span>
                        <M3Tag tone={meta.tone} size="xs">{meta.label}</M3Tag>
                        {kindLabel && <M3Tag tone="neutral" size="xs">{kindLabel}</M3Tag>}
                      </div>
                      {item.author && (
                        <span className="m3-body-xs m3-muted m3-truncate">{item.author}</span>
                      )}
                    </div>

                    <div className="m3-row" style={{ gap: 6, flexShrink: 0 }}>
                      {isActiveTask ? (
                        <M3Button
                          size="xs"
                          variant="outlined"
                          tone="neutral"
                          loading={isBusy}
                          disabled={Boolean(busyKey) || isOfflineSnapshot}
                          icon={<Icon name={isNovel ? 'pause' : 'stop'} size={13} />}
                          onClick={() => void handlePause(item)}
                        >
                          {isNovel ? '暂停' : '取消'}
                        </M3Button>
                      ) : (
                        <M3Button
                          size="xs"
                          variant="tonal"
                          loading={isBusy}
                          disabled={Boolean(busyKey) || isOfflineSnapshot}
                          icon={<Icon name="play" size={13} />}
                          onClick={() => void handleRetry(item)}
                        >
                          {item.cacheState === 'paused' && isNovel ? '继续' : '重试'}
                        </M3Button>
                      )}
                    </div>
                  </div>

                  <div className="m3-stack m3-gap-1-5">
                    <div className="m3-between">
                      <span className="m3-body-xs m3-muted">
                        已缓存 {item.cachedChapters} / {total > 0 ? total : '?'} 章
                      </span>
                      <span className="m3-body-xs m3-muted">
                        {total > 0 ? `${pct}%` : (isActiveTask ? '准备中' : '—')}
                      </span>
                    </div>
                    <M3Progress
                      value={indeterminate ? undefined : pct}
                      max={100}
                      indeterminate={indeterminate}
                      shape={isActiveTask ? 'wavy' : 'flat'}
                      style={{ width: '100%' }}
                    />
                  </div>

                  {item.cacheError && (
                    <span
                      className="m3-body-xs"
                      style={{
                        color: 'var(--mtrl-sys-color-error)',
                        overflowWrap: 'anywhere',
                        wordBreak: 'break-word',
                      }}
                    >
                      {item.cacheError}
                    </span>
                  )}
                </div>
              </M3Card>
            )
          })}
        </div>
      )}
    </div>
  )
}
