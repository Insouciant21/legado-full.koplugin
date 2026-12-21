import { useCallback, useEffect, useMemo, useState } from 'react'
import { api, type RssStarRecord, type SourceGroupSummary } from '../../api'
import { confirmDialog, promptDialog } from '../../ConfirmDialog'
import { Icon } from '../../icons'
import { toast } from '../../Toast'
import {
  M3Button,
  M3Card,
  M3ChipSet,
  M3Dialog,
  M3EmptyState,
  M3IconButton,
  M3Spinner,
  M3Tag,
  M3TextField,
} from '../../ui/m3'
import { RssReaderModal } from './RssReaderModal'

type Props = {
  onClose: () => void
  onChanged?: () => void
}

function formatTime(ms: number): string {
  if (!ms) return ''
  try {
    return new Date(ms).toLocaleString('zh-CN')
  } catch {
    return ''
  }
}

export function RssStarsModal({ onClose, onChanged }: Props) {
  const [stars, setStars] = useState<RssStarRecord[]>([])
  const [groups, setGroups] = useState<SourceGroupSummary[]>([])
  const [activeGroup, setActiveGroup] = useState('')
  const [query, setQuery] = useState('')
  const [loading, setLoading] = useState(true)
  const [readingStar, setReadingStar] = useState<RssStarRecord | null>(null)
  const [editingStar, setEditingStar] = useState<RssStarRecord | null>(null)
  const [editTitle, setEditTitle] = useState('')
  const [editGroup, setEditGroup] = useState('')

  const load = useCallback(async (groupFilter = activeGroup) => {
    setLoading(true)
    try {
      const [starList, groupList] = await Promise.all([
        api.rssStars(groupFilter ? { group: groupFilter } : undefined),
        api.rssStarGroups(),
      ])
      setStars(starList)
      setGroups(groupList)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '加载订阅收藏失败')
    } finally {
      setLoading(false)
    }
  }, [activeGroup])

  useEffect(() => {
    void load(activeGroup)
  }, [activeGroup, load])

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase()
    if (!q) return stars
    return stars.filter(item =>
      item.title.toLowerCase().includes(q)
      || (item.sourceName ?? item.origin).toLowerCase().includes(q)
      || item.sort.toLowerCase().includes(q),
    )
  }, [query, stars])

  const handleDelete = async (star: RssStarRecord) => {
    try {
      await api.deleteRssStar(star.id)
      toast.success('已删除收藏')
      await load()
      onChanged?.()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '删除收藏失败')
    }
  }

  const handleClearAll = async () => {
    const confirmed = await confirmDialog({
      title: '清空全部收藏',
      message: '确定清空全部订阅收藏吗？此操作不可撤销。',
      confirmLabel: '清空',
      tone: 'danger',
    })
    if (!confirmed) return
    try {
      await api.clearRssStars()
      toast.success('收藏已清空')
      setActiveGroup('')
      await load('')
      onChanged?.()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '清空失败')
    }
  }

  const handleRenameGroup = async (groupName: string) => {
    const raw = await promptDialog({
      title: '重命名收藏分组',
      message: `重命名收藏分组「${groupName}」为：`,
      label: '新分组名称',
      defaultValue: groupName,
      confirmLabel: '重命名',
    })
    const next = raw?.trim()
    if (!next || next === groupName) return
    try {
      await api.renameRssStarGroup(groupName, next)
      toast.success('分组已重命名')
      if (activeGroup === groupName) setActiveGroup(next)
      await load(activeGroup === groupName ? next : activeGroup)
      onChanged?.()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '重命名分组失败')
    }
  }

  const handleDeleteGroup = async (groupName: string) => {
    const confirmed = await confirmDialog({
      title: '删除收藏分组',
      message: `删除收藏分组「${groupName}」下的所有收藏文章吗？`,
      confirmLabel: '删除',
      tone: 'danger',
    })
    if (!confirmed) return
    try {
      await api.deleteRssStarGroup(groupName)
      toast.success(`已删除分组「${groupName}」`)
      if (activeGroup === groupName) setActiveGroup('')
      await load('')
      onChanged?.()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '删除分组失败')
    }
  }

  const handleSaveEdit = async () => {
    if (!editingStar) return
    try {
      await api.updateRssStar(editingStar.id, {
        title: editTitle.trim() || editingStar.title,
        group: editGroup.trim() || '默认分组',
      })
      toast.success('已更新收藏')
      setEditingStar(null)
      await load()
      onChanged?.()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '更新收藏失败')
    }
  }

  return (
    <>
      <M3Dialog
        open
        onClose={onClose}
        size="lg"
        zIndex={2620}
        headline={
          <div className="m3-between m3-wrap m3-gap-2">
            <div className="m3-row">
              <Icon name="star" size={18} />
              <span>订阅收藏夹</span>
              <M3Tag tone="primary">{stars.length}</M3Tag>
            </div>
            <div className="m3-row m3-gap-1-5">
              <M3Button
                size="xs"
                variant="outlined"
                tone="neutral"
                icon={<Icon name="download" size={14} />}
                onClick={() => { window.location.href = api.rssStarsExportUrl() }}
              >
                导出 rssStar.json
              </M3Button>
              {stars.length > 0 && (
                <M3Button
                  size="xs"
                  variant="outlined"
                  tone="danger"
                  icon={<Icon name="trash" size={14} />}
                  onClick={() => void handleClearAll()}
                >
                  清空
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
            placeholder="搜索收藏标题、来源或分类…"
            clearable
            onChange={setQuery}
            icon={<Icon name="search" size={16} />}
          />

          <M3ChipSet
            selection="single"
            selectionRequired
            aria-label="收藏分组筛选"
            items={[
              {
                key: '__all__',
                label: '全部分组',
                variant: 'filter',
                selected: activeGroup === '',
                onClick: () => setActiveGroup(''),
              },
              ...groups.map(group => ({
                key: group.name,
                label: `${group.name} (${group.sourceCount})`,
                variant: 'filter' as const,
                selected: activeGroup === group.name,
                onClick: () => setActiveGroup(group.name),
              })),
            ]}
          />

          {activeGroup && (
            <div className="m3-row">
              <span className="m3-body-xs m3-muted">当前分组：{activeGroup}</span>
              <M3Button size="xs" variant="text" onClick={() => void handleRenameGroup(activeGroup)}>
                重命名分组
              </M3Button>
              <M3Button size="xs" variant="text" tone="danger" onClick={() => void handleDeleteGroup(activeGroup)}>
                删除该组收藏
              </M3Button>
            </div>
          )}

          {loading ? (
            <div className="m3-empty-state" style={{ minHeight: 200 }}>
              <M3Spinner size={20} />
            </div>
          ) : filtered.length === 0 ? (
            <M3EmptyState
              icon={<Icon name="star" size={28} />}
              title={
                <div className="m3-stack m3-gap-1">
                  <span>暂无订阅收藏</span>
                  <span className="m3-body-xs m3-muted">在订阅文章阅读器点击“加入收藏”后，会保存在这里，并支持 Android rssStar.json 备份导出。</span>
                </div>
              }
            />
          ) : (
            <div className="m3-stack" style={{ gap: 8, maxHeight: '52vh', overflowY: 'auto' }}>
              {filtered.map(star => (
                <M3Card key={star.id} variant="outlined" style={{ padding: 12 }}>
                  <div className="m3-between" style={{ gap: 10, alignItems: 'flex-start' }}>
                    <div
                      className="m3-stack"
                      style={{ gap: 4, flex: 1, minWidth: 0, cursor: 'pointer' }}
                      onClick={() => setReadingStar(star)}
                    >
                      <div className="m3-title-sm" style={{ wordBreak: 'break-word' }}>{star.title}</div>
                      <div className="m3-row-wrap m3-body-xs m3-muted">
                        <M3Tag tone="neutral">{star.group}</M3Tag>
                        <span>{star.sourceName || star.origin}</span>
                        {star.pubDate && <span>{star.pubDate}</span>}
                        {star.starTime > 0 && <span>收藏于 {formatTime(star.starTime)}</span>}
                      </div>
                    </div>
                    <div className="m3-row" style={{ gap: 4, flexShrink: 0 }}>
                      <M3IconButton
                        size="sm"
                        title="编辑收藏"
                        aria-label="编辑收藏"
                        onClick={() => {
                          setEditingStar(star)
                          setEditTitle(star.title)
                          setEditGroup(star.group)
                        }}
                      >
                        <Icon name="edit" size={16} />
                      </M3IconButton>
                      <M3IconButton
                        size="sm"
                        tone="danger"
                        title="删除收藏"
                        aria-label="删除收藏"
                        onClick={() => void handleDelete(star)}
                      >
                        <Icon name="trash" size={16} />
                      </M3IconButton>
                    </div>
                  </div>
                </M3Card>
              ))}
            </div>
          )}
        </div>
      </M3Dialog>

      {editingStar && (
        <M3Dialog
          open
          onClose={() => setEditingStar(null)}
          size="sm"
          zIndex={2690}
          headline="编辑收藏条目"
          actions={
            <>
              <M3Button variant="outlined" tone="neutral" onClick={() => setEditingStar(null)}>
                取消
              </M3Button>
              <M3Button variant="filled" onClick={() => void handleSaveEdit()}>
                保存
              </M3Button>
            </>
          }
        >
          <div className="m3-stack">
            <M3TextField label="标题" value={editTitle} onChange={setEditTitle} />
            <M3TextField label="分组" value={editGroup} onChange={setEditGroup} />
          </div>
        </M3Dialog>
      )}

      {readingStar && (
        <RssReaderModal
          sourceId={readingStar.sourceId ?? ''}
          starId={readingStar.id}
          titleHint={readingStar.title}
          onClose={() => setReadingStar(null)}
          onStarChanged={() => {
            void load()
            onChanged?.()
          }}
        />
      )}
    </>
  )
}
