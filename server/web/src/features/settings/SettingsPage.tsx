import { lazy, Suspense } from 'react'
import type { DeviceTaskTab, SettingsTab } from '../../appRoutes'
import type { BookshelfItem, SourceSummary } from '../../api'
import type { ReaderTheme } from '../../readerSettings'
import { Icon } from '../../icons'
import { M3Card, M3Segmented, M3Spinner, M3Tag } from '../../ui/m3'

const SourcesPage = lazy(() => import('../sources/SourcesPage'))
const RssSourcesPanel = lazy(() => import('../rss/RssSourcesPanel'))
const DevicesPage = lazy(() => import('../devices/DevicesPage'))

type Props = {
  theme: ReaderTheme
  tab: SettingsTab
  onTabChange: (tab: SettingsTab) => void
  deviceTab?: DeviceTaskTab
  onDeviceTabChange?: (tab: DeviceTaskTab) => void
  onOpenShelf?: () => void
  onShelfItemsChange?: (items: BookshelfItem[]) => void
  selectedSource: SourceSummary | null
  onSelectSource: (source: SourceSummary | null) => void
  onSourcesChange: (sources: SourceSummary[]) => void
  selectedRssSourceId?: string | null
  onSelectRssSourceId?: (id: string | null) => void
  taskCount?: number
}

export default function SettingsPage({
  theme,
  tab,
  onTabChange,
  deviceTab,
  onDeviceTabChange,
  onOpenShelf,
  onShelfItemsChange,
  selectedSource,
  onSelectSource,
  onSourcesChange,
  selectedRssSourceId,
  onSelectRssSourceId,
  taskCount = 0,
}: Props) {
  const loadingFallback = (
    <div className="m3-empty-state" style={{ minHeight: 280 }}>
      <div className="m3-row" style={{ gap: 10 }}>
        <M3Spinner size={20} />
        <span className="m3-body-sm m3-muted">正在载入设置面板…</span>
      </div>
    </div>
  )

  return (
    <div className="m3-page m3-stack" style={{ gap: 16 }}>
      <M3Card variant="outlined" className="m3-settings-header-card">
        <div className="m3-between" style={{ flexWrap: 'wrap', gap: 12 }}>
          <div className="m3-row" style={{ gap: 10 }}>
            <Icon name="settings" size={20} />
            <div className="m3-stack" style={{ gap: 2 }}>
              <span className="m3-title-md">设置中心</span>
              <span className="m3-body-xs m3-muted">集中管理书源、订阅源与 Kindle 设备任务</span>
            </div>
            {taskCount > 0 && (
              <M3Tag tone="primary">设备任务 {taskCount}</M3Tag>
            )}
          </div>
          <M3Segmented<SettingsTab>
            value={tab}
            onChange={onTabChange}
            aria-label="设置分区"
            options={[
              { value: 'sources', label: '书源管理', icon: <Icon name="source" size={16} /> },
              { value: 'rss', label: '订阅源管理', icon: <Icon name="rss" size={16} /> },
              { value: 'devices', label: '设备与任务', icon: <Icon name="device" size={16} /> },
            ]}
          />
        </div>
      </M3Card>

      <Suspense fallback={loadingFallback}>
        {tab === 'sources' ? (
          <SourcesPage
            selected={selectedSource}
            onSelect={onSelectSource}
            onSourcesChange={onSourcesChange}
          />
        ) : tab === 'rss' ? (
          <RssSourcesPanel
            selectedId={selectedRssSourceId ?? null}
            onSelectId={onSelectRssSourceId}
          />
        ) : (
          <DevicesPage
            theme={theme}
            tab={deviceTab}
            onTabChange={onDeviceTabChange}
            onOpenShelf={onOpenShelf}
            onShelfItemsChange={onShelfItemsChange}
          />
        )}
      </Suspense>
    </div>
  )
}
