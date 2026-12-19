import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { api, type BookshelfItem } from '../../api'
import { Icon } from '../../icons'
import { toast } from '../../Toast'
import {
  M3Button,
  M3Card,
  M3Chip,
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
}

const STATE_ORDER: Record<string, number> = {
  caching: 0,
  pending: 1,
  failed: 2,
  paused: 3,
}

function isCacheTaskItem(item: BookshelfItem): boolean {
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

export function CacheTasksPanel({ isActive, refreshTick, onOpenShelf, onSummaryChange }: Props) {
  const [items, setItems] = useState<BookshelfItem[]>([])
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const [busyKey, setBusyKey] = useState('')
  const [filter, setFilter] = useState<CacheFilter>('all')
  const reqSeqRef = useRef(0)
  const mountedRef = useRef(true)

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      reqSeqRef.current += 1
    }
  }, [])

  const loadTasks = useCallback(async (silent = false) => {
    const seq = ++reqSeqRef.current
    if (!silent) setLoading(true)
    try {
      const list = await api.bookshelf()
      if (!mountedRef.current || seq !== reqSeqRef.current) return
      setItems(list)
      setError('')
    } catch (err) {
      if (!mountedRef.current || seq !== reqSeqRef.current) return
      setError(err instanceof Error ? err.message : '加载缓存任务失败')
    } finally {
      if (mountedRef.current && seq === reqSeqRef.current && !silent) {
        setLoading(false)
      }
    }
  }, [])

  useEffect(() => {
    void loadTasks(false)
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
    if (!isActive || activeCount === 0) return
    const timer = window.setInterval(() => {
      void loadTasks(true)
    }, 3000)
    return () => window.clearInterval(timer)
  }, [activeCount, isActive, loadTasks])

  const filteredTasks = useMemo(() => {
    if (filter === 'active') return tasks.filter(isActiveTaskItem)
    if (filter === 'issues') return tasks.filter(item => !isActiveTaskItem(item))
    return tasks
  }, [filter, tasks])

  const handlePause = async (item: BookshelfItem) => {
    const key = taskKey(item)
    setBusyKey(key)
    setError('')
    try {
      if (isNovelItem(item)) {
        await api.pauseBookCache(item.sourceId, item.bookUrl)
        toast.info(`已暂停《${item.name}》的缓存任务`)
      } else {
        await api.cancelBookCache(item.sourceId, item.bookUrl)
        toast.info(`已取消《${item.name}》的缓存任务`)
      }
      if (!mountedRef.current) return
      setItems(prev => prev.map(row => taskKey(row) === key ? {
        ...row,
        cacheState: isNovelItem(item) ? 'paused' : 'failed',
        cacheError: isNovelItem(item) ? undefined : '已取消缓存',
      } : row))
      await loadTasks(true)
    } catch (err) {
      if (!mountedRef.current) return
      const message = err instanceof Error ? err.message : (isNovelItem(item) ? '暂停缓存失败' : '取消缓存失败')
      setError(message)
      toast.error(message)
    } finally {
      if (mountedRef.current) setBusyKey(prev => (prev === key ? '' : prev))
    }
  }

  const handleRetry = async (item: BookshelfItem) => {
    const key = taskKey(item)
    setBusyKey(key)
    setError('')
    try {
      if (isNovelItem(item)) {
        await api.retryBookCache(item.sourceId, item.bookUrl)
      } else {
        await api.cacheBookshelfBook(item.sourceId, item.bookUrl)
      }
      toast.success(`已重新加入缓存队列：《${item.name}》`)
      if (!mountedRef.current) return
      setItems(prev => prev.map(row => taskKey(row) === key ? {
        ...row,
        cacheState: 'pending',
        cacheError: undefined,
      } : row))
      await loadTasks(true)
    } catch (err) {
      if (!mountedRef.current) return
      const message = err instanceof Error ? err.message : '重试缓存失败'
      setError(message)
      toast.error(message)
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
    <div className="m3-stack" style={{ gap: 12 }}>
      <div className="m3-between" style={{ flexWrap: 'wrap', gap: 8 }}>
        <div className="m3-row-wrap" style={{ gap: 6 }}>
          <M3Chip variant="filter" selected={filter === 'all'} onClick={() => setFilter('all')}>
            全部 ({tasks.length})
          </M3Chip>
          <M3Chip variant="filter" selected={filter === 'active'} onClick={() => setFilter('active')}>
            进行中 ({activeCount})
          </M3Chip>
          <M3Chip variant="filter" selected={filter === 'issues'} onClick={() => setFilter('issues')}>
            异常/暂停 ({issueCount})
          </M3Chip>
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
        <div className="m3-stack" style={{ gap: 10 }}>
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
              <M3Card key={key} variant="outlined" style={{ padding: 14 }}>
                <div className="m3-stack" style={{ gap: 10 }}>
                  <div className="m3-between" style={{ alignItems: 'flex-start', gap: 12, flexWrap: 'wrap' }}>
                    <div className="m3-stack" style={{ gap: 4, minWidth: 0, flex: '1 1 200px' }}>
                      <div className="m3-row-wrap" style={{ gap: 6 }}>
                        <span className="m3-body-md m3-truncate" style={{ fontWeight: 600 }}>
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
                          disabled={Boolean(busyKey)}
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
                          disabled={Boolean(busyKey)}
                          icon={<Icon name="play" size={13} />}
                          onClick={() => void handleRetry(item)}
                        >
                          {item.cacheState === 'paused' && isNovel ? '继续' : '重试'}
                        </M3Button>
                      )}
                    </div>
                  </div>

                  <div className="m3-stack" style={{ gap: 6 }}>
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
                      style={{ width: '100%' }}
                    />
                  </div>

                  {item.cacheError && (
                    <span className="m3-body-xs" style={{ color: 'var(--md-sys-color-error, #b3261e)' }}>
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
