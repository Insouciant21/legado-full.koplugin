import { useCallback, useEffect, useMemo, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { api, SourceGroupSummary, UNGROUPED_SOURCE_GROUP } from './api'
import { confirmDialog } from './ConfirmDialog'
import { i18n } from './i18n'
import { Icon } from './icons'
import { toast } from './Toast'
import {
  M3Avatar,
  M3Button,
  M3Card,
  M3Checkbox,
  M3Dialog,
  M3Divider,
  M3IconButton,
  M3List,
  M3ListItem,
  M3Select,
  M3Tag,
  M3TextField,
} from './ui/m3'

export const NEW_GROUP_OPTION = '__new__'

export function resolveTargetGroup(target: string, newGroupName: string): string | null {
  const name = (target === NEW_GROUP_OPTION ? newGroupName : target).trim()
  if (!name || name.toLowerCase() === UNGROUPED_SOURCE_GROUP.toLowerCase()) return null
  return name
}

export function groupDeleteConfirmMessage(
  group: SourceGroupSummary,
  t: (key: string, options?: any) => string = (k, opt) => String(i18n.t(k, opt as any)),
): string {
  return t('source.deleteGroupConfirm', {
    name: group.name,
    count: group.sourceCount,
    defaultValue: `删除分组「${group.name}」？\n组内 ${group.sourceCount} 个书源不会被删除，只会变成「未分组」。`,
  })
}

export function groupInitial(name: string): string {
  const trimmed = name.trim()
  return trimmed ? (Array.from(trimmed)[0]?.toUpperCase() ?? '') : ''
}

type GroupItem = { id: string; name: string; url: string; group?: string | null; enabled: boolean }

interface SourceGroupManagerModalProps {
  mode?: 'book' | 'rss'
  groups: SourceGroupSummary[]
  onChanged: () => void | Promise<void>
  onClose: () => void
}

export function SourceGroupManagerModal({ mode = 'book', groups, onChanged, onClose }: SourceGroupManagerModalProps) {
  const { t } = useTranslation()
  const isRss = mode === 'rss'
  const itemLabel = isRss ? '订阅源' : '书源'
  const [localGroups, setLocalGroups] = useState<SourceGroupSummary[]>(groups)
  const [sources, setSources] = useState<GroupItem[]>([])
  const [query, setQuery] = useState('')
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set())
  const [target, setTarget] = useState('')
  const [newGroupName, setNewGroupName] = useState('')
  const [editingGroup, setEditingGroup] = useState<string | null>(null)
  const [editingName, setEditingName] = useState('')
  const [busy, setBusy] = useState(false)

  const reload = useCallback(async () => {
    if (isRss) {
      const [nextGroups, nextSources] = await Promise.all([api.rssSourceGroups(), api.rssSources()])
      setLocalGroups(nextGroups)
      setSources(nextSources.map(s => ({ id: s.id, name: s.sourceName, url: s.sourceUrl, group: s.group, enabled: s.enabled })))
    } else {
      const [nextGroups, nextSources] = await Promise.all([api.sourceGroups(), api.sources()])
      setLocalGroups(nextGroups)
      setSources(nextSources.map(s => ({ id: s.id, name: s.name, url: s.url, group: s.group, enabled: s.enabled })))
    }
  }, [isRss])

  useEffect(() => {
    void reload().catch(error => toast.error(error instanceof Error ? error.message : t('source.loadGroupsFailed', '无法载入分组信息')))
  }, [reload, t])

  const visibleSources = useMemo(() => {
    const q = query.trim().toLowerCase()
    const matched = q
      ? sources.filter(source =>
          source.name.toLowerCase().includes(q)
          || source.url.toLowerCase().includes(q)
          || (source.group ?? '').toLowerCase().includes(q))
      : sources
    return [...matched].sort((a, b) => {
      const aGrouped = a.group ? 1 : 0
      const bGrouped = b.group ? 1 : 0
      if (aGrouped !== bGrouped) return aGrouped - bGrouped
      return a.name.localeCompare(b.name, 'zh-Hans-CN')
    })
  }, [sources, query])

  const toggleSelect = (id: string) => {
    setSelectedIds(prev => {
      const next = new Set(prev)
      if (next.has(id)) next.delete(id)
      else next.add(id)
      return next
    })
  }

  const selectAllVisible = () => setSelectedIds(new Set(visibleSources.map(source => source.id)))
  const clearSelection = () => setSelectedIds(new Set())
  const invertSelection = () => setSelectedIds(prev => new Set(visibleSources.filter(s => !prev.has(s.id)).map(s => s.id)))

  const applyGroup = async (group: string | null) => {
    if (selectedIds.size === 0) {
      toast.info(`请先勾选要归类的${itemLabel}`)
      return
    }
    setBusy(true)
    try {
      const resp = isRss
        ? await api.batchRssSources({ action: 'set_group', ids: Array.from(selectedIds), group: group ?? undefined })
        : await api.batchSources('set_group', Array.from(selectedIds), group ?? undefined)
      toast.success(`已更新 ${resp.affected} 个${itemLabel}的分组`)
      setSelectedIds(new Set())
      if (target === NEW_GROUP_OPTION && group) setTarget(group)
      setNewGroupName('')
      await reload()
      await onChanged()
    } catch (error) {
      toast.error(error instanceof Error ? error.message : '修改分组失败')
    } finally {
      setBusy(false)
    }
  }

  const handleAddToGroup = () => {
    const rawName = (target === NEW_GROUP_OPTION ? newGroupName : target).trim()
    if (rawName.toLowerCase() === UNGROUPED_SOURCE_GROUP.toLowerCase()) {
      toast.error(`不能使用系统保留字「${UNGROUPED_SOURCE_GROUP}」作为分组名称`)
      return
    }
    const group = resolveTargetGroup(target, newGroupName)
    if (!group) {
      toast.info('请选择目标分组，或填写新分组名称')
      return
    }
    void applyGroup(group)
  }

  const handleRename = async (group: SourceGroupSummary) => {
    const next = editingName.trim()
    if (!next || next === group.name) {
      setEditingGroup(null)
      return
    }
    if (next.toLowerCase() === UNGROUPED_SOURCE_GROUP.toLowerCase()) {
      toast.error(`不能使用系统保留字「${UNGROUPED_SOURCE_GROUP}」作为分组名称`)
      return
    }
    setBusy(true)
    try {
      const resp = isRss
        ? await api.renameRssSourceGroup(group.name, next)
        : await api.renameSourceGroup(group.name, next)
      toast.success(resp.message)
      if (target === group.name) setTarget(next)
      setEditingGroup(null)
      await reload()
      await onChanged()
    } catch (error) {
      toast.error(error instanceof Error ? error.message : '重命名分组失败')
    } finally {
      setBusy(false)
    }
  }

  const handleDelete = async (group: SourceGroupSummary) => {
    const confirmed = await confirmDialog({
      title: '删除分组',
      message: groupDeleteConfirmMessage(group, t),
      confirmLabel: '删除',
      tone: 'danger',
    })
    if (!confirmed) return
    setBusy(true)
    try {
      const resp = isRss
        ? await api.deleteRssSourceGroup(group.name)
        : await api.clearSourceGroup(group.name)
      toast.success(resp.message)
      if (target === group.name) setTarget('')
      await reload()
      await onChanged()
    } catch (error) {
      toast.error(error instanceof Error ? error.message : '删除分组失败')
    } finally {
      setBusy(false)
    }
  }

  const ungroupedCount = sources.filter(source => !source.group).length

  return (
    <M3Dialog
      open
      onClose={onClose}
      size="xl"
      zIndex={2600}
      headline={
        <div className="m3-between m3-wrap m3-gap-2">
          <span>{t('source.groupManage', '书源分组')}</span>
          <div className="m3-row m3-gap-1-5">
            <M3Tag tone="primary">{localGroups.length} 分组</M3Tag>
            <M3Tag tone="neutral">{sources.length} 书源</M3Tag>
            {ungroupedCount > 0 && <M3Tag tone="warning">{ungroupedCount} 未分组</M3Tag>}
            <M3IconButton size="sm" onClick={onClose} aria-label="关闭">
              <Icon name="close" size={18} />
            </M3IconButton>
          </div>
        </div>
      }
      actions={
        <>
          <span className="m3-body-xs m3-muted" style={{ marginRight: 'auto' }}>
            {selectedIds.size > 0 ? `已选 ${selectedIds.size} 个` : ''}
          </span>
          <M3Button variant="filled" onClick={onClose}>{t('common.done', '完成')}</M3Button>
        </>
      }
    >
      <div className="m3-stack m3-gap-4">
        <div className="m3-stack m3-gap-2">
          <div className="m3-row m3-gap-1-5">
            <Icon name="folder" size={16} />
            <span className="m3-title-sm">已有分组</span>
          </div>

          {localGroups.length === 0 ? (
            <div className="m3-surface-box m3-body-sm m3-muted" style={{ textAlign: 'center' }}>
              暂无分组
            </div>
          ) : (
            <div className="m3-stack m3-gap-1-5">
              {localGroups.map(group => (
                <M3Card key={group.name} variant="outlined" style={{ padding: '8px 12px' }}>
                  {editingGroup === group.name ? (
                    <div className="m3-row">
                      <M3Avatar>{groupInitial(group.name)}</M3Avatar>
                      <M3TextField
                        style={{ flex: 1 }}
                        value={editingName}
                        onChange={setEditingName}
                        autoFocus
                        onKeyDown={event => {
                          if (event.key === 'Enter') void handleRename(group)
                          if (event.key === 'Escape') setEditingGroup(null)
                        }}
                      />
                      <M3IconButton size="sm" tone="primary" disabled={busy} onClick={() => void handleRename(group)} title="保存">
                        <Icon name="check" size={16} />
                      </M3IconButton>
                      <M3IconButton size="sm" onClick={() => setEditingGroup(null)} title="取消">
                        <Icon name="close" size={16} />
                      </M3IconButton>
                    </div>
                  ) : (
                    <div className="m3-between">
                      <div className="m3-row m3-gap-2-5">
                        <M3Avatar size={32} style={{ fontSize: '0.85rem' }}>
                          {groupInitial(group.name)}
                        </M3Avatar>
                        <span className="m3-title-sm m3-truncate">{group.name}</span>
                        <M3Tag tone="neutral" size="xs">{group.sourceCount} 个</M3Tag>
                        <M3Tag tone="success" size="xs">启用 {group.enabledCount}</M3Tag>
                      </div>
                      <div className="m3-row m3-gap-0-5">
                        <M3IconButton
                          size="sm"
                          disabled={busy}
                          onClick={() => { setEditingGroup(group.name); setEditingName(group.name) }}
                          title="重命名"
                        >
                          <Icon name="edit" size={15} />
                        </M3IconButton>
                        <M3IconButton size="sm" tone="danger" disabled={busy} onClick={() => void handleDelete(group)} title="删除分组">
                          <Icon name="trash" size={15} />
                        </M3IconButton>
                      </div>
                    </div>
                  )}
                </M3Card>
              ))}
            </div>
          )}
        </div>

        <M3Divider />

        <div className="m3-stack m3-gap-2-5">
          <div className="m3-row m3-gap-1-5">
            <Icon name="list" size={16} />
            <span className="m3-title-sm">归类书源</span>
          </div>

          <div className="m3-row-wrap" style={{ alignItems: 'flex-end', gap: 10 }}>
            <M3Select
              label="目标分组"
              placeholder="请选择…"
              value={target}
              onChange={setTarget}
              style={{ minWidth: 180, flex: 1 }}
              options={[
                ...localGroups.map(group => ({ value: group.name, label: group.name })),
                { value: NEW_GROUP_OPTION, label: '+ 新建分组…' },
              ]}
            />
            {target === NEW_GROUP_OPTION && (
              <M3TextField
                label="新分组名称"
                value={newGroupName}
                placeholder="新分组名称"
                onChange={setNewGroupName}
                style={{ minWidth: 160, flex: 1 }}
              />
            )}
            <div className="m3-row">
              <M3Button size="sm" variant="filled" disabled={busy} onClick={handleAddToGroup}>
                加入分组
              </M3Button>
              <M3Button size="sm" variant="outlined" tone="neutral" disabled={busy} onClick={() => void applyGroup(null)}>
                移出分组
              </M3Button>
            </div>
          </div>

          <div className="m3-between m3-wrap m3-gap-2">
            <M3TextField
              clearable
              icon={<Icon name="search" size={15} />}
              placeholder="筛选书源（名称 / 地址 / 分组）"
              value={query}
              onChange={setQuery}
              style={{ flex: 1, minWidth: 200 }}
            />
            <div className="m3-row-wrap m3-gap-1">
              <span className="m3-body-xs m3-muted">
                已选 {selectedIds.size} / {visibleSources.length}
              </span>
              <M3Button size="xs" variant="text" onClick={selectAllVisible}>全选</M3Button>
              <M3Button size="xs" variant="text" onClick={clearSelection}>全不选</M3Button>
              <M3Button size="xs" variant="text" onClick={invertSelection}>反选</M3Button>
            </div>
          </div>

          <div style={{ maxHeight: 280, overflowY: 'auto' }}>
            <M3List>
              {visibleSources.map(source => {
                const checked = selectedIds.has(source.id)
                return (
                  <M3ListItem
                    key={source.id}
                    rounded
                    clickable
                    active={checked}
                    onClick={() => toggleSelect(source.id)}
                    icon={
                      <span onClick={e => e.stopPropagation()}>
                        <M3Checkbox
                          checked={checked}
                          aria-label={`选择${itemLabel} ${source.name}`}
                          onChange={() => toggleSelect(source.id)}
                        />
                      </span>
                    }
                    endIcon={
                      <span className="m3-row m3-gap-1-5">
                        {!source.enabled && <M3Tag tone="neutral" size="xs">已停用</M3Tag>}
                        <M3Tag tone={source.group ? 'primary' : 'warning'} size="xs">
                          {source.group || '未分组'}
                        </M3Tag>
                      </span>
                    }
                  >
                    <span className="m3-truncate m3-block">{source.name}</span>
                  </M3ListItem>
                )
              })}
              {visibleSources.length === 0 && (
                <div className="m3-body-sm m3-muted" style={{ textAlign: 'center', padding: '20px 0' }}>
                  没有匹配的书源
                </div>
              )}
            </M3List>
          </div>
        </div>
      </div>
    </M3Dialog>
  )
}
