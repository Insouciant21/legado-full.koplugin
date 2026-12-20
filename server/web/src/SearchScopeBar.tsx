import { useTranslation } from 'react-i18next'
import { SourceGroupSummary, SourceSummary, UNGROUPED_SOURCE_GROUP } from './api'
import { Icon } from './icons'
import { M3ChipSet, M3Select, type M3ChipSetItem } from './ui/m3'

export function removeGroupSourceOverrides(selectedSourceIds: string[], groupMemberIds: string[]) {
  const members = new Set(groupMemberIds)
  return selectedSourceIds.filter(id => !members.has(id))
}

export interface SearchScopeBarProps {
  groups: SourceGroupSummary[]
  sources?: SourceSummary[]
  selectedGroups?: string[]
  selectedSourceIds?: string[]
  selectedGroup?: string
  selectedSourceId?: string
  onSelectAll: () => void
  onToggleGroup?: (group: string) => void
  onOpenPicker?: () => void
  onSelectGroup?: (group: string) => void
  onSelectSource?: (sourceId: string) => void
}

export function SearchScopeBar({
  groups,
  sources,
  selectedGroups,
  selectedSourceIds,
  selectedGroup = '',
  selectedSourceId = '',
  onSelectAll,
  onToggleGroup,
  onOpenPicker,
  onSelectGroup,
  onSelectSource,
}: SearchScopeBarProps) {
  const { t } = useTranslation()
  const effectiveGroups = selectedGroups ?? (selectedGroup ? [selectedGroup] : [])
  const effectiveSourceIds = selectedSourceIds ?? (selectedSourceId ? [selectedSourceId] : [])
  const groupSet = new Set(effectiveGroups)
  const allSelected = effectiveGroups.length === 0 && effectiveSourceIds.length === 0
  const hasCustomScope = effectiveGroups.length > 0 || effectiveSourceIds.length > 0
  const pickerLabel = effectiveGroups.length > 0 && effectiveSourceIds.length > 0
    ? t('search.scopeMixed', '{{groups}} 分组 + {{sources}} 源', { groups: effectiveGroups.length, sources: effectiveSourceIds.length })
    : effectiveGroups.length > 0
      ? effectiveGroups.map(group => group === UNGROUPED_SOURCE_GROUP ? t('search.scopeUngrouped', '未分组') : group).join('、')
      : effectiveSourceIds.length > 0
        ? t('search.scopeSelectedSources', '已选 {{count}} 源', { count: effectiveSourceIds.length })
        : t('search.scopePickSources', '选择书源')

  const toggleGroup = onToggleGroup ?? onSelectGroup ?? (() => undefined)

  const chipItems: M3ChipSetItem[] = [
    ...(onOpenPicker
      ? [{
          key: '__picker__',
          label: pickerLabel,
          variant: 'assist' as const,
          elevated: hasCustomScope,
          icon: <Icon name="sliders" size={14} />,
          onClick: onOpenPicker,
          title: t('search.scopePickerAria', '打开搜索范围选择器'),
        }]
      : []),
    {
      key: '__all__',
      label: t('search.scopeAll'),
      variant: 'filter',
      selected: allSelected,
      onClick: onSelectAll,
    },
    ...groups.map(group => ({
      key: `group:${group.name}`,
      label: `${group.name} (${group.enabledCount})`,
      variant: 'filter' as const,
      selected: groupSet.has(group.name),
      onClick: () => toggleGroup(group.name),
    })),
    {
      key: '__ungrouped__',
      label: t('search.scopeUngrouped'),
      variant: 'filter',
      selected: groupSet.has(UNGROUPED_SOURCE_GROUP),
      onClick: () => toggleGroup(UNGROUPED_SOURCE_GROUP),
    },
  ]

  return (
    <div className="m3-row-wrap" role="group" aria-label={t('search.scopeLabel')}>
      <M3ChipSet
        selection="multiple"
        aria-label={t('search.scopeLabel')}
        items={chipItems}
      />
      {!onOpenPicker && sources && onSelectSource ? (
        <M3Select
          aria-label={t('search.singleSourceAria')}
          value={selectedSourceId}
          onChange={onSelectSource}
          style={{ width: 180 }}
          options={[
            { value: '', label: t('search.unlimited') },
            ...sources.map(source => ({ value: source.id, label: source.name })),
          ]}
        />
      ) : null}
    </div>
  )
}
