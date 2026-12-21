import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { api, NetworkImportPreview, SourceGroupSummary, SourceRecord, SourceSummary, UNGROUPED_SOURCE_GROUP } from '../../api'
import { confirmDialog } from '../../ConfirmDialog'
import { Icon } from '../../icons'
import { NetworkImportModal } from '../../NetworkImportModal'
import { SourceGroupManagerModal } from '../../SourceGroupManagerModal'
import { SourceHealthModal } from '../../SourceHealthModal'
import { SourceLoginModal } from '../../SourceLoginModal'
import { toast } from '../../Toast'
import {
  M3Alert,
  M3Button,
  M3Checkbox,
  M3ChipSet,
  M3DropdownMenu,
  M3FloatingToolbar,
  M3List,
  M3ListItem,
  M3Select,
  M3Switch,
  M3Tag,
  M3TextField,
} from '../../ui/m3'
import { SourceEditor } from './SourceEditor'

type StatusFilter = 'all' | 'enabled' | 'disabled' | 'login'

export default function SourcesPage({
  selected,
  onSelect,
  onSourcesChange,
}: {
  selected: SourceSummary | null
  onSelect: (source: SourceSummary | null) => void
  onSourcesChange: (sources: SourceSummary[]) => void
}) {
  const { t } = useTranslation()
  const [sources, setSources] = useState<SourceSummary[]>([])
  const [groupSummaries, setGroupSummaries] = useState<SourceGroupSummary[]>([])
  const [query, setQuery] = useState('')
  const [groupFilter, setGroupFilter] = useState('')
  const [statusFilter, setStatusFilter] = useState<StatusFilter>('all')
  const [notice, setNotice] = useState('')
  const [importing, setImporting] = useState(false)
  const [isBatchMode, setIsBatchMode] = useState(false)
  const [isCreating, setIsCreating] = useState(false)
  const [listCollapsed, setListCollapsed] = useState(false)
  const [editorDirty, setEditorDirty] = useState(false)
  const [togglingIds, setTogglingIds] = useState<Set<string>>(new Set())
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set())
  const [showHealthModal, setShowHealthModal] = useState(false)
  const [showGroupManager, setShowGroupManager] = useState(false)
  const [busyBatch, setBusyBatch] = useState(false)
  const [loginModalSource, setLoginModalSource] = useState<SourceSummary | null>(null)
  const [showNetworkImport, setShowNetworkImport] = useState(false)
  const importFileInputRef = useRef<HTMLInputElement>(null)
  const [localImportPreview, setLocalImportPreview] = useState<NetworkImportPreview | null>(null)
  const [localImportLabel, setLocalImportLabel] = useState('')
  const selectedIdRef = useRef<string | null>(selected?.id ?? null)
  selectedIdRef.current = selected?.id ?? null

  const load = useCallback(async (selectIdAfterLoad?: string): Promise<SourceSummary[]> => {
    try {
      const values = await api.sources(query)
      setSources(values)
      onSourcesChange(values)
      void api.sourceGroups().then(setGroupSummaries).catch(() => undefined)
      const targetId = selectIdAfterLoad ?? selectedIdRef.current
      if (targetId) {
        const refreshed = values.find(item => item.id === targetId) ?? null
        if (refreshed) {
          onSelect(refreshed)
        } else if (selectIdAfterLoad) {
          onSelect(null)
        }
      }
      return values
    } catch (error) {
      setNotice(error instanceof Error ? error.message : '无法载入书源')
      return []
    }
  }, [onSelect, onSourcesChange, query])

  useEffect(() => {
    const timer = window.setTimeout(() => { void load() }, 180)
    return () => window.clearTimeout(timer)
  }, [load])

  const allGroups = useMemo(() => {
    const set = new Set<string>()
    for (const s of sources) {
      if (s.group && s.group.trim()) set.add(s.group.trim())
    }
    return Array.from(set).sort()
  }, [sources])

  const counts = useMemo(() => {
    let enabled = 0
    let disabled = 0
    let login = 0
    for (const s of sources) {
      if (s.enabled) enabled += 1
      else disabled += 1
      if (s.hasLogin) login += 1
    }
    return { all: sources.length, enabled, disabled, login }
  }, [sources])

  const filteredSources = useMemo(() => {
    return sources.filter(source => {
      if (statusFilter === 'enabled' && !source.enabled) return false
      if (statusFilter === 'disabled' && source.enabled) return false
      if (statusFilter === 'login' && !source.hasLogin) return false

      if (groupFilter) {
        const normalizedGroup = source.group?.trim() ?? ''
        if (groupFilter === UNGROUPED_SOURCE_GROUP && normalizedGroup) return false
        if (groupFilter !== UNGROUPED_SOURCE_GROUP && normalizedGroup !== groupFilter) return false
      }
      if (query) {
        const q = query.toLowerCase()
        return (
          source.name.toLowerCase().includes(q)
          || source.url.toLowerCase().includes(q)
          || (source.group ?? '').toLowerCase().includes(q)
        )
      }
      return true
    })
  }, [sources, statusFilter, groupFilter, query])

  const confirmDiscardIfDirty = async () => {
    if (!editorDirty) return true
    return confirmDialog({
      title: '放弃未保存修改',
      message: '当前书源有未保存的修改，确定放弃吗？',
      confirmLabel: '放弃',
      tone: 'danger',
    })
  }

  const handleSelectSource = async (source: SourceSummary) => {
    if (!isCreating && selected?.id === source.id) return
    if (!(await confirmDiscardIfDirty())) return
    setIsCreating(false)
    onSelect(source)
  }

  const handleStartCreate = async () => {
    if (isCreating) return
    if (!(await confirmDiscardIfDirty())) return
    setIsBatchMode(false)
    setSelectedIds(new Set())
    onSelect(null)
    setIsCreating(true)
  }

  const handleBackToList = async () => {
    if (!(await confirmDiscardIfDirty())) return
    setIsCreating(false)
    onSelect(null)
  }

  const handleInlineToggle = async (source: SourceSummary, nextEnabled: boolean) => {
    if (togglingIds.has(source.id)) return
    setTogglingIds(prev => new Set(prev).add(source.id))
    setSources(prev => prev.map(item => (item.id === source.id ? { ...item, enabled: nextEnabled } : item)))
    if (selected?.id === source.id) {
      onSelect({ ...selected, enabled: nextEnabled })
    }
    try {
      await api.batchSources(nextEnabled ? 'enable' : 'disable', [source.id])
      await load()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '切换状态失败')
      await load()
    } finally {
      setTogglingIds(prev => {
        const next = new Set(prev)
        next.delete(source.id)
        return next
      })
    }
  }

  const toggleSelect = (id: string) => {
    setSelectedIds(prev => {
      const next = new Set(prev)
      if (next.has(id)) next.delete(id)
      else next.add(id)
      return next
    })
  }

  const handleSelectAll = () => setSelectedIds(new Set(filteredSources.map(s => s.id)))
  const handleClearAll = () => setSelectedIds(new Set())
  const handleInvertSelection = () => setSelectedIds(prev => new Set(filteredSources.filter(s => !prev.has(s.id)).map(s => s.id)))

  const handleBatchEnable = async () => {
    if (selectedIds.size === 0) return
    setBusyBatch(true)
    try {
      const resp = await api.batchSources('enable', Array.from(selectedIds))
      toast.success(`已批量启用 ${resp.affected} 个书源`)
      await load()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '启用失败')
    } finally {
      setBusyBatch(false)
    }
  }

  const handleBatchDisable = async () => {
    if (selectedIds.size === 0) return
    setBusyBatch(true)
    try {
      const resp = await api.batchSources('disable', Array.from(selectedIds))
      toast.success(`已批量停用 ${resp.affected} 个书源`)
      await load()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '停用失败')
    } finally {
      setBusyBatch(false)
    }
  }

  const handleBatchDelete = async () => {
    if (selectedIds.size === 0) return
    const selectedSources = sources.filter(s => selectedIds.has(s.id))
    const namesSummary = selectedSources.slice(0, 3).map(s => s.name).join('、') + (selectedSources.length > 3 ? ` 等共 ${selectedSources.length} 项` : '')
    const confirmed = await confirmDialog({
      title: '彻底删除书源',
      message: `确定要彻底删除选中的 ${selectedIds.size} 个书源吗？\n（${namesSummary}）\n删除后不可恢复！`,
      confirmLabel: '彻底删除',
      tone: 'danger',
    })
    if (!confirmed) return
    setBusyBatch(true)
    try {
      const resp = await api.batchSources('delete', Array.from(selectedIds))
      toast.success(`已删除 ${resp.affected} 个书源`)
      setSelectedIds(new Set())
      if (selected && selectedIds.has(selected.id)) onSelect(null)
      await load()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '删除失败')
    } finally {
      setBusyBatch(false)
    }
  }

  const handleBatchExport = async () => {
    if (selectedIds.size === 0) return
    setBusyBatch(true)
    try {
      const exportStrings = await api.exportSources(Array.from(selectedIds))
      const parsedList = exportStrings.map(str => { try { return JSON.parse(str) } catch { return null } }).filter(Boolean)
      const blob = new Blob([JSON.stringify(parsedList, null, 2)], { type: 'application/json' })
      const url = URL.createObjectURL(blob)
      const a = document.createElement('a')
      a.href = url
      a.download = `legado_sources_export_${new Date().toISOString().slice(0, 10)}.json`
      document.body.appendChild(a)
      a.click()
      document.body.removeChild(a)
      URL.revokeObjectURL(url)
      toast.success(`已成功导出 ${parsedList.length} 个书源`)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '导出失败')
    } finally {
      setBusyBatch(false)
    }
  }

  const importSources = async (file: File | undefined) => {
    if (!file) return
    setImporting(true)
    try {
      const rawText = await file.text()
      const result = await api.previewLocalSourceJson(rawText, file.name)
      setLocalImportPreview(result)
      setLocalImportLabel(file.name)
      setShowNetworkImport(true)
    } catch (error) {
      const message = error instanceof Error ? error.message : '书源格式无效'
      toast.error(message)
      setNotice(`导入失败：${message}`)
    } finally {
      setImporting(false)
    }
  }

  const handleCreated = async (created: SourceRecord) => {
    setIsCreating(false)
    await load(created.id)
  }

  const handleDeleted = async () => {
    setIsCreating(false)
    onSelect(null)
    await load()
  }

  const showMobileEditor = Boolean((selected || isCreating) && !isBatchMode)

  return (
    <div className="m3-stack" style={{ gap: 16, paddingBottom: isBatchMode ? 88 : 0 }}>
      <div className="m3-between m3-wrap m3-gap-2-5">
        <div className="m3-row-wrap">
          <h1 className="m3-title-lg m3-desktop-title">{t('header.sourceCenter', '书源')}</h1>
          <M3Tag tone="primary">{counts.enabled}/{counts.all} 启用</M3Tag>
          {allGroups.length > 0 && <M3Tag tone="neutral">{allGroups.length} 分组</M3Tag>}
        </div>

        <div className="m3-row-wrap">
          <M3Button
            size="sm"
            variant="filled"
            icon={<Icon name="plus" size={15} />}
            onClick={handleStartCreate}
          >
            新建
          </M3Button>
          <input
            ref={importFileInputRef}
            type="file"
            accept="application/json,.json,text/plain,.txt,*"
            style={{ display: 'none' }}
            onChange={event => {
              const file = event.target.files?.[0]
              if (file) void importSources(file)
              event.target.value = ''
            }}
          />
          <M3DropdownMenu
            trigger={
              <M3Button size="sm" variant="tonal" loading={importing} icon={<Icon name="upload" size={15} />} endIcon={<Icon name="chevronDown" size={14} />}>
                导入
              </M3Button>
            }
            items={[
              { key: 'json', label: '导入 JSON 文件', icon: <Icon name="upload" size={15} />, onClick: () => importFileInputRef.current?.click() },
              { key: 'net', label: '网络 URL 导入', icon: <Icon name="cloudDownload" size={15} />, onClick: () => setShowNetworkImport(true) },
            ]}
          />
          <M3Button size="sm" variant="outlined" tone="neutral" icon={<Icon name="activity" size={15} />} onClick={() => setShowHealthModal(true)}>
            体检
          </M3Button>
          <M3Button
            size="sm"
            variant={isBatchMode ? 'filled' : 'outlined'}
            tone={isBatchMode ? 'primary' : 'neutral'}
            icon={<Icon name="list" size={15} />}
            onClick={() => {
              setIsBatchMode(prev => !prev)
              setSelectedIds(new Set())
            }}
          >
            {isBatchMode ? '完成' : '批量'}
          </M3Button>
          <M3Button size="sm" variant="outlined" tone="neutral" icon={<Icon name="folder" size={15} />} onClick={() => setShowGroupManager(true)}>
            分组
          </M3Button>
        </div>
      </div>

      <div
        className="m3-sources-layout"
        data-editor-open={showMobileEditor ? 'true' : undefined}
        data-list-collapsed={listCollapsed ? 'true' : undefined}
      >
        <div className="m3-sources-list-pane m3-surface-box m3-stack m3-gap-2-5">
          <M3TextField
            clearable
            density="compact"
            icon={<Icon name="search" size={16} />}
            placeholder="搜索书源名称、域名或分组"
            value={query}
            onChange={setQuery}
          />

          <M3ChipSet
            selection="single"
            selectionRequired
            aria-label="按状态筛选书源"
            items={[
              {
                key: 'all',
                label: `全部 (${counts.all})`,
                variant: 'filter',
                selected: statusFilter === 'all',
                onClick: () => setStatusFilter('all'),
              },
              {
                key: 'enabled',
                label: `启用 (${counts.enabled})`,
                variant: 'filter',
                selected: statusFilter === 'enabled',
                onClick: () => setStatusFilter('enabled'),
              },
              {
                key: 'disabled',
                label: `停用 (${counts.disabled})`,
                variant: 'filter',
                selected: statusFilter === 'disabled',
                onClick: () => setStatusFilter('disabled'),
              },
              ...(counts.login > 0
                ? [{
                    key: 'login',
                    label: `登录 (${counts.login})`,
                    variant: 'filter' as const,
                    selected: statusFilter === 'login',
                    onClick: () => setStatusFilter('login'),
                  }]
                : []),
            ]}
          />

          {allGroups.length > 0 && (
            <M3Select
              aria-label="按分组筛选书源"
              density="compact"
              value={groupFilter}
              onChange={setGroupFilter}
              options={[
                { value: '', label: `全部分组 (${sources.length})` },
                ...allGroups.map(g => ({
                  value: g,
                  label: `${g} (${sources.filter(s => (s.group?.trim() ?? '') === g).length})`,
                })),
                {
                  value: UNGROUPED_SOURCE_GROUP,
                  label: `未分组 (${sources.filter(s => !(s.group?.trim())).length})`,
                },
              ]}
            />
          )}

          {notice && <M3Alert tone="error">{notice}</M3Alert>}

          <div className="m3-sources-list-scroll">
            <M3List>
              {filteredSources.map(source => {
                const isChecked = selectedIds.has(source.id)
                const isCurrent = !isCreating && selected?.id === source.id
                const isToggling = togglingIds.has(source.id)
                return (
                  <M3ListItem
                    key={source.id}
                    rounded
                    clickable
                    active={isChecked || isCurrent}
                    description={source.group || source.url}
                    onClick={() => (isBatchMode ? toggleSelect(source.id) : handleSelectSource(source))}
                    icon={
                      isBatchMode ? (
                        <span onClick={e => e.stopPropagation()}>
                          <M3Checkbox
                            checked={isChecked}
                            aria-label={`选择书源 ${source.name}`}
                            onChange={() => toggleSelect(source.id)}
                          />
                        </span>
                      ) : undefined
                    }
                    endIcon={
                      <span
                        className="m3-row"
                        style={{ gap: 6, alignItems: 'center' }}
                        onClick={e => e.stopPropagation()}
                      >
                        {source.hasLogin && <M3Tag tone="primary" size="xs">登录</M3Tag>}
                        {!isBatchMode && (
                          <span className="m3-source-inline-switch">
                            <M3Switch
                              checked={source.enabled}
                              disabled={isToggling}
                              aria-label={`启用书源 ${source.name}`}
                              onChange={next => void handleInlineToggle(source, next)}
                            />
                          </span>
                        )}
                      </span>
                    }
                  >
                    <span className="m3-truncate m3-block">{source.name}</span>
                  </M3ListItem>
                )
              })}
              {filteredSources.length === 0 && (
                <div className="m3-muted m3-body-sm" style={{ padding: '24px 12px', textAlign: 'center' }}>
                  无匹配书源
                </div>
              )}
            </M3List>
          </div>
        </div>

        <div className="m3-sources-editor-pane">
          <SourceEditor
            key={isCreating ? '__create__' : (selected?.id ?? 'none')}
            selected={selected}
            isCreating={isCreating}
            listCollapsed={listCollapsed}
            onToggleListCollapsed={() => setListCollapsed(v => !v)}
            onSaved={() => void load()}
            onCreated={created => void handleCreated(created)}
            onDeleted={() => void handleDeleted()}
            onOpenLogin={source => setLoginModalSource(source)}
            onBack={handleBackToList}
            onDirtyChange={setEditorDirty}
          />
        </div>
      </div>

      {isBatchMode && (
        <M3FloatingToolbar className="legado-batch-affix" aria-label="书源批量操作工具栏">
          <M3Tag tone="primary" variant="filled">已选 {selectedIds.size} / {filteredSources.length}</M3Tag>
          <M3Button size="xs" variant="text" onClick={handleSelectAll}>全选</M3Button>
          <M3Button size="xs" variant="text" onClick={handleClearAll}>全不选</M3Button>
          <M3Button size="xs" variant="text" onClick={handleInvertSelection}>反选</M3Button>
          <M3Button size="xs" variant="outlined" tone="neutral" disabled={selectedIds.size === 0 || busyBatch} onClick={() => void handleBatchEnable()}>
            批量启用
          </M3Button>
          <M3Button size="xs" variant="outlined" tone="neutral" disabled={selectedIds.size === 0 || busyBatch} onClick={() => void handleBatchDisable()}>
            批量停用
          </M3Button>
          <M3Button size="xs" variant="outlined" tone="neutral" disabled={selectedIds.size === 0 || busyBatch} onClick={() => void handleBatchExport()}>
            导出选中
          </M3Button>
          <M3Button size="xs" variant="tonal" tone="danger" disabled={selectedIds.size === 0 || busyBatch} onClick={() => void handleBatchDelete()}>
            批量删除
          </M3Button>
          <M3Button size="xs" variant="filled" className="m3-batch-toolbar-done" onClick={() => { setIsBatchMode(false); setSelectedIds(new Set()) }}>
            完成
          </M3Button>
        </M3FloatingToolbar>
      )}

      {showHealthModal && (
        <SourceHealthModal
          sources={sources}
          onClose={() => setShowHealthModal(false)}
          onSourcesChange={() => void load()}
          onToast={(msg, type) => {
            if (type === 'error') toast.error(msg)
            else if (type === 'success') toast.success(msg)
            else toast.info(msg)
          }}
        />
      )}

      {showGroupManager && (
        <SourceGroupManagerModal
          groups={groupSummaries}
          onChanged={() => void load()}
          onClose={() => setShowGroupManager(false)}
        />
      )}

      {loginModalSource && (
        <SourceLoginModal
          sourceId={loginModalSource.id}
          sourceName={loginModalSource.name}
          onClose={() => setLoginModalSource(null)}
          onToast={(msg, type) => {
            if (type === 'error') toast.error(msg)
            else if (type === 'success') toast.success(msg)
            else toast.info(msg)
          }}
        />
      )}

      {showNetworkImport && (
        <NetworkImportModal
          groups={allGroups}
          initialPreview={localImportPreview}
          localLabel={localImportLabel}
          onClose={() => { setShowNetworkImport(false); setLocalImportPreview(null); setLocalImportLabel('') }}
          onImported={() => void load()}
          onToast={(msg, type) => {
            if (type === 'error') toast.error(msg)
            else if (type === 'success') toast.success(msg)
            else toast.info(msg)
          }}
        />
      )}
    </div>
  )
}
