import type { DeviceTaskTab } from '../../appRoutes'
import { KindleDevicesModal } from '../../KindleDevicesModal'
import type { ReaderTheme } from '../../readerSettings'

export default function DevicesPage({
  theme,
  tab,
  onTabChange,
  onOpenShelf,
}: {
  theme: ReaderTheme
  tab?: DeviceTaskTab
  onTabChange?: (tab: DeviceTaskTab) => void
  onOpenShelf?: () => void
}) {
  return (
    <main className="devices-page">
      <KindleDevicesModal
        theme={theme}
        mode="page"
        tab={tab}
        onTabChange={onTabChange}
        onOpenShelf={onOpenShelf}
      />
    </main>
  )
}

