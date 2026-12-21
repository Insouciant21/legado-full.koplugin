import { useEffect, useMemo, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { api, SourceHealthCheckItem, SourceSummary } from './api'
import { confirmDialog } from './ConfirmDialog'
import { Icon } from './icons'
import {
  M3Button,
  M3Card,
  M3Dialog,
  M3IconButton,
  M3Progress,
  M3Tabs,
  M3Tag,
  M3TextField,
  type M3TagTone,
} from './ui/m3'

interface SourceHealthModalProps {
  sources: SourceSummary[]
  onClose: () => void
  onSourcesChange: () => void
  onToast: (message: string, type?: 'info' | 'success' | 'error') => void
}

type TabFilter = 'all' | 'valid' | 'slow' | 'failed'

export function SourceHealthModal({
  sources,
  onClose,
  onSourcesChange,
  onToast,
}: SourceHealthModalProps) {
  const { t } = useTranslation()
  const [running, setRunning] = useState(false)
  const [progress, setProgress] = useState<{ total: number; checked: number }>({ total: sources.length, checked: 0 })
  const [results, setResults] = useState<SourceHealthCheckItem[]>([])
  const [activeTab, setActiveTab] = useState<TabFilter>('all')
  const [filterQuery, setFilterQuery] = useState('')
  const [durationMs, setDurationMs] = useState(0)
  const [busyAction, setBusyAction] = useState<string | null>(null)
  const timerRef = useRef<number | null>(null)
  const startTimeRef = useRef<number>(0)

  const stats = useMemo(() => {
    let valid = 0
    let slow = 0
    let failed = 0
    for (const r of results) {
      if (r.statusCategory === 'valid') valid++
      else if (r.statusCategory === 'slow') slow++
      else failed++
    }
    return { total: results.length, valid, slow, failed }
  }, [results])

  const filteredResults = useMemo(() => {
    return results.filter(item => {
      if (activeTab === 'valid' && item.statusCategory !== 'valid') return false
      if (activeTab === 'slow' && item.statusCategory !== 'slow') return false
      if (activeTab === 'failed' && item.statusCategory !== 'failed' && item.statusCategory !== 'blocked') return false
      if (filterQuery) {
        const q = filterQuery.toLowerCase()
        return item.name.toLowerCase().includes(q) || item.id.toLowerCase().includes(q)
      }
      return true
    })
  }, [results, activeTab, filterQuery])

  const startCheck = async (targetIds?: string[]) => {
    const idsToCheck = targetIds ?? sources.map(s => s.id)
    if (idsToCheck.length === 0) {
      onToast(t('source.noSourcesToCheck', '没有可检测的书源'), 'info')
      return
    }
    setRunning(true)
    setProgress({ total: idsToCheck.length, checked: 0 })
    startTimeRef.current = Date.now()
    if (timerRef.current) clearInterval(timerRef.current)
    timerRef.current = window.setInterval(() => setDurationMs(Date.now() - startTimeRef.current), 100)

    try {
      const resp = await api.healthCheckSources(idsToCheck, 5000)
      if (targetIds && targetIds.length < sources.length) {
        setResults(prev => {
          const map = new Map(prev.map(item => [item.id, item]))
          for (const item of resp.results) map.set(item.id, item)
          return Array.from(map.values())
        })
      } else {
        setResults(resp.results)
      }
      setDurationMs(resp.durationMs)
      setProgress({ total: idsToCheck.length, checked: idsToCheck.length })
      onToast(`体检完成：${resp.successCount} 正常，${resp.slowCount} 迟缓，${resp.failedCount} 失效`, resp.failedCount > 0 ? 'info' : 'success')
    } catch (err) {
      onToast(err instanceof Error ? err.message : '体检请求失败', 'error')
    } finally {
      setRunning(false)
      if (timerRef.current) {
        clearInterval(timerRef.current)
        timerRef.current = null
      }
    }
  }

  useEffect(() => {
    void startCheck()
    return () => { if (timerRef.current) clearInterval(timerRef.current) }
  }, [])

  const handleBatchDisableFailed = async () => {
    const failedItems = results.filter(r => r.statusCategory === 'failed' || r.statusCategory === 'blocked')
    if (failedItems.length === 0) {
      onToast('当前无失效书源需要停用', 'info')
      return
    }
    setBusyAction('disable_failed')
    try {
      const resp = await api.batchSources('disable', failedItems.map(i => i.id))
      onToast(`已停用 ${resp.affected} 个失效书源`, 'success')
      onSourcesChange()
    } catch (err) {
      onToast(err instanceof Error ? err.message : '停用失败', 'error')
    } finally {
      setBusyAction(null)
    }
  }

  const handleBatchDeleteFailed = async () => {
    const failedItems = results.filter(r => r.statusCategory === 'failed' || r.statusCategory === 'blocked')
    if (failedItems.length === 0) {
      onToast('当前无失效书源需要删除', 'info')
      return
    }
    const names = failedItems.slice(0, 3).map(i => i.name).join('、') + (failedItems.length > 3 ? ` 等共 ${failedItems.length} 个` : '')
    const confirmed = await confirmDialog({
      title: '彻底删除失效书源',
      message: `确定彻底删除以下 ${failedItems.length} 个失效书源吗？\n（${names}）\n删除后不可恢复！`,
      confirmLabel: '彻底删除',
      tone: 'danger',
    })
    if (!confirmed) return
    setBusyAction('delete_failed')
    try {
      const resp = await api.batchSources('delete', failedItems.map(i => i.id))
      onToast(`已删除 ${resp.affected} 个失效书源`, 'success')
      setResults(prev => prev.filter(r => r.statusCategory !== 'failed' && r.statusCategory !== 'blocked'))
      onSourcesChange()
    } catch (err) {
      onToast(err instanceof Error ? err.message : '删除失败', 'error')
    } finally {
      setBusyAction(null)
    }
  }

  const handleRetryFailed = () => {
    const failedIds = results.filter(r => r.statusCategory === 'failed' || r.statusCategory === 'blocked').map(r => r.id)
    if (failedIds.length === 0) {
      onToast('没有失效书源需要重试', 'info')
      return
    }
    void startCheck(failedIds)
  }

  return (
    <M3Dialog
      open
      onClose={onClose}
      size="xl"
      headline={
        <div className="m3-between">
          <div className="m3-row">
            <Icon name="activity" size={18} className={running ? 'spin' : undefined} />
            <span>{t('source.healthCheckTitle', '书源体检')}</span>
            <M3Tag tone="neutral" size="xs">
              {running ? `${(durationMs / 1000).toFixed(1)}s` : `${stats.total} 源 · ${(durationMs / 1000).toFixed(1)}s`}
            </M3Tag>
          </div>
          <M3IconButton size="sm" onClick={onClose} aria-label="关闭">
            <Icon name="close" size={18} />
          </M3IconButton>
        </div>
      }
    >
      <div className="m3-stack">
        <M3Progress
          indeterminate={running}
          value={progress.total > 0 ? Math.round((progress.checked / progress.total) * 100) : 100}
        />

        <div className="m3-between m3-wrap m3-gap-2-5">
          <div style={{ flex: '1 1 300px', minWidth: 0 }}>
            <M3Tabs
              value={activeTab}
              onChange={value => setActiveTab((value as TabFilter) || 'all')}
              variant="secondary"
              tabs={[
                { value: 'all', label: `全部 (${stats.total})` },
                { value: 'valid', label: `正常 (${stats.valid})` },
                { value: 'slow', label: `迟缓 (${stats.slow})` },
                { value: 'failed', label: `失效 (${stats.failed})` },
              ]}
            />
          </div>
          <M3TextField
            clearable
            icon={<Icon name="search" size={15} />}
            placeholder="筛选结果"
            value={filterQuery}
            onChange={setFilterQuery}
            style={{ width: 220 }}
          />
        </div>

        <div className="m3-between m3-wrap m3-gap-2">
          <div className="m3-row-wrap">
            <M3Button
              size="xs"
              variant="outlined"
              tone="neutral"
              icon={<Icon name="refresh" size={14} className={running ? 'spin' : ''} />}
              onClick={() => void startCheck()}
              disabled={running || busyAction !== null}
            >
              {running ? '体检中…' : '重新全量体检'}
            </M3Button>
            {stats.failed > 0 && !running && (
              <M3Button size="xs" variant="tonal" onClick={handleRetryFailed} disabled={busyAction !== null}>
                重试失效项 ({stats.failed})
              </M3Button>
            )}
          </div>
          {stats.failed > 0 && (
            <div className="m3-row-wrap">
              <M3Button
                size="xs"
                variant="outlined"
                tone="neutral"
                loading={busyAction === 'disable_failed'}
                onClick={() => void handleBatchDisableFailed()}
                disabled={running || busyAction !== null}
              >
                停用失效源 ({stats.failed})
              </M3Button>
              <M3Button
                size="xs"
                variant="tonal"
                tone="danger"
                loading={busyAction === 'delete_failed'}
                onClick={() => void handleBatchDeleteFailed()}
                disabled={running || busyAction !== null}
              >
                删除失效源 ({stats.failed})
              </M3Button>
            </div>
          )}
        </div>

        <div className="m3-stack" style={{ gap: 8, maxHeight: '48vh', overflowY: 'auto' }}>
          {filteredResults.length === 0 ? (
            <div className="m3-body-sm m3-muted" style={{ textAlign: 'center', padding: '28px 0' }}>
              {running ? '检测中…' : '无匹配结果'}
            </div>
          ) : (
            filteredResults.map(item => {
              let tone: M3TagTone = 'success'
              let badgeText = '连通正常'
              if (item.statusCategory === 'slow') {
                tone = 'warning'
                badgeText = '响应较慢'
              } else if (item.statusCategory === 'blocked') {
                tone = 'warning'
                badgeText = '访问受限'
              } else if (item.statusCategory === 'failed') {
                tone = 'error'
                badgeText = '连接失效'
              }

              return (
                <M3Card key={item.id} variant="outlined" style={{ padding: '10px 12px' }}>
                  <div className="m3-between">
                    <div className="m3-stack m3-flex-1 m3-gap-1">
                      <div className="m3-row-wrap m3-gap-1-5">
                        <span className="m3-title-sm m3-truncate">{item.name}</span>
                        <M3Tag tone={tone} size="xs">{badgeText}</M3Tag>
                        {item.latencyMs > 0 && <M3Tag tone="neutral" variant="outlined" size="xs">{item.latencyMs}ms</M3Tag>}
                        {item.statusCode > 0 && <M3Tag tone="neutral" variant="outlined" size="xs">HTTP {item.statusCode}</M3Tag>}
                      </div>
                      <span className="m3-body-xs m3-muted m3-mono m3-truncate" title={item.id}>{item.id}</span>
                      {item.error && (
                        <span className="m3-body-xs" style={{ color: 'var(--mtrl-sys-color-error)' }}>{item.error}</span>
                      )}
                    </div>
                    <M3IconButton size="sm" onClick={() => void startCheck([item.id])} disabled={running} title="单独重测">
                      <Icon name="refresh" size={15} />
                    </M3IconButton>
                  </div>
                </M3Card>
              )
            })
          )}
        </div>
      </div>
    </M3Dialog>
  )
}
