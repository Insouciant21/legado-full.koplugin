import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { api, type ImportResponse, type NetworkImportPreview } from './api'
import { Icon } from './icons'
import {
  M3Alert,
  M3Button,
  M3Card,
  M3Checkbox,
  M3Dialog,
  M3DropdownMenu,
  M3IconButton,
  M3Select,
  M3Tag,
  M3TextField,
} from './ui/m3'

const NO_GROUP = ''
const NEW_GROUP = '\u0000new'

interface NetworkImportModalProps {
  mode?: 'book' | 'rss'
  initialUrl?: string
  initialPreview?: NetworkImportPreview | null
  localLabel?: string
  groups?: string[]
  onClose: () => void
  onImported?: (result: ImportResponse) => void
  onToast: (message: string, type?: 'info' | 'success' | 'error') => void
}

export const NetworkImportModal: React.FC<NetworkImportModalProps> = ({
  mode = 'book',
  initialUrl,
  initialPreview = null,
  localLabel,
  groups = [],
  onClose,
  onImported,
  onToast,
}) => {
  const { t } = useTranslation()
  const isRss = mode === 'rss'
  const itemLabel = isRss ? '订阅源' : '书源'
  const localMode = initialPreview !== null
  const [url, setUrl] = useState(initialUrl ?? '')
  const [fetching, setFetching] = useState(false)
  const [committing, setCommitting] = useState(false)
  const [preview, setPreview] = useState<NetworkImportPreview | null>(initialPreview)
  const [selected, setSelected] = useState<Set<number>>(
    () => new Set((initialPreview?.sources ?? []).filter(item => item.status !== 'invalid').map(item => item.index)),
  )
  const [detailIndex, setDetailIndex] = useState<number | null>(null)
  const [groupOpen, setGroupOpen] = useState(false)
  const [groupChoice, setGroupChoice] = useState<string>(NO_GROUP)
  const [newGroupName, setNewGroupName] = useState('')
  const autoFetchedRef = useRef(false)

  const effectiveGroup = groupChoice === NEW_GROUP ? newGroupName.trim() : groupChoice

  const runPreview = useCallback(async (target: string) => {
    const value = target.trim()
    if (!value) {
      onToast(isRss ? '请填写订阅源地址' : t('source.networkImportUrlRequired', '请填写书源地址'), 'info')
      return
    }
    setFetching(true)
    try {
      const result = isRss
        ? await api.previewRssUrlImport(value)
        : await api.previewNetworkImport(value)
      setPreview(result)
      setSelected(new Set(result.sources.filter(item => item.status !== 'invalid').map(item => item.index)))
      setDetailIndex(null)
    } catch (error) {
      setPreview(null)
      setSelected(new Set())
      onToast(error instanceof Error ? error.message : t('source.networkImportFailed', '拉取失败'), 'error')
    } finally {
      setFetching(false)
    }
  }, [isRss, onToast, t])

  useEffect(() => {
    if (localMode || autoFetchedRef.current || !initialUrl?.trim()) return
    autoFetchedRef.current = true
    void runPreview(initialUrl)
  }, [initialUrl, localMode, runPreview])

  const selectable = useMemo(
    () => (preview?.sources ?? []).filter(item => item.status !== 'invalid'),
    [preview],
  )

  const toggleOne = (index: number) => {
    setSelected(prev => {
      const next = new Set(prev)
      if (next.has(index)) next.delete(index)
      else next.add(index)
      return next
    })
  }

  const selectAll = () => setSelected(new Set(selectable.map(item => item.index)))
  const clearAll = () => setSelected(new Set())
  const invert = () => setSelected(prev => new Set(selectable.map(i => i.index).filter(index => !prev.has(index))))

  const handleConfirm = async () => {
    if (!preview) return
    const indexes = [...selected].sort((a, b) => a - b)
    if (indexes.length === 0) {
      onToast(isRss ? '请先勾选要导入的订阅源' : t('source.networkImportEmptySelection', '请先勾选要导入的书源'), 'info')
      return
    }
    setCommitting(true)
    try {
      const result = isRss
        ? await api.commitRssImport(preview.token, indexes, effectiveGroup || null)
        : await api.commitNetworkImport(preview.token, indexes, effectiveGroup || null)
      onToast(`导入完成：新增 ${result.imported} 个，更新 ${result.updated} 个`, 'success')
      onImported?.(result)
      onClose()
    } catch (error) {
      onToast(error instanceof Error ? error.message : t('source.networkImportCommitFailed', '导入失败'), 'error')
    } finally {
      setCommitting(false)
    }
  }

  const groupLabel = effectiveGroup || t('source.networkImportKeepGroup', '沿用原分组')

  return (
    <M3Dialog
      open
      onClose={onClose}
      size="lg"
      zIndex={2650}
      headline={
        <div className="m3-between" style={{ flexWrap: 'wrap', gap: 8 }}>
          <div className="m3-row" style={{ gap: 8 }}>
            <Icon name="cloudDownload" size={18} />
            <span>{isRss ? `导入${itemLabel}` : t('source.networkImportTitle', '导入书源')}</span>
          </div>
          <div className="m3-row" style={{ gap: 6 }}>
            <M3Button
              size="xs"
              variant={effectiveGroup ? 'tonal' : 'outlined'}
              tone={effectiveGroup ? 'primary' : 'neutral'}
              icon={<Icon name="folder" size={14} />}
              onClick={() => setGroupOpen(o => !o)}
            >
              {effectiveGroup ? `分组：${groupLabel}` : '目标分组'}
            </M3Button>
            <M3DropdownMenu
              trigger={
                <M3IconButton size="sm" aria-label={t('common.more', '更多')}>
                  <Icon name="more" size={16} />
                </M3IconButton>
              }
              items={[
                { key: 'all', label: '全选', icon: <Icon name="check" size={14} />, onClick: selectAll },
                { key: 'none', label: '取消全选', icon: <Icon name="close" size={14} />, onClick: clearAll },
                { key: 'invert', label: '反选', icon: <Icon name="refresh" size={14} />, onClick: invert },
              ]}
            />
            <M3IconButton size="sm" onClick={onClose} aria-label={t('common.close', '关闭')}>
              <Icon name="close" size={18} />
            </M3IconButton>
          </div>
        </div>
      }
      actions={
        <>
          <M3Button variant="outlined" tone="neutral" onClick={onClose}>
            {t('common.cancel', '取消')}
          </M3Button>
          <M3Button variant="filled" loading={committing} disabled={!preview || committing || fetching} onClick={() => void handleConfirm()}>
            {committing ? '导入中…' : '确认导入'}
          </M3Button>
        </>
      }
    >
      <div className="m3-stack" style={{ gap: 12 }}>
        {groupOpen && (
          <div className="m3-surface-box m3-grid-2">
            <M3Select
              label="目标分组"
              value={groupChoice}
              onChange={v => setGroupChoice(v ?? NO_GROUP)}
              options={[
                { value: NO_GROUP, label: '沿用原分组' },
                ...groups.filter(Boolean).map(name => ({ value: name, label: name })),
                { value: NEW_GROUP, label: '新建分组…' },
              ]}
            />
            {groupChoice === NEW_GROUP && (
              <M3TextField
                label="新分组名称"
                placeholder="输入新分组名"
                value={newGroupName}
                onChange={setNewGroupName}
              />
            )}
          </div>
        )}

        {localMode ? (
          <M3TextField
            value={localLabel ?? t('source.localImportLabel', '本地文件')}
            readonly
            disabled
            icon={<Icon name="file" size={16} />}
          />
        ) : (
          <div className="m3-row">
            <M3TextField
              style={{ flex: 1 }}
              placeholder="https://example.com/book-sources.json"
              value={url}
              icon={<Icon name="globe" size={16} />}
              onChange={val => {
                setUrl(val)
                setPreview(null)
                setSelected(new Set())
              }}
              onKeyDown={event => { if (event.key === 'Enter') void runPreview(url) }}
            />
            <M3Button
              variant="filled"
              loading={fetching}
              icon={<Icon name="cloudDownload" size={15} />}
              onClick={() => void runPreview(url)}
            >
              {fetching ? '拉取中…' : '拉取'}
            </M3Button>
          </div>
        )}

        {preview && (
          <div className="m3-stack" style={{ gap: 10 }}>
            <M3Alert tone="info">
              共 {preview.total} 条：新增 {preview.newCount}，更新 {preview.updateCount}，不可导入 {preview.invalidCount}
            </M3Alert>

            <div className="m3-stack" style={{ gap: 6, maxHeight: 340, overflowY: 'auto' }}>
              {preview.sources.map(item => {
                const invalid = item.status === 'invalid'
                const checked = selected.has(item.index)
                const expanded = detailIndex === item.index && !invalid
                return (
                  <M3Card key={item.index} variant="outlined" style={{ padding: '8px 12px', opacity: invalid ? 0.65 : 1 }}>
                    <div className="m3-between">
                      <M3Checkbox
                        checked={checked}
                        disabled={invalid}
                        onChange={() => toggleOne(item.index)}
                        label={<span className="m3-body-sm m3-truncate" style={{ fontWeight: 500 }}>{item.name}</span>}
                      />
                      <div className="m3-row" style={{ gap: 6 }}>
                        <M3Tag tone={invalid ? 'error' : item.status === 'update' ? 'primary' : 'success'} size="xs">
                          {invalid ? '不可导入' : item.status === 'update' ? '更新' : '新增'}
                        </M3Tag>
                        {invalid ? (
                          <span className="m3-body-xs m3-truncate" style={{ maxWidth: 140, color: 'rgb(var(--mdui-color-error))' }} title={item.reason ?? undefined}>
                            {item.reason}
                          </span>
                        ) : (
                          <M3IconButton size="sm" onClick={() => setDetailIndex(detailIndex === item.index ? null : item.index)} title="查看详情">
                            <Icon name="chevronDown" size={15} />
                          </M3IconButton>
                        )}
                      </div>
                    </div>
                    {expanded && (
                      <div className="m3-body-xs m3-muted m3-mono" style={{ paddingTop: 6, wordBreak: 'break-all' }}>
                        地址：{item.url || '—'}
                      </div>
                    )}
                  </M3Card>
                )
              })}
            </div>

            <div>
              <M3Button
                size="xs"
                variant="tonal"
                tone="neutral"
                disabled={selectable.length === 0}
                onClick={selectable.length > 0 && selected.size === selectable.length ? clearAll : selectAll}
              >
                {selectable.length > 0 && selected.size === selectable.length
                  ? `取消全选（${selected.size}/${selectable.length}）`
                  : `全选（${selected.size}/${selectable.length}）`}
              </M3Button>
            </div>
          </div>
        )}
      </div>
    </M3Dialog>
  )
}
