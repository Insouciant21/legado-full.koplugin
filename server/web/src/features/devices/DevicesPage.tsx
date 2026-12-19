import type { BookshelfItem } from '../../api'
import type { DeviceTaskTab } from '../../appRoutes'
import { KindleDevicesModal } from '../../KindleDevicesModal'
import type { ReaderTheme } from '../../readerSettings'

export default function DevicesPage({
  theme,
  tab,
  onTabChange,
  onOpenShelf,
  onShelfItemsChange,
}: {
  theme: ReaderTheme
  tab?: DeviceTaskTab
  onTabChange?: (tab: DeviceTaskTab) => void
  onOpenShelf?: () => void
  onShelfItemsChange?: (items: BookshelfItem[]) => void
}) {
  return (
    <main className="devices-page">
      <KindleDevicesModal
        theme={theme}
        mode="page"
        tab={tab}
        onTabChange={onTabChange}
        onOpenShelf={onOpenShelf}
        onShelfItemsChange={onShelfItemsChange}
      />
    </main>
  )
}

