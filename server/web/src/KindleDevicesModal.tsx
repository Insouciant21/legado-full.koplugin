import { useCallback, useEffect, useRef, useState } from 'react'
import {
  api,
  getCsrfToken,
  onCsrfTokenChange,
  type BookshelfItem,
  type KindleAutoPublishBlocker,
  type KindleAutoPublishStatus,
  type KindleDevice,
  type KindlePairingCode,
  type KindleProgressConflict,
  type KindleProgressPosition,
  type KindlePublication,
  type KindleRealtimeTopic,
} from './api'
import type { DeviceTaskTab } from './appRoutes'
import { CacheTasksPanel, type CacheTaskSummary } from './features/devices/CacheTasksPanel'
import { Icon } from './icons'
import { useKindleRealtime } from './kindleRealtimeStore'
import {
  M3Alert,
  M3Button,
  M3Card,
  M3Dialog,
  M3EmptyState,
  M3Progress,
  M3Spinner,
  M3Tabs,
  M3Tag,
  type M3TagTone,
} from './ui/m3'

type Props = {
  theme: string
  onClose?: () => void
  mode?: 'modal' | 'page'
  tab?: DeviceTaskTab
  onTabChange?: (tab: DeviceTaskTab) => void
  onOpenShelf?: () => void
  onShelfItemsChange?: (items: BookshelfItem[]) => void
}

type KindleTab = DeviceTaskTab

function formatSeen(value?: string | null): string {
  if (!value) return '尚未连接'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString('zh-CN')
}

function progressPositionLabel(position?: KindleProgressPosition | null): string {
  if (!position) return '暂无已保存位置'
  const percent = Math.max(0, Math.min(100, position.chapter_progress * 100))
  return `第 ${position.chapter_index + 1} 章 · ${percent.toFixed(percent >= 10 ? 0 : 1)}%`
}

function progressPositionMeta(position?: KindleProgressPosition | null): string {
  if (!position) return '服务器还没有记录'
  const device = position.device_name || 'WebUI'
  return `${device} · ${formatSeen(position.recorded_at)}`
}

function draftOperationLabel(operation: string): string {
  if (operation === 'add_book') return '新增'
  if (operation === 'delete_book') return '移出'
  if (operation === 'change_source') return '换源'
  if (operation === 'update_book') return '更新'
  return operation
}

function draftOperationTone(operation: string): M3TagTone {
  if (operation === 'add_book') return 'success'
  if (operation === 'delete_book') return 'error'
  if (operation === 'change_source') return 'tertiary'
  if (operation === 'update_book') return 'primary'
  return 'neutral'
}

function autoBlockerStateLabel(state: string): string {
  if (state === 'not_started') return '等待开始缓存'
  if (state === 'idle') return '等待缓存'
  if (state === 'pending') return '缓存排队中'
  if (state === 'caching') return '正在缓存'
  if (state === 'partial') return '仅完成部分缓存'
  if (state === 'failed') return '缓存失败'
  if (state === 'paused') return '缓存已暂停'
  return state
}

function autoPublishStateLabel(status: KindleAutoPublishStatus): string {
  if (!status.enabled || status.state === 'disabled') return '自动上架已关闭'
  if (status.state === 'observing') return status.changes > 0 ? '正在检查上架条件' : '正在监听书架改动'
  if (status.state === 'caching') return '等待书籍完成缓存'
  if (status.state === 'blocked') return '缓存失败，自动上架已暂停'
  if (status.state === 'waiting') {
    return status.current_book_title ? `《${status.current_book_title}》缓存完成，等待上架` : '缓存已完成，等待上架'
  }
  if (status.state === 'publishing') {
    return status.current_book_title ? `正在将《${status.current_book_title}》上架到 Kindle` : '正在上架到 Kindle 书架'
  }
  if (status.state === 'failed') return '自动上架暂时失败'
  return status.state
}

function autoPublishStateHint(status: KindleAutoPublishStatus): string {
  if (!status.enabled || status.state === 'disabled') return 'LEGADO_KINDLE_AUTO_PUBLISH=true'
  if (status.state === 'caching') return `${status.blockers.length} 本缓存中`
  if (status.state === 'failed' && status.next_retry_at) return `重试时间：${formatSeen(status.next_retry_at)}`
  return ''
}

function autoBlockerProgress(blocker: KindleAutoPublishBlocker): number {
  if (blocker.total_chapters <= 0) return 0
  return Math.max(0, Math.min(100, Math.round(blocker.cached_chapters / blocker.total_chapters * 100)))
}

function publishRequestId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') return crypto.randomUUID()
  return `publish_${Date.now()}_${Math.random().toString(36).slice(2)}`
}

export function KindleDevicesModal({
  onClose,
  mode = 'modal',
  tab,
  onTabChange,
  onOpenShelf,
  onShelfItemsChange,
}: Props) {
  const {
    devices,
    conflicts,
    draft,
    autoStatus,
    loaded,
    topicErrors,
    connected,
    authError,
    error: realtimeError,
    refresh,
  } = useKindleRealtime()
  const [manualRefreshing, setManualRefreshing] = useState(false)
  const [autoRetrying, setAutoRetrying] = useState(false)
  const [publishing, setPublishing] = useState(false)
  const [lastPublication, setLastPublication] = useState<KindlePublication | null>(null)
  const [busy, setBusy] = useState('')
  const [error, setError] = useState('')
  const [pairing, setPairing] = useState<KindlePairingCode | null>(null)
  const [copiedCode, setCopiedCode] = useState(false)
  const [internalTab, setInternalTab] = useState<KindleTab>('devices')
  const [cacheRefreshTick, setCacheRefreshTick] = useState(0)
  const [cacheSummary, setCacheSummary] = useState<CacheTaskSummary>({
    total: 0,
    active: 0,
    issues: 0,
    loading: false,
    error: '',
  })
  const activeTab = tab ?? internalTab
  const setActiveTab = (next: KindleTab) => {
    setInternalTab(next)
    onTabChange?.(next)
  }
  const handleCacheSummary = useCallback((summary: CacheTaskSummary) => {
    setCacheSummary(summary)
  }, [])
  const sessionGenRef = useRef(0)
  const copyTimerRef = useRef<number | null>(null)

  const clearPairingState = () => {
    sessionGenRef.current += 1
    if (copyTimerRef.current !== null) {
      window.clearTimeout(copyTimerRef.current)
      copyTimerRef.current = null
    }
    setPairing(null)
    setCopiedCode(false)
    setBusy(prev => (prev === 'pair' ? '' : prev))
  }

  useEffect(() => {
    if (authError) clearPairingState()
  }, [authError])

  useEffect(() => {
    const off = onCsrfTokenChange(() => {
      clearPairingState()
    })
    return () => {
      off()
      sessionGenRef.current += 1
      if (copyTimerRef.current !== null) {
        window.clearTimeout(copyTimerRef.current)
        copyTimerRef.current = null
      }
    }
  }, [])

  const hasCsrf = Boolean(getCsrfToken())
  const activeTopicError = activeTab === 'cache'
    ? cacheSummary.error
    : activeTab === 'devices'
      ? topicErrors.devices
      : activeTab === 'sync'
        ? topicErrors.conflicts
        : topicErrors.draft || topicErrors.auto
  const displayError = activeTab === 'cache'
    ? cacheSummary.error
    : (error || activeTopicError || realtimeError || (!hasCsrf && !authError ? '离线模式或未建立会话，暂无法读取设备状态' : ''))
  const hasLoadFailure = authError || !hasCsrf || Boolean(realtimeError)

  const devicesLoading = !loaded.devices && !hasLoadFailure && !topicErrors.devices
  const conflictsLoading = !loaded.conflicts && !hasLoadFailure && !topicErrors.conflicts
  const draftLoading = !loaded.draft && !hasLoadFailure && !topicErrors.draft
  const autoStatusLoading = !loaded.auto && !hasLoadFailure && !topicErrors.auto

  const activeDevices = devices.filter(item => !item.revoked_at)
  const activeLoading = manualRefreshing || (
    activeTab === 'cache'
      ? cacheSummary.loading
      : activeTab === 'devices'
        ? devicesLoading
        : activeTab === 'sync'
          ? conflictsLoading
          : draftLoading || autoStatusLoading
  )

  const createCode = async () => {
    const gen = sessionGenRef.current
    setBusy('pair')
    setError('')
    try {
      const result = await api.createKindlePairingCode('Kindle')
      if (gen !== sessionGenRef.current) return
      setPairing(result)
    } catch (err) {
      if (gen !== sessionGenRef.current) return
      setError(err instanceof Error ? err.message : '生成配对码失败')
    } finally {
      if (gen === sessionGenRef.current) setBusy('')
    }
  }

  const revoke = async (device: KindleDevice) => {
    if (!window.confirm(`撤销设备“${device.device_name}”吗？撤销后，该设备将无法同步书架和阅读进度。`)) return
    setBusy(device.device_id)
    setError('')
    try {
      await api.revokeKindleDevice(device.device_id)
      if (!connected) await refresh(['devices'])
    } catch (err) {
      setError(err instanceof Error ? err.message : '撤销设备失败')
    } finally {
      setBusy('')
    }
  }

  const deleteRevoked = async (device: KindleDevice) => {
    if (!window.confirm(`永久删除已撤销设备“${device.device_name}”吗？该操作不可恢复。`)) return
    setBusy(device.device_id)
    setError('')
    try {
      await api.deleteKindleDevice(device.device_id)
      if (!connected) await refresh(['devices'])
    } catch (err) {
      setError(err instanceof Error ? err.message : '删除设备失败')
    } finally {
      setBusy('')
    }
  }

  const refreshActiveTab = async () => {
    if (activeTab === 'cache') {
      setCacheRefreshTick(tick => tick + 1)
      return
    }
    if (authError) {
      window.location.reload()
      return
    }
    setError('')
    setManualRefreshing(true)
    const topics: KindleRealtimeTopic[] = activeTab === 'devices'
      ? ['devices']
      : activeTab === 'sync'
        ? ['conflicts']
        : ['draft', 'auto']
    try {
      await refresh(topics)
    } finally {
      setManualRefreshing(false)
    }
  }

  const publishDraft = async () => {
    if (!draft || draft.changes.length === 0 || publishing) return
    if (!window.confirm('立即上架当前改动？书籍需要先完成全本缓存。')) return
    setPublishing(true)
    setError('')
    try {
      const publication = await api.publishKindleDraft(draft.draft_version, publishRequestId())
      setLastPublication(publication)
      if (!connected) await refresh(['draft', 'auto'])
    } catch (err) {
      setError(err instanceof Error ? err.message : '上架书架失败')
    } finally {
      setPublishing(false)
    }
  }

  const retryAutoPublish = async () => {
    if (autoRetrying) return
    setAutoRetrying(true)
    setError('')
    try {
      await api.retryKindleAutoPublish()
      if (!connected) await refresh(['auto', 'draft'])
    } catch (err) {
      setError(err instanceof Error ? err.message : '请求自动上架重试失败')
    } finally {
      setAutoRetrying(false)
    }
  }

  const resolveConflict = async (conflict: KindleProgressConflict, resolution: 'server' | 'kindle') => {
    const busyKey = `${conflict.conflict_id}:${resolution}`
    setBusy(busyKey)
    setError('')
    try {
      await api.resolveKindleProgressConflict(conflict.conflict_id, resolution, conflict.current?.progress_version)
      if (!connected) await refresh(['conflicts'])
    } catch (err) {
      setError(err instanceof Error ? err.message : '解决阅读进度冲突失败')
      await refresh(['conflicts'])
    } finally {
      setBusy('')
    }
  }

  const pendingChanges = draft?.changes.length ?? 0

  const content = (
    <div className="m3-stack" style={{ gap: 16 }}>
      {mode === 'page' && (
        <div className="m3-between" style={{ flexWrap: 'wrap', gap: 10 }}>
          <h1 className="m3-title-lg m3-desktop-title">设备与任务</h1>
          <div className="m3-row" style={{ gap: 8, marginLeft: 'auto' }}>
            <M3Tag tone="primary">在线配对 {activeDevices.length} 台</M3Tag>
            <M3Button
              size="sm"
              variant="outlined"
              tone="neutral"
              loading={activeLoading}
              icon={<Icon name="refresh" size={15} />}
              onClick={refreshActiveTab}
            >
              刷新
            </M3Button>
          </div>
        </div>
      )}

      {/* Clean MD3 Tabs — badge ONLY when actionable count > 0, never a dot on every tab */}
      <M3Tabs
        value={activeTab}
        onChange={value => {
          const next = (value as KindleTab) || 'devices'
          setActiveTab(next)
          if (!connected && next !== 'cache') {
            if (next === 'sync') void refresh(['conflicts'])
            if (next === 'publish') void refresh(['draft', 'auto'])
          }
        }}
        tabs={[
          { value: 'devices', label: '设备', icon: <Icon name="device" size={16} /> },
          { value: 'cache', label: '缓存', icon: <Icon name="cloudDownload" size={16} />, badge: cacheSummary.total },
          { value: 'sync', label: '冲突', icon: <Icon name="refresh" size={16} />, badge: conflicts.length },
          { value: 'publish', label: '上架', icon: <Icon name="send" size={16} />, badge: pendingChanges },
        ]}
      />

      {displayError && (
        <M3Alert tone="error" icon={<Icon name="alert" size={18} />}>
          {displayError}
        </M3Alert>
      )}

      <div style={{ display: activeTab === 'cache' ? undefined : 'none' }}>
        <CacheTasksPanel
          isActive={activeTab === 'cache'}
          refreshTick={cacheRefreshTick}
          onOpenShelf={onOpenShelf}
          onSummaryChange={handleCacheSummary}
          onShelfItemsChange={onShelfItemsChange}
        />
      </div>

      {activeTab === 'devices' && (
        <div className="m3-stack" style={{ gap: 14 }}>
          <div className="m3-row-wrap">
            <M3Button
              size="sm"
              variant="filled"
              loading={busy === 'pair'}
              icon={<Icon name="plus" size={15} />}
              onClick={() => void createCode()}
            >
              {busy === 'pair' ? '生成中…' : '生成配对码'}
            </M3Button>
            {mode === 'modal' && (
              <M3Button
                size="sm"
                variant="outlined"
                tone="neutral"
                loading={activeLoading}
                icon={<Icon name="refresh" size={15} />}
                onClick={refreshActiveTab}
              >
                刷新
              </M3Button>
            )}
          </div>

          {pairing && (
            <div
              className="m3-stack"
              style={{
                padding: 16,
                borderRadius: 16,
                backgroundColor: 'rgb(var(--mdui-color-primary-container))',
                color: 'rgb(var(--mdui-color-on-primary-container))',
                gap: 10,
              }}
            >
              <div className="m3-between">
                <div className="m3-row" style={{ gap: 8 }}>
                  <Icon name="wifi" size={17} />
                  <span className="m3-title-sm" style={{ color: 'inherit' }}>配对码</span>
                </div>
                <M3Button
                  size="xs"
                  variant="filled"
                  icon={<Icon name={copiedCode ? 'check' : 'copy'} size={14} />}
                  onClick={() => {
                    const gen = sessionGenRef.current
                    void navigator.clipboard?.writeText(pairing.pairing_code).then(() => {
                      if (gen !== sessionGenRef.current) return
                      setCopiedCode(true)
                      if (copyTimerRef.current !== null) window.clearTimeout(copyTimerRef.current)
                      copyTimerRef.current = window.setTimeout(() => {
                        copyTimerRef.current = null
                        if (gen === sessionGenRef.current) setCopiedCode(false)
                      }, 1800)
                    }).catch(() => undefined)
                  }}
                >
                  {copiedCode ? '已复制' : '复制'}
                </M3Button>
              </div>
              <div
                className="m3-mono"
                style={{
                  fontSize: '1.75rem',
                  fontWeight: 700,
                  letterSpacing: 5,
                  padding: '8px 14px',
                  borderRadius: 12,
                  width: 'fit-content',
                  backgroundColor: 'rgb(var(--mdui-color-surface-container-lowest))',
                  color: 'rgb(var(--mdui-color-on-surface))',
                }}
              >
                {pairing.pairing_code}
              </div>
              <span className="m3-body-xs" style={{ opacity: 0.85 }}>
                有效期至 {formatSeen(pairing.expires_at)}
              </span>
            </div>
          )}

          {devicesLoading ? (
            <div className="m3-row" style={{ justifyContent: 'center', padding: '32px 0' }}>
              <M3Spinner size={24} />
            </div>
          ) : devices.length === 0 ? (
            <M3EmptyState icon={<Icon name="device" size={22} />} title="暂无配对设备" />
          ) : (
            <div className="m3-stack" style={{ gap: 10 }}>
              {devices.map(device => (
                <M3Card key={device.device_id} variant="outlined" style={{ padding: 14, opacity: device.revoked_at ? 0.72 : 1 }}>
                  <div className="m3-between" style={{ flexWrap: 'wrap', gap: 10 }}>
                    <div className="m3-row" style={{ gap: 12, flex: '1 1 200px', minWidth: 0 }}>
                      <div
                        style={{
                          width: 40,
                          height: 40,
                          borderRadius: 9999,
                          display: 'grid',
                          placeItems: 'center',
                          flexShrink: 0,
                          backgroundColor: device.revoked_at
                            ? 'rgb(var(--mdui-color-surface-container-high))'
                            : 'rgb(var(--mdui-color-primary-container))',
                          color: device.revoked_at
                            ? 'rgb(var(--mdui-color-on-surface-variant))'
                            : 'rgb(var(--mdui-color-on-primary-container))',
                        }}
                      >
                        <Icon name="device" size={18} />
                      </div>
                      <div className="m3-stack" style={{ gap: 4, flex: 1, minWidth: 0 }}>
                        <div className="m3-row-wrap" style={{ gap: 6 }}>
                          <span className="m3-title-sm" style={{ wordBreak: 'break-word' }}>{device.device_name}</span>
                          <M3Tag tone={device.revoked_at ? 'neutral' : 'success'} size="xs">
                            {device.revoked_at ? '已撤销' : '已配对'}
                          </M3Tag>
                        </div>
                        <span className="m3-body-xs m3-muted">
                          {device.revoked_at ? `撤销于 ${formatSeen(device.revoked_at)}` : `最后连接 ${formatSeen(device.last_seen_at)}`}
                        </span>
                      </div>
                    </div>
                    <M3Button
                      size="xs"
                      variant="tonal"
                      tone="danger"
                      loading={busy === device.device_id}
                      icon={<Icon name="trash" size={14} />}
                      onClick={() => void (device.revoked_at ? deleteRevoked(device) : revoke(device))}
                    >
                      {device.revoked_at ? '删除' : '撤销'}
                    </M3Button>
                  </div>
                </M3Card>
              ))}
            </div>
          )}
        </div>
      )}

      {activeTab === 'sync' && (
        <div className="m3-stack" style={{ gap: 12 }}>
          {conflictsLoading ? (
            <div className="m3-row" style={{ justifyContent: 'center', padding: '32px 0' }}>
              <M3Spinner size={24} />
            </div>
          ) : conflicts.length === 0 ? (
            <M3EmptyState icon={<Icon name="checkCircle" size={22} />} title="无进度冲突" />
          ) : (
            <div className="m3-stack" style={{ gap: 10 }} aria-live="polite">
              {conflicts.map(conflict => {
                const serverBusy = busy === `${conflict.conflict_id}:server`
                const kindleBusy = busy === `${conflict.conflict_id}:kindle`
                return (
                  <M3Card key={conflict.conflict_id} variant="outlined" style={{ padding: 14 }}>
                    <div className="m3-stack" style={{ gap: 12 }}>
                      <div className="m3-between">
                        <div className="m3-stack" style={{ gap: 2 }}>
                          <span className="m3-title-sm m3-truncate">{conflict.title}</span>
                          <span className="m3-body-xs m3-muted">{formatSeen(conflict.created_at)}</span>
                        </div>
                        <M3Tag tone="warning">待处理</M3Tag>
                      </div>
                      <div className="m3-grid-2">
                        <div className="m3-surface-box m3-stack" style={{ gap: 3, padding: 12 }}>
                          <span className="m3-body-xs m3-muted">服务端</span>
                          <span className="m3-title-sm">{progressPositionLabel(conflict.current)}</span>
                          <span className="m3-body-xs m3-muted">{progressPositionMeta(conflict.current)}</span>
                        </div>
                        <div className="m3-surface-box m3-stack" style={{ gap: 3, padding: 12 }}>
                          <span className="m3-body-xs m3-muted">Kindle</span>
                          <span className="m3-title-sm">{progressPositionLabel(conflict.candidate)}</span>
                          <span className="m3-body-xs m3-muted">{progressPositionMeta(conflict.candidate)}</span>
                        </div>
                      </div>
                      <div className="m3-row" style={{ justifyContent: 'flex-end' }}>
                        <M3Button
                          size="xs"
                          variant="outlined"
                          tone="neutral"
                          loading={serverBusy}
                          disabled={Boolean(busy)}
                          icon={<Icon name="check" size={14} />}
                          onClick={() => void resolveConflict(conflict, 'server')}
                        >
                          保留服务端
                        </M3Button>
                        <M3Button
                          size="xs"
                          variant="filled"
                          loading={kindleBusy}
                          disabled={Boolean(busy)}
                          icon={<Icon name="download" size={14} />}
                          onClick={() => void resolveConflict(conflict, 'kindle')}
                        >
                          使用 Kindle
                        </M3Button>
                      </div>
                    </div>
                  </M3Card>
                )
              })}
            </div>
          )}
        </div>
      )}

      {activeTab === 'publish' && (
        <div className="m3-stack" style={{ gap: 12 }}>
          {autoStatusLoading && !autoStatus ? (
            <div className="m3-row" style={{ justifyContent: 'center', padding: '24px 0' }}>
              <M3Spinner size={22} />
            </div>
          ) : autoStatus ? (
            <M3Card variant="outlined" style={{ padding: 14 }} aria-live="polite">
              <div className="m3-stack" style={{ gap: 10 }}>
                <div className="m3-between">
                  <div className="m3-row" style={{ gap: 10 }}>
                    <Icon name="activity" size={18} />
                    <div className="m3-stack" style={{ gap: 2 }}>
                      <span className="m3-title-sm">{autoPublishStateLabel(autoStatus)}</span>
                      {autoPublishStateHint(autoStatus) && (
                        <span className="m3-body-xs m3-muted">{autoPublishStateHint(autoStatus)}</span>
                      )}
                    </div>
                  </div>
                  <M3Tag tone={autoStatus.enabled ? 'success' : 'neutral'}>
                    {autoStatus.enabled ? '自动' : '关闭'}
                  </M3Tag>
                </div>

                {autoStatus.blockers.length > 0 && (
                  <div className="m3-stack" style={{ gap: 8 }}>
                    {autoStatus.blockers.map(blocker => (
                      <div key={blocker.book_id} className="m3-surface-box m3-stack" style={{ gap: 6, padding: 12 }}>
                        <div className="m3-between">
                          <span className="m3-body-sm m3-truncate" style={{ fontWeight: 500 }}>{blocker.title}</span>
                          <span className="m3-body-xs m3-muted" style={{ flexShrink: 0 }}>
                            {autoBlockerStateLabel(blocker.state)}
                            {blocker.total_chapters > 0 ? ` · ${blocker.cached_chapters}/${blocker.total_chapters}` : ''}
                          </span>
                        </div>
                        {blocker.total_chapters > 0 && <M3Progress value={autoBlockerProgress(blocker)} />}
                        {blocker.last_error && (
                          <span className="m3-body-xs" style={{ color: 'rgb(var(--mdui-color-error))' }}>
                            {blocker.last_error}
                          </span>
                        )}
                      </div>
                    ))}
                  </div>
                )}

                {(autoStatus.last_published_at || autoStatus.last_error) && (
                  <div className="m3-row-wrap" style={{ gap: 12 }}>
                    {autoStatus.last_published_at && (
                      <span className="m3-body-xs m3-muted">上次上架 {formatSeen(autoStatus.last_published_at)}</span>
                    )}
                    {autoStatus.last_error && (
                      <span className="m3-body-xs" style={{ color: 'rgb(var(--mdui-color-error))' }}>
                        {autoStatus.last_error}
                      </span>
                    )}
                  </div>
                )}

                {autoStatus.enabled && autoStatus.blockers.length === 0 &&
                  (autoStatus.state === 'waiting' || autoStatus.state === 'failed') && (
                    <div className="m3-row" style={{ justifyContent: 'flex-end' }}>
                      <M3Button
                        size="xs"
                        variant="filled"
                        loading={autoRetrying}
                        icon={<Icon name="upload" size={14} />}
                        onClick={() => void retryAutoPublish()}
                      >
                        {autoRetrying ? '请求中…' : '立即上架'}
                      </M3Button>
                    </div>
                  )}
              </div>
            </M3Card>
          ) : null}

          {draftLoading ? (
            <div className="m3-row" style={{ justifyContent: 'center', padding: '24px 0' }}>
              <M3Spinner size={22} />
            </div>
          ) : !draft ? (
            <M3EmptyState icon={<Icon name="alert" size={22} />} title="无法读取待上架改动" />
          ) : draft.changes.length === 0 ? (
            <M3EmptyState
              icon={<Icon name="checkCircle" size={22} />}
              title={
                <span>
                  已上架书架已是最新
                  {(autoStatus?.last_published_at || lastPublication) && (
                    <span className="m3-body-xs m3-muted" style={{ display: 'block', marginTop: 4 }}>
                      {formatSeen(autoStatus?.last_published_at ?? lastPublication?.published_at)}
                    </span>
                  )}
                </span>
              }
            />
          ) : (
            <M3Card variant="outlined" style={{ padding: 14 }}>
              <div className="m3-stack" style={{ gap: 12 }}>
                <div className="m3-between">
                  <span className="m3-title-sm">待上架改动</span>
                  <M3Tag tone="primary">{draft.changes.length} 项</M3Tag>
                </div>

                <div className="m3-stack" style={{ gap: 6 }}>
                  {draft.changes.map(change => (
                    <div key={`${change.operation}:${change.book_id}`} className="m3-surface-box m3-row" style={{ padding: '8px 12px' }}>
                      <M3Tag tone={draftOperationTone(change.operation)} size="xs">
                        {draftOperationLabel(change.operation)}
                      </M3Tag>
                      <span className="m3-body-sm m3-truncate" style={{ fontWeight: 500 }}>{change.title}</span>
                    </div>
                  ))}
                </div>

                <mdui-collapse>
                  <mdui-collapse-item value="manual">
                    <mdui-list-item slot="header" rounded>手动上架</mdui-list-item>
                    <div style={{ padding: '8px 16px 12px' }}>
                      <M3Button
                        size="xs"
                        variant="outlined"
                        tone="neutral"
                        loading={publishing}
                        disabled={publishing || autoStatus?.state === 'publishing'}
                        icon={<Icon name="upload" size={14} />}
                        onClick={() => void publishDraft()}
                      >
                        {publishing ? '上架中…' : '立即上架当前改动'}
                      </M3Button>
                    </div>
                  </mdui-collapse-item>
                </mdui-collapse>
              </div>
            </M3Card>
          )}
        </div>
      )}
    </div>
  )

  if (mode === 'page') return content

  return (
    <M3Dialog open onClose={onClose ?? (() => undefined)} size="xl" headline="Kindle 同步中心">
      {content}
    </M3Dialog>
  )
}
