import { useCallback, useEffect, useMemo, useState } from 'react'
import { api, type RssReadHistoryItem } from '../../api'
import { confirmDialog } from '../../ConfirmDialog'
import { Icon } from '../../icons'
import { toast } from '../../Toast'
import {
  M3Button,
  M3Card,
  M3Dialog,
  M3EmptyState,
  M3IconButton,
  M3Spinner,
  M3Tag,
  M3TextField,
} from '../../ui/m3'

export type RssHistoryChange =
  | { type: 'deleted'; record: string }
  | { type: 'cleared' }

type Props = {
  onClose: () => void
  onChanged?: (change: RssHistoryChange) => void
}

function formatTime(ms: number): string {
  if (!ms) return ''
  try {
    return new Date(ms).toLocaleString('zh-CN')
  } catch {
    return ''
  }
}

export function RssHistoryModal({ onClose, onChanged }: Props) {
  const [items, setItems] = useState<RssReadHistoryItem[]>([])
  const [query, setQuery] = useState('')
  const [loading, setLoading] = useState(true)

  const load = useCallback(async () => {
    setLoading(true)
    try {
      setItems(await api.rssHistory())
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '加载阅读历史失败')
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    void load()
  }, [load])

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase()
    if (!q) return items
    return items.filter(item =>
      item.title.toLowerCase().includes(q)
      || (item.sourceName ?? item.origin).toLowerCase().includes(q)
      || item.record.toLowerCase().includes(q),
    )
  }, [items, query])

  const handleDeleteOne = async (item: RssReadHistoryItem) => {
    try {
      await api.deleteRssHistoryItem(item.id)
      setItems(prev => prev.filter(x => x.id !== item.id))
      onChanged?.({ type: 'deleted', record: item.record })
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '删除历史记录失败')
    }
  }

  const handleClear = async () => {
    const confirmed = await confirmDialog({
      title: '清空阅读历史',
      message: '确定清空全部订阅阅读历史吗？文章已读标记将同步清除。',
      confirmLabel: '清空',
      tone: 'danger',
    })
    if (!confirmed) return
    try {
      await api.clearRssHistory()
      setItems([])
      toast.success('已清空阅读历史')
      onChanged?.({ type: 'cleared' })
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '清空历史失败')
    }
  }

  return (
    <M3Dialog
      open
      onClose={onClose}
      size="lg"
      zIndex={2620}
      headline={
        <div className="m3-between m3-wrap m3-gap-2">
          <div className="m3-row">
            <Icon name="history" size={18} />
            <span>订阅阅读历史</span>
            <M3Tag tone="neutral">{items.length}</M3Tag>
          </div>
          <div className="m3-row m3-gap-1-5">
            {items.length > 0 && (
              <M3Button
                size="xs"
                variant="outlined"
                tone="danger"
                icon={<Icon name="trash" size={14} />}
                onClick={() => void handleClear()}
              >
                全部清空
              </M3Button>
            )}
            <M3IconButton size="sm" aria-label="关闭" onClick={onClose}>
              <Icon name="close" size={18} />
            </M3IconButton>
          </div>
        </div>
      }
      actions={
        <M3Button variant="outlined" tone="neutral" onClick={onClose}>
          关闭
        </M3Button>
      }
    >
      <div className="m3-stack">
        <M3TextField
          value={query}
          placeholder="搜索已读标题、订阅源或链接…"
          clearable
          onChange={setQuery}
          icon={<Icon name="search" size={16} />}
        />

        {loading ? (
          <div className="m3-empty-state" style={{ minHeight: 200 }}>
            <M3Spinner size={20} />
          </div>
        ) : filtered.length === 0 ? (
          <M3EmptyState
            icon={<Icon name="history" size={28} />}
            title={
              <div className="m3-stack m3-gap-1">
                <span>暂无阅读记录</span>
                <span className="m3-body-xs m3-muted">已读文章按全局链接去重记录，跨订阅源同步已读状态。</span>
              </div>
            }
          />
        ) : (
          <div className="m3-stack" style={{ gap: 8, maxHeight: '52vh', overflowY: 'auto' }}>
            {filtered.map(item => {
              const safeUrl = /^https?:\/\//i.test(item.record) ? item.record : null
              return (
                <M3Card key={item.id} variant="outlined" style={{ padding: 12 }}>
                  <div className="m3-between" style={{ gap: 10, alignItems: 'flex-start' }}>
                    <div className="m3-stack" style={{ gap: 4, flex: 1, minWidth: 0 }}>
                      <div className="m3-title-sm" style={{ wordBreak: 'break-word' }}>{item.title}</div>
                      <div className="m3-row-wrap m3-body-xs m3-muted">
                        <span>{item.sourceName || item.origin}</span>
                        {item.sort && <M3Tag tone="neutral">{item.sort}</M3Tag>}
                        {item.readTime > 0 && <span>{formatTime(item.readTime)}</span>}
                      </div>
                    </div>
                    <div className="m3-row" style={{ gap: 4, flexShrink: 0 }}>
                      {safeUrl && (
                        <M3IconButton
                          size="sm"
                          title="打开原文链接"
                          aria-label="打开原文链接"
                          onClick={() => window.open(safeUrl, '_blank', 'noopener,noreferrer')}
                        >
                          <Icon name="externalLink" size={15} />
                        </M3IconButton>
                      )}
                      <M3IconButton
                        size="sm"
                        tone="danger"
                        title="删除此记录"
                        aria-label="删除此记录"
                        onClick={() => void handleDeleteOne(item)}
                      >
                        <Icon name="trash" size={15} />
                      </M3IconButton>
                    </div>
                  </div>
                </M3Card>
              )
            })}
          </div>
        )}
      </div>
    </M3Dialog>
  )
}
