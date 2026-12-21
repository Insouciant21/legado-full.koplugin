import { useEffect, useMemo, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { api, SourceSummary, UNGROUPED_SOURCE_GROUP } from './api'
import { Icon } from './icons'
import { M3Alert, M3Button, M3Checkbox, M3Dialog, M3List, M3ListItem, M3Spinner, M3Tag, M3TextField } from './ui/m3'

export interface SearchScopePickerModalProps {
  selectedGroups: string[]
  selectedSourceIds: string[]
  onApply: (groups: string[], sourceIds: string[]) => void
  onClose: () => void
}

export function selectedGroupForSource(item: Pick<SourceSummary, 'group'>, selectedGroups: string[]) {
  const group = item.group?.trim() || UNGROUPED_SOURCE_GROUP
  return selectedGroups.find(selected => selected.toLowerCase() === group.toLowerCase())
}

export function expandGroupWithoutSource(
  selectedGroups: string[],
  selectedSourceIds: string[],
  group: string,
  excludedSourceId: string,
  groupMemberIds: string[],
) {
  return {
    groups: selectedGroups.filter(item => item !== group),
    sourceIds: [...new Set([
      ...selectedSourceIds.filter(id => id !== excludedSourceId),
      ...groupMemberIds.filter(id => id !== excludedSourceId),
    ])],
  }
}

export function SearchScopePickerModal({
  selectedGroups,
  selectedSourceIds,
  onApply,
  onClose,
}: SearchScopePickerModalProps) {
  const { t } = useTranslation()
  const [draftGroups, setDraftGroups] = useState<string[]>(selectedGroups)
  const [draftSourceIds, setDraftSourceIds] = useState<string[]>(selectedSourceIds)
  const [query, setQuery] = useState('')
  const [items, setItems] = useState<SourceSummary[]>([])
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const [retry, setRetry] = useState(0)
  const [pendingSourceId, setPendingSourceId] = useState<string | null>(null)

  useEffect(() => {
    const trimmed = query.trim()
    const controller = new AbortController()
    setLoading(true)
    setError('')
    void api.sourcePicker(trimmed, [], controller.signal)
      .then(result => setItems(result.items))
      .catch(err => {
        if (controller.signal.aborted) return
        setItems([])
        setError(err instanceof Error ? err.message : t('search.scopePickerLoadFailed', '书源查询失败'))
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false)
      })
    return () => controller.abort()
  }, [query, retry, t])

  const selectedSet = useMemo(() => new Set(draftSourceIds), [draftSourceIds])

  const toggleSource = async (item: SourceSummary) => {
    const selectedGroup = selectedGroupForSource(item, draftGroups)
    if (!selectedGroup) {
      setDraftSourceIds(previous => previous.includes(item.id)
        ? previous.filter(id => id !== item.id)
        : [...previous, item.id])
      return
    }

    setPendingSourceId(item.id)
    setError('')
    try {
      const result = await api.sourcePicker('', [selectedGroup])
      const next = expandGroupWithoutSource(
        draftGroups,
        draftSourceIds,
        selectedGroup,
        item.id,
        result.items.map(source => source.id),
      )
      setDraftGroups(next.groups)
      setDraftSourceIds(next.sourceIds)
    } catch (err) {
      setError(err instanceof Error ? err.message : t('search.scopePickerLoadFailed', '书源查询失败'))
    } finally {
      setPendingSourceId(null)
    }
  }

  const clear = () => {
    setDraftGroups([])
    setDraftSourceIds([])
  }

  return (
    <M3Dialog
      open
      onClose={onClose}
      size="lg"
      headline={t('search.scopePickerTitle', '选择搜索范围')}
      actions={
        <>
          <span className="m3-body-xs m3-muted" style={{ marginRight: 'auto' }}>
            {draftGroups.length} 分组 · {draftSourceIds.length} 书源
          </span>
          <M3Button size="sm" variant="text" tone="neutral" disabled={pendingSourceId !== null} onClick={clear}>
            {t('common.clear', '清空')}
          </M3Button>
          <M3Button size="sm" variant="outlined" tone="neutral" onClick={onClose}>
            {t('common.cancel', '取消')}
          </M3Button>
          <M3Button
            size="sm"
            variant="filled"
            disabled={pendingSourceId !== null}
            onClick={() => {
              onApply(draftGroups, draftSourceIds)
              onClose()
            }}
          >
            {t('common.apply', '应用')}
          </M3Button>
        </>
      }
    >
      <div className="m3-stack">
        <M3TextField
          autoFocus
          clearable
          icon={<Icon name="search" size={16} />}
          value={query}
          onChange={setQuery}
          placeholder={t('search.scopePickerSearchPlaceholder', '筛选书源')}
          aria-label={t('search.scopePickerSearchPlaceholder', '筛选书源')}
        />

        <div style={{ maxHeight: 360, overflowY: 'auto' }} aria-live="polite">
          {loading && (
            <div className="m3-row" style={{ justifyContent: 'center', padding: '32px 0' }}>
              <M3Spinner size={24} />
            </div>
          )}
          {!loading && error && (
            <M3Alert
              tone="error"
              icon={<Icon name="alert" size={16} />}
              action={
                <M3Button size="xs" variant="tonal" tone="danger" onClick={() => setRetry(value => value + 1)}>
                  {t('common.retry', '重试')}
                </M3Button>
              }
            >
              {error}
            </M3Alert>
          )}
          {!loading && !error && items.length === 0 && (
            <div className="m3-body-sm m3-muted" style={{ textAlign: 'center', padding: '32px 0' }}>
              {t('search.scopePickerNoSources', '没有匹配的书源')}
            </div>
          )}
          {!loading && !error && items.length > 0 && (
            <M3List>
              {items.map(item => {
                const checked = selectedSet.has(item.id) || selectedGroupForSource(item, draftGroups) !== undefined
                return (
                  <M3ListItem
                    key={item.id}
                    rounded
                    clickable
                    active={checked}
                    description={item.url}
                    onClick={() => {
                      if (pendingSourceId === null) void toggleSource(item)
                    }}
                    icon={
                      <span onClick={e => e.stopPropagation()}>
                        <M3Checkbox
                          checked={checked}
                          disabled={pendingSourceId !== null}
                          aria-label={`选择搜索书源 ${item.name}`}
                          onChange={() => void toggleSource(item)}
                        />
                      </span>
                    }
                    endIcon={
                      <M3Tag tone="neutral" size="xs">
                        {item.group || t('search.scopeUngrouped', '未分组')}
                      </M3Tag>
                    }
                  >
                    <span className="m3-truncate m3-block">{item.name}</span>
                  </M3ListItem>
                )
              })}
            </M3List>
          )}
        </div>
      </div>
    </M3Dialog>
  )
}
