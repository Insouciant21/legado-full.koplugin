import { useCallback, useEffect, useMemo, useState } from 'react'
import {
  api,
  type BookshelfItem,
  type BookshelfRefreshStatus,
  type KindleAutoPublishStatus,
} from './api'
import { Icon } from './icons'
import { M3Button, M3Tag, type M3TagTone } from './ui/m3'

type AutomationCenterProps = {
  items: BookshelfItem[]
  refreshStatus: BookshelfRefreshStatus | null
  caching: boolean
  onOpenBook: (item: BookshelfItem) => void
  onOpenTasks: () => void
}

function autoStatusLabel(status: KindleAutoPublishStatus | null): { text: string; tone: M3TagTone } | null {
  if (!status || !status.enabled || status.state === 'disabled') return null
  if (status.state === 'publishing') {
    return { text: status.current_book_title ? `上架中 · ${status.current_book_title}` : '正在上架 Kindle', tone: 'primary' }
  }
  if (status.state === 'caching') {
    return { text: `等待缓存 · ${status.blockers.length} 本`, tone: 'primary' }
  }
  if (status.state === 'waiting') {
    return { text: status.current_book_title ? `待上架 · ${status.current_book_title}` : '等待上架', tone: 'primary' }
  }
  if (status.state === 'blocked' || status.state === 'failed') {
    return { text: status.state === 'blocked' ? '自动上架阻塞' : '自动上架失败', tone: 'error' }
  }
  return null
}

export function AutomationCenter({
  items,
  refreshStatus,
  caching: _caching,
  onOpenBook,
  onOpenTasks,
}: AutomationCenterProps) {
  const [autoStatus, setAutoStatus] = useState<KindleAutoPublishStatus | null>(null)

  const loadKindle = useCallback(async () => {
    await api.kindleAutoPublishStatus().then(setAutoStatus).catch(() => undefined)
  }, [])

  useEffect(() => {
    void loadKindle()
    const timer = window.setInterval(() => void loadKindle(), 5000)
    return () => window.clearInterval(timer)
  }, [loadKindle])

  const cacheTasks = useMemo(() => items.filter(item => item.cacheState === 'pending' || item.cacheState === 'caching'), [items])
  const problemItems = useMemo(
    () => items.filter(item => item.cacheState === 'failed' || item.cacheState === 'paused' || item.updateError),
    [items],
  )
  const refreshActive = refreshStatus?.state === 'running'
  const kindleBadge = autoStatusLabel(autoStatus)

  const hasActivity =
    cacheTasks.length > 0 ||
    problemItems.length > 0 ||
    refreshActive ||
    Boolean(kindleBadge)

  if (!hasActivity) return null

  return (
    <div className="m3-surface-box m3-stack" style={{ gap: 10 }} aria-label="后台任务">
      <div className="m3-between" style={{ flexWrap: 'wrap', gap: 8 }}>
        <div className="m3-row-wrap" style={{ gap: 8 }}>
          {cacheTasks.length > 0 && (
            <M3Button
              size="xs"
              variant="tonal"
              icon={<Icon name="cloudDownload" size={14} />}
              onClick={() => onOpenBook(cacheTasks[0])}
            >
              缓存中 {cacheTasks.length} 本 · {cacheTasks[0].name} ({cacheTasks[0].cachedChapters}/{cacheTasks[0].totalChapters || '?'})
            </M3Button>
          )}
          {refreshActive && (
            <M3Tag tone="primary" icon={<Icon name="refresh" size={12} className="spin" />}>
              目录刷新 {refreshStatus?.completed ?? 0}/{refreshStatus?.total ?? 0}
            </M3Tag>
          )}
          {kindleBadge && <M3Tag tone={kindleBadge.tone}>{kindleBadge.text}</M3Tag>}
        </div>

        {kindleBadge && (
          <M3Button
            size="xs"
            variant="text"
            endIcon={<Icon name="arrowRight" size={14} />}
            onClick={onOpenTasks}
          >
            设备与任务
          </M3Button>
        )}
      </div>

      {problemItems.length > 0 && (
        <div className="m3-row-wrap" style={{ gap: 6 }}>
          <M3Tag tone="error" icon={<Icon name="alert" size={12} />}>
            {problemItems.length} 本异常
          </M3Tag>
          {problemItems.slice(0, 4).map(item => (
            <M3Button
              key={`${item.sourceId}\u0000${item.bookUrl}`}
              size="xs"
              variant="outlined"
              tone="neutral"
              onClick={() => onOpenBook(item)}
            >
              {item.name}
            </M3Button>
          ))}
          {problemItems.length > 4 && (
            <span className="m3-body-xs m3-muted">+{problemItems.length - 4}</span>
          )}
        </div>
      )}
    </div>
  )
}
