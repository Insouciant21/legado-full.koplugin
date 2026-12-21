import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import {
  api,
  type NetworkImportPreview,
  type RssBatchAction,
  type RssSourceDetail,
  type RssSourceSummary,
  type SourceGroupSummary,
  splitSourceGroups,
  UNGROUPED_SOURCE_GROUP,
} from '../../api'
import { confirmDialog, promptDialog } from '../../ConfirmDialog'
import { Icon } from '../../icons'
import { NetworkImportModal } from '../../NetworkImportModal'
import { SourceGroupManagerModal } from '../../SourceGroupManagerModal'
import { SourceLoginModal } from '../../SourceLoginModal'
import { toast } from '../../Toast'
import {
  M3Alert,
  M3Button,
  M3Checkbox,
  M3DropdownMenu,
  M3EmptyState,
  M3FloatingToolbar,
  M3Select,
  M3Spinner,
  M3Switch,
  M3Tag,
  M3TextField,
} from '../../ui/m3'
import { RssSourceEditor } from './RssSourceEditor'

type Props = {
  selectedId?: string | null
  onSelectId?: (id: string | null) => void
}

type StatusFilter = 'all' | 'enabled' | 'disabled' | 'login'

export default function RssSourcesPanel({ selectedId, onSelectId }: Props) {
  const [sources, setSources] = useState<RssSourceSummary[]>([])
  const [groups, setGroups] = useState<SourceGroupSummary[]>([])
  const [loading, setLoading] = useState(true)
  const [query, setQuery] = useState('')
  const [groupFilter, setGroupFilter] = useState('')
  const [statusFilter, setStatusFilter] = useState<StatusFilter>('all')
  const [activeId, setActiveId] = useState<string | null>(selectedId ?? null)
  const [activeDetail, setActiveDetail] = useState<RssSourceDetail | null>(null)
  const [detailLoading, setDetailLoading] = useState(false)
  const [detailError, setDetailError] = useState('')
  const [isCreating, setIsCreating] = useState(false)
  const [editorDirty, setEditorDirty] = useState(false)
  const [listCollapsed, setListCollapsed] = useState(false)
  const [togglingIds, setTogglingIds] = useState<Set<string>>(new Set())
  const [isBatchMode, setIsBatchMode] = useState(false)
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set())
  const [busyBatch, setBusyBatch] = useState(false)
  const [isDesktop, setIsDesktop] = useState(() =>
    typeof window !== 'undefined' ? window.matchMedia('(min-width: 840px)').matches : true,
  )
  const [showNetworkImport, setShowNetworkImport] = useState(false)
  const [localPreview, setLocalPreview] = useState<NetworkImportPreview | null>(null)
  const [localLabel, setLocalLabel] = useState('')
  const [showGroupManager, setShowGroupManager] = useState(false)
  const [loginSource, setLoginSource] = useState<RssSourceSummary | null>(null)
  const fileInputRef = useRef<HTMLInputElement>(null)
  const detailReqSeqRef = useRef(0)
  const editorDirtyRef = useRef(false)
  editorDirtyRef.current = editorDirty

  useEffect(() => {
    if (typeof window === 'undefined') return
    const mq = window.matchMedia('(min-width: 840px)')
    const sync = () => setIsDesktop(mq.matches)
    sync()
    mq.addEventListener('change', sync)
    return () => mq.removeEventListener('change', sync)
  }, [])

  const loadList = useCallback(async (keepId?: string | null) => {
    setLoading(true)
    try {
      const [list, groupList] = await Promise.all([api.rssSources(), api.rssSourceGroups()])
      setSources(list)
      setGroups(groupList)
      const desired = keepId ?? activeId
      if (desired && list.some(item => item.id === desired)) {
        setActiveId(desired)
      }
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '加载订阅源失败')
    } finally {
      setLoading(false)
    }
  }, [activeId])

  useEffect(() => {
    void loadList(selectedId)
  }, [loadList, selectedId])

  const loadDetail = useCallback(async (id: string) => {
    const seq = ++detailReqSeqRef.current
    setDetailLoading(true)
    setDetailError('')
    try {
      const detail = await api.rssSource(id)
      if (seq !== detailReqSeqRef.current) return
      setActiveDetail(detail)
    } catch (err) {
      if (seq !== detailReqSeqRef.current) return
      setActiveDetail(null)
      setDetailError(err instanceof Error ? err.message : '读取订阅源详情失败')
    } finally {
      if (seq === detailReqSeqRef.current) setDetailLoading(false)
    }
  }, [])

  useEffect(() => {
    if (isCreating) {
      detailReqSeqRef.current += 1
      setActiveDetail(null)
      setDetailLoading(false)
      setDetailError('')
      return
    }
    if (!activeId) {
      detailReqSeqRef.current += 1
      setActiveDetail(null)
      setDetailLoading(false)
      setDetailError('')
      return
    }
    setActiveDetail(null)
    void loadDetail(activeId)
  }, [activeId, isCreating, loadDetail])

  const ungroupedCount = useMemo(
    () => sources.filter(item => splitSourceGroups(item.group).length === 0).length,
    [sources],
  )

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase()
    return sources.filter(item => {
      if (statusFilter === 'enabled' && !item.enabled) return false
      if (statusFilter === 'disabled' && item.enabled) return false
      if (statusFilter === 'login' && !item.hasLogin) return false
      if (groupFilter === UNGROUPED_SOURCE_GROUP) {
        if (splitSourceGroups(item.group).length > 0) return false
      } else if (groupFilter) {
        const tokens = splitSourceGroups(item.group)
        if (!tokens.some(token => token.toLowerCase() === groupFilter.toLowerCase())) return false
      }
      if (!q) return true
      return (
        item.sourceName.toLowerCase().includes(q)
        || item.sourceUrl.toLowerCase().includes(q)
        || (item.group ?? '').toLowerCase().includes(q)
      )
    })
  }, [groupFilter, query, sources, statusFilter])

  const selectItem = async (item: RssSourceSummary) => {
    if (item.id === activeId && !isCreating) return
    if (editorDirty) {
      const confirmed = await confirmDialog({
        title: '放弃未保存更改',
        message: '当前编辑尚未保存，确定切换订阅源吗？',
        confirmLabel: '放弃并切换',
        tone: 'danger',
      })
      if (!confirmed) return
    }
    setEditorDirty(false)
    setIsCreating(false)
    setActiveDetail(null)
    setDetailError('')
    setActiveId(item.id)
    onSelectId?.(item.id)
  }

  const handleToggleEnabled = async (item: RssSourceSummary, enabled: boolean) => {
    if (editorDirtyRef.current && activeId === item.id) {
      toast.warning('当前正在编辑该订阅源，请先保存或放弃更改后再切换启停')
      return
    }
    setTogglingIds(prev => new Set(prev).add(item.id))
    try {
      const updated = await api.toggleRssSourceEnabled(item.id, enabled)
      setSources(prev => prev.map(s => (s.id === item.id ? { ...s, enabled: updated.enabled, version: updated.version } : s)))
      if (activeDetail?.id === item.id && !editorDirtyRef.current) {
        setActiveDetail(updated)
      }
      toast.success(`${item.sourceName} 已${enabled ? '启用' : '禁用'}`)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '更新状态失败')
    } finally {
      setTogglingIds(prev => {
        const next = new Set(prev)
        next.delete(item.id)
        return next
      })
    }
  }

  const handleLocalImport = async (file?: File | null) => {
    if (!file) return
    try {
      const content = await file.text()
      const preview = await api.previewRssLocalJson(content, file.name)
      setLocalLabel(file.name)
      setLocalPreview(preview)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '解析订阅源 JSON 失败')
    } finally {
      if (fileInputRef.current) fileInputRef.current.value = ''
    }
  }

  const visibleSelectedCount = useMemo(
    () => filtered.reduce((acc, item) => acc + (selectedIds.has(item.id) ? 1 : 0), 0),
    [filtered, selectedIds],
  )
  const hiddenSelectedCount = Math.max(0, selectedIds.size - visibleSelectedCount)

  const handleBatchAction = async (action: RssBatchAction) => {
    const ids = Array.from(selectedIds)
    if (ids.length === 0) {
      toast.info('请先勾选需要操作的订阅源')
      return
    }
    let group: string | undefined
    if (action === 'set_group') {
      const next = await promptDialog({
        title: '设置订阅源分组',
        message: '输入目标分组名称（留空移至未分组）：',
        label: '分组名称',
        defaultValue: groupFilter && groupFilter !== UNGROUPED_SOURCE_GROUP ? groupFilter : '',
        confirmLabel: '确定',
      })
      if (next === null) return
      group = next.trim()
    } else if (action === 'delete') {
      const hiddenNote = hiddenSelectedCount > 0
        ? `\n其中包含 ${hiddenSelectedCount} 个当前筛选结果外已勾选的订阅源。`
        : ''
      const confirmed = await confirmDialog({
        title: '删除订阅源',
        message: `确定删除选中的 ${ids.length} 个订阅源吗？${hiddenNote}`,
        confirmLabel: '删除',
        tone: 'danger',
      })
      if (!confirmed) return
    }
    setBusyBatch(true)
    try {
      const res = await api.batchRssSources({ action, ids, group })
      toast.success(`批量操作完成（影响 ${res.affected} 条）`)
      setSelectedIds(new Set())
      if (action === 'delete' && activeId && ids.includes(activeId)) {
        setActiveId(null)
        setActiveDetail(null)
      }
      await loadList(action === 'delete' ? null : activeId)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '批量操作失败')
    } finally {
      setBusyBatch(false)
    }
  }

  const editorOpen = isCreating || Boolean(activeId)
  const listVisible = isDesktop ? !listCollapsed : !editorOpen
  const showBatchToolbar = isBatchMode && listVisible

  return (
    <div
      className="m3-sources-layout"
      data-editor-open={editorOpen ? 'true' : 'false'}
      data-list-collapsed={listCollapsed ? 'true' : 'false'}
    >
      <input
        ref={fileInputRef}
        type="file"
        accept=".json,.txt,application/json"
        style={{ display: 'none' }}
        onChange={e => void handleLocalImport(e.target.files?.[0])}
      />

      <section className="m3-sources-list-pane m3-stack">
        <div className="m3-between m3-wrap m3-gap-2">
          <div className="m3-row">
            <span className="m3-title-md">订阅源</span>
            <M3Tag tone="primary">{sources.length}</M3Tag>
          </div>
          <div className="m3-row m3-wrap m3-gap-1-5">
            <M3Button
              size="xs"
              variant="filled"
              icon={<Icon name="plus" size={14} />}
              onClick={async () => {
                if (editorDirty) {
                  const confirmed = await confirmDialog({
                    title: '放弃未保存更改',
                    message: '当前编辑尚未保存，确定新建订阅源吗？',
                    confirmLabel: '放弃并新建',
                    tone: 'danger',
                  })
                  if (!confirmed) return
                }
                detailReqSeqRef.current += 1
                setEditorDirty(false)
                setIsCreating(true)
                setActiveId(null)
                setActiveDetail(null)
                setDetailError('')
              }}
            >
              新建
            </M3Button>
            <M3DropdownMenu
              trigger={
                <M3Button size="xs" variant="outlined" tone="neutral" icon={<Icon name="more" size={14} />}>
                  更多
                </M3Button>
              }
              items={[
                { key: 'url', label: '网络导入 URL', icon: <Icon name="cloudDownload" size={15} />, onClick: () => setShowNetworkImport(true) },
                { key: 'local', label: '导入本地 JSON', icon: <Icon name="importFile" size={15} />, onClick: () => fileInputRef.current?.click() },
                {
                  key: 'export',
                  label: '导出全部 (rssSources.json)',
                  icon: <Icon name="download" size={15} />,
                  onClick: () => { window.location.href = api.rssExportUrl() },
                },
                { key: 'groups', label: '管理分组', icon: <Icon name="folder" size={15} />, dividerBefore: true, onClick: () => setShowGroupManager(true) },
                {
                  key: 'batch',
                  label: isBatchMode ? '退出批量模式' : '批量管理',
                  icon: <Icon name="checkCircle" size={15} />,
                  onClick: () => {
                    setIsBatchMode(prev => !prev)
                    setSelectedIds(new Set())
                  },
                },
              ]}
            />
          </div>
        </div>

        <M3TextField
          value={query}
          placeholder="搜索订阅源名称、URL 或分组…"
          clearable
          onChange={setQuery}
          icon={<Icon name="search" size={16} />}
        />

        <div className="m3-row">
          <M3Select
            value={groupFilter}
            onChange={setGroupFilter}
            aria-label="筛选分组"
            options={[
              { value: '', label: `全部分组 (${sources.length})` },
              ...(ungroupedCount > 0 ? [{ value: UNGROUPED_SOURCE_GROUP, label: `${UNGROUPED_SOURCE_GROUP} (${ungroupedCount})` }] : []),
              ...groups.map(g => ({ value: g.name, label: `${g.name} (${g.sourceCount})` })),
            ]}
            style={{ flex: 1, minWidth: 0 }}
          />
          <M3Select
            value={statusFilter}
            onChange={v => setStatusFilter((v as StatusFilter) || 'all')}
            aria-label="筛选状态"
            options={[
              { value: 'all', label: '全部状态' },
              { value: 'enabled', label: '仅已启用' },
              { value: 'disabled', label: '仅已禁用' },
              { value: 'login', label: '需登录/变量' },
            ]}
            style={{ width: 132 }}
          />
        </div>

        <div className="m3-sources-list-scroll m3-stack m3-gap-2">
          {loading ? (
            <div className="m3-empty-state" style={{ minHeight: 200 }}>
              <M3Spinner size={20} />
            </div>
          ) : filtered.length === 0 ? (
            <M3EmptyState
              icon={<Icon name="rss" size={26} />}
              title={
                <div className="m3-stack m3-gap-1">
                  <span>没有匹配的订阅源</span>
                  <span className="m3-body-xs m3-muted">可以通过上方“更多 → 网络导入/本地 JSON”导入 Android rssSources.json，或点击“新建”。</span>
                </div>
              }
            />
          ) : (
            filtered.map(item => {
              const selectedRow = !isCreating && activeId === item.id
              const checked = selectedIds.has(item.id)
              return (
                <div
                  key={item.id}
                  className={`m3-card m3-card-outlined m3-interactive ${selectedRow ? 'm3-rss-row-active' : ''}`}
                  style={{ padding: '10px 12px', cursor: 'pointer' }}
                  onClick={() => {
                    if (isBatchMode) {
                      setSelectedIds(prev => {
                        const next = new Set(prev)
                        if (next.has(item.id)) next.delete(item.id)
                        else next.add(item.id)
                        return next
                      })
                    } else {
                      void selectItem(item)
                    }
                  }}
                >
                  <div className="m3-between m3-gap-2">
                    <div className="m3-row m3-flex-1">
                      {isBatchMode && (
                        <span onClick={e => e.stopPropagation()}>
                          <M3Checkbox
                            checked={checked}
                            aria-label={`选择订阅源 ${item.sourceName}`}
                            onChange={() => {
                              setSelectedIds(prev => {
                                const next = new Set(prev)
                                if (next.has(item.id)) next.delete(item.id)
                                else next.add(item.id)
                                return next
                              })
                            }}
                          />
                        </span>
                      )}
                      <div className="m3-stack m3-flex-1 m3-gap-0-5">
                        <div className="m3-row m3-gap-1-5">
                          <span className="m3-title-sm m3-truncate">{item.sourceName}</span>
                          {item.singleUrl && <M3Tag tone="primary">单源</M3Tag>}
                          {item.hasLogin && (
                            <M3Button
                              size="xs"
                              variant="outlined"
                              tone="neutral"
                              onClick={e => {
                                e.stopPropagation()
                                setLoginSource(item)
                              }}
                            >
                              登录
                            </M3Button>
                          )}
                        </div>
                        <span className="m3-body-xs m3-muted m3-truncate">
                          {item.group || '未分组'} · {item.sourceUrl}
                        </span>
                      </div>
                    </div>
                    <span
                      className="m3-source-inline-switch"
                      onClick={e => e.stopPropagation()}
                    >
                      <M3Switch
                        checked={item.enabled}
                        disabled={togglingIds.has(item.id)}
                        aria-label={`启用订阅源 ${item.sourceName}`}
                        onChange={next => void handleToggleEnabled(item, next)}
                      />
                    </span>
                  </div>
                </div>
              )
            })
          )}
        </div>
      </section>

      <section className="m3-sources-editor-pane">
        {isCreating ? (
          <RssSourceEditor
            detail={null}
            creating
            listCollapsed={listCollapsed}
            onToggleList={() => setListCollapsed(prev => !prev)}
            onBack={() => {
              detailReqSeqRef.current += 1
              setEditorDirty(false)
              setIsCreating(false)
              setActiveId(null)
              setActiveDetail(null)
              setDetailError('')
              onSelectId?.(null)
            }}
            onDirtyChange={setEditorDirty}
            onSaved={saved => {
              detailReqSeqRef.current += 1
              setEditorDirty(false)
              setIsCreating(false)
              setActiveDetail(saved)
              setActiveId(saved.id)
              onSelectId?.(saved.id)
              void loadList(saved.id)
            }}
            onDeleted={() => {
              detailReqSeqRef.current += 1
              setEditorDirty(false)
              setIsCreating(false)
              setActiveId(null)
              setActiveDetail(null)
              onSelectId?.(null)
              void loadList(null)
            }}
            onRefreshOrder={() => void loadList(activeId)}
          />
        ) : activeId ? (
          detailLoading ? (
            <div className="m3-empty-state m3-sources-empty">
              <div className="m3-row m3-gap-2-5">
                <M3Spinner size={20} />
                <span className="m3-body-sm m3-muted">正在加载订阅源详情…</span>
              </div>
            </div>
          ) : detailError ? (
            <M3Alert tone="error" icon={<Icon name="alert" size={18} />}>
              <div className="m3-stack m3-gap-2">
                <span>{detailError}</span>
                <div className="m3-row">
                  <M3Button size="xs" variant="tonal" onClick={() => void loadDetail(activeId)}>
                    重试
                  </M3Button>
                  <M3Button
                    size="xs"
                    variant="outlined"
                    tone="neutral"
                    onClick={() => {
                      detailReqSeqRef.current += 1
                      setEditorDirty(false)
                      setActiveId(null)
                      setActiveDetail(null)
                      setDetailError('')
                      onSelectId?.(null)
                    }}
                  >
                    返回列表
                  </M3Button>
                </div>
              </div>
            </M3Alert>
          ) : activeDetail && activeDetail.id === activeId ? (
            <RssSourceEditor
              detail={activeDetail}
              creating={false}
              listCollapsed={listCollapsed}
              onToggleList={() => setListCollapsed(prev => !prev)}
              onBack={() => {
                detailReqSeqRef.current += 1
                setEditorDirty(false)
                setIsCreating(false)
                setActiveId(null)
                setActiveDetail(null)
                setDetailError('')
                onSelectId?.(null)
              }}
              onDirtyChange={setEditorDirty}
              onSaved={saved => {
                detailReqSeqRef.current += 1
                setEditorDirty(false)
                setIsCreating(false)
                setActiveDetail(saved)
                setActiveId(saved.id)
                onSelectId?.(saved.id)
                void loadList(saved.id)
              }}
              onDeleted={() => {
                detailReqSeqRef.current += 1
                setEditorDirty(false)
                setIsCreating(false)
                setActiveId(null)
                setActiveDetail(null)
                onSelectId?.(null)
                void loadList(null)
              }}
              onRefreshOrder={() => void loadList(activeId)}
            />
          ) : null
        ) : (
          <M3EmptyState
            className="m3-sources-empty"
            icon={<Icon name="rss" size={30} />}
            title={
              <div className="m3-stack m3-gap-1">
                <span>选择或新建订阅源</span>
                <span className="m3-body-xs m3-muted">支持 Android Legado rssSources.json 规则编辑、在线调试、登录鉴权与批量管理。</span>
              </div>
            }
            action={
              <div className="m3-row">
                <M3Button size="sm" variant="filled" onClick={() => setIsCreating(true)}>
                  新建订阅源
                </M3Button>
                <M3Button size="sm" variant="outlined" onClick={() => setShowNetworkImport(true)}>
                  网络导入
                </M3Button>
              </div>
            }
          />
        )}
      </section>

      {showBatchToolbar && (
        <M3FloatingToolbar className="legado-batch-affix" aria-label="订阅源批量操作工具栏">
          <M3Tag tone="primary" variant="filled">
            {hiddenSelectedCount > 0
              ? `共选 ${selectedIds.size} 条（当前可见 ${visibleSelectedCount} 条）`
              : `已选 ${selectedIds.size} / ${filtered.length}`}
          </M3Tag>
          <M3Button size="xs" variant="text" onClick={() => setSelectedIds(new Set(filtered.map(s => s.id)))}>
            全选当前
          </M3Button>
          <M3Button size="xs" variant="text" onClick={() => setSelectedIds(new Set())}>
            清空
          </M3Button>
          <M3Button size="xs" variant="outlined" tone="neutral" disabled={selectedIds.size === 0 || busyBatch} onClick={() => void handleBatchAction('enable')}>
            启用
          </M3Button>
          <M3Button size="xs" variant="outlined" tone="neutral" disabled={selectedIds.size === 0 || busyBatch} onClick={() => void handleBatchAction('disable')}>
            禁用
          </M3Button>
          <M3Button size="xs" variant="outlined" tone="neutral" disabled={selectedIds.size === 0 || busyBatch} onClick={() => void handleBatchAction('set_group')}>
            设分组
          </M3Button>
          <M3Button size="xs" variant="outlined" tone="neutral" disabled={selectedIds.size === 0 || busyBatch} onClick={() => void handleBatchAction('top')}>
            置顶
          </M3Button>
          <M3Button size="xs" variant="tonal" tone="danger" disabled={selectedIds.size === 0 || busyBatch} onClick={() => void handleBatchAction('delete')}>
            删除
          </M3Button>
          <M3Button size="xs" variant="filled" className="m3-batch-toolbar-done" onClick={() => { setIsBatchMode(false); setSelectedIds(new Set()) }}>
            完成
          </M3Button>
        </M3FloatingToolbar>
      )}

      {(showNetworkImport || localPreview) && (
        <NetworkImportModal
          mode="rss"
          initialPreview={localPreview}
          localLabel={localLabel}
          groups={groups.map(g => g.name)}
          onClose={() => {
            setShowNetworkImport(false)
            setLocalPreview(null)
            setLocalLabel('')
          }}
          onImported={() => void loadList(activeId)}
          onToast={(msg, type) => {
            if (type === 'error') toast.error(msg)
            else if (type === 'success') toast.success(msg)
            else toast.info(msg)
          }}
        />
      )}

      {showGroupManager && (
        <SourceGroupManagerModal
          mode="rss"
          groups={groups}
          onChanged={() => void loadList(activeId)}
          onClose={() => setShowGroupManager(false)}
        />
      )}

      {loginSource && (
        <SourceLoginModal
          mode="rss"
          sourceId={loginSource.id}
          sourceName={loginSource.sourceName}
          onClose={() => setLoginSource(null)}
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
