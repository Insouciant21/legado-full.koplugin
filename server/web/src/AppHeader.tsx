import type { ReactNode } from 'react'
import { useEffect, useRef } from 'react'
import type { NavigationBar as MduiNavBarEl } from 'mdui/components/navigation-bar.js'
import type { NavigationRail as MduiNavRailEl } from 'mdui/components/navigation-rail.js'
import { useTranslation } from 'react-i18next'
import { api } from './api'
import type { AppPage } from './appRoutes'
import { Icon } from './icons'
import { Logo } from './Logo'
import type { ReaderSettings } from './readerSettings'
import { M3DropdownMenu, M3IconButton } from './ui/m3'

export type { AppPage } from './appRoutes'

export interface AppHeaderProps {
  page: AppPage
  settings: ReaderSettings
  searching?: boolean
  taskCount?: number
  onTaskCountChange?: (count: number) => void
  onSettingsChange: (next: ReaderSettings) => void
  onNavigate: (page: AppPage) => void
  onOpenConfigImport: () => void
  onLogout: () => void
  children?: ReactNode
}

export const APP_THEMES: ReadonlyArray<{ id: ReaderSettings['theme']; name: string; key: string; icon: 'sun' | 'bookOpen' | 'moon' }> = [
  { id: 'light', name: '晓白', key: 'header.themeLight', icon: 'sun' },
  { id: 'paper', name: '护眼', key: 'header.themePaper', icon: 'bookOpen' },
  { id: 'dark', name: '夜读', key: 'header.themeDark', icon: 'moon' },
]

const APP_NAVIGATION = [
  { id: 'library', icon: 'search', labelKey: 'header.findBooks', fallback: '找书' },
  { id: 'explore', icon: 'compass', labelKey: 'header.explore', fallback: '发现' },
  { id: 'shelf', icon: 'library', labelKey: 'header.myReading', fallback: '书架' },
  { id: 'sources', icon: 'source', labelKey: 'header.sourceCenter', fallback: '书源' },
  { id: 'devices', icon: 'device', labelKey: 'header.devices', fallback: '设备' },
] as const

export function AppHeader({
  page,
  settings,
  searching,
  taskCount = 0,
  onTaskCountChange,
  onSettingsChange,
  onNavigate,
  onOpenConfigImport,
  onLogout,
  children,
}: AppHeaderProps) {
  const { t } = useTranslation()
  const railRef = useRef<MduiNavRailEl | null>(null)
  const barRef = useRef<MduiNavBarEl | null>(null)
  const onNavigateRef = useRef(onNavigate)
  onNavigateRef.current = onNavigate

  useEffect(() => {
    if (railRef.current && railRef.current.value !== page) railRef.current.value = page
    if (barRef.current && barRef.current.value !== page) barRef.current.value = page
  }, [page])

  useEffect(() => {
    const rail = railRef.current
    const bar = barRef.current
    const handleRailChange = () => {
      if (rail?.value && rail.value !== page) onNavigateRef.current(rail.value as AppPage)
    }
    const handleBarChange = () => {
      if (bar?.value && bar.value !== page) onNavigateRef.current(bar.value as AppPage)
    }
    rail?.addEventListener('change', handleRailChange)
    bar?.addEventListener('change', handleBarChange)
    return () => {
      rail?.removeEventListener('change', handleRailChange)
      bar?.removeEventListener('change', handleBarChange)
    }
  }, [page])

  useEffect(() => {
    if (page !== 'devices') return
    const controller = new AbortController()
    let timer = 0
    const poll = async () => {
      try {
        const publish = await api.kindleAutoPublishStatus()
        if (controller.signal.aborted) return
        const publishActive = ['caching', 'waiting', 'publishing', 'blocked', 'failed'].includes(publish.state) ? 1 : 0
        onTaskCountChange?.(publishActive)
      } catch {
        if (!controller.signal.aborted) onTaskCountChange?.(0)
      }
      if (!controller.signal.aborted) timer = window.setTimeout(() => void poll(), 5_000)
    }
    void poll()
    return () => {
      controller.abort()
      window.clearTimeout(timer)
    }
  }, [onTaskCountChange, page])

  const handleLogout = () => {
    if (window.confirm(t('header.logoutConfirm'))) {
      onLogout()
    }
  }

  const handleThemeChange = (theme: ReaderSettings['theme']) => {
    onSettingsChange({ ...settings, theme })
  }

  const cycleTheme = () => {
    const idx = APP_THEMES.findIndex(item => item.id === settings.theme)
    const next = APP_THEMES[(idx + 1) % APP_THEMES.length]
    handleThemeChange(next.id)
  }

  const currentNav = APP_NAVIGATION.find(item => item.id === page) ?? APP_NAVIGATION[0]
  const currentThemeMeta = APP_THEMES.find(item => item.id === settings.theme) ?? APP_THEMES[0]

  const renderBadge = (id: (typeof APP_NAVIGATION)[number]['id']) => {
    if (id === 'library' && searching) {
      return <mdui-badge slot="badge" variant="small" />
    }
    if ((id === 'shelf' || id === 'devices') && taskCount > 0) {
      return <mdui-badge slot="badge">{taskCount > 99 ? '99+' : taskCount}</mdui-badge>
    }
    return null
  }

  const overflowItems = [
    ...APP_THEMES.map(item => ({
      key: `theme-${item.id}`,
      label: `${t(item.key, item.name)}${settings.theme === item.id ? ' ✓' : ''}`,
      icon: <Icon name={item.icon} size={16} />,
      onClick: () => handleThemeChange(item.id),
    })),
    {
      key: 'import',
      label: t('header.webdav', '备份导入'),
      icon: <Icon name="importFile" size={16} />,
      dividerBefore: true,
      onClick: onOpenConfigImport,
    },
    {
      key: 'logout',
      label: t('header.logout', '退出登录'),
      icon: <Icon name="logOut" size={16} />,
      danger: true,
      onClick: handleLogout,
    },
  ]

  return (
    <div className="m3-app-shell">
      {/* Material 3 Navigation Rail (Desktop >= 840px) */}
      <aside className="m3-desktop-rail" aria-label={t('header.mainNav')}>
        <mdui-navigation-rail
          ref={railRef as unknown as React.Ref<HTMLElement>}
          value={page}
          alignment="start"
          contained
          style={{
            height: '100%',
            backgroundColor: 'var(--canvas)',
            width: 84,
          }}
        >
          <div slot="top" style={{ display: 'flex', justifyContent: 'center', padding: '12px 0 8px' }}>
            <M3IconButton
              variant="standard"
              title={t('login.brand')}
              aria-label={t('login.brand')}
              onClick={() => onNavigate('library')}
            >
              <Logo size={26} />
            </M3IconButton>
          </div>

          {APP_NAVIGATION.map(item => (
            <mdui-navigation-rail-item
              key={item.id}
              value={item.id}
              onClick={() => onNavigate(item.id)}
            >
              <span slot="icon" className="m3-slot-icon">
                <Icon name={item.icon} size={20} />
              </span>
              {renderBadge(item.id)}
              {t(item.labelKey, item.fallback)}
            </mdui-navigation-rail-item>
          ))}

          <div
            slot="bottom"
            style={{
              display: 'flex',
              flexDirection: 'column',
              alignItems: 'center',
              gap: 4,
              paddingBottom: 14,
            }}
          >
            <M3IconButton
              variant="standard"
              title={`切换主题（当前：${t(currentThemeMeta.key, currentThemeMeta.name)}）`}
              aria-label={t(currentThemeMeta.key, currentThemeMeta.name)}
              onClick={cycleTheme}
            >
              <Icon name={currentThemeMeta.icon} size={19} />
            </M3IconButton>
            <M3IconButton
              variant="standard"
              title={t('header.webdav', '备份导入')}
              aria-label={t('header.webdav', '备份导入')}
              onClick={onOpenConfigImport}
            >
              <Icon name="importFile" size={19} />
            </M3IconButton>
            <M3IconButton
              variant="standard"
              tone="danger"
              title={t('header.logout', '退出登录')}
              aria-label={t('header.logout', '退出登录')}
              onClick={handleLogout}
            >
              <Icon name="logOut" size={19} />
            </M3IconButton>
          </div>
        </mdui-navigation-rail>
      </aside>

      {/* Material 3 Top App Bar (Mobile & Tablet < 840px) */}
      <header className="m3-mobile-top-bar">
        <mdui-top-app-bar variant="small" style={{ position: 'static', backgroundColor: 'var(--canvas)' }}>
          <M3IconButton
            variant="standard"
            aria-label={t('login.brand')}
            onClick={() => onNavigate('library')}
          >
            <Logo size={24} />
          </M3IconButton>
          <mdui-top-app-bar-title style={{ fontSize: '1.05rem', fontWeight: 500 }}>
            {t(currentNav.labelKey, currentNav.fallback)}
          </mdui-top-app-bar-title>
          <div style={{ flexGrow: 1 }} />
          <M3IconButton
            variant="standard"
            title={t(currentThemeMeta.key, currentThemeMeta.name)}
            onClick={cycleTheme}
          >
            <Icon name={currentThemeMeta.icon} size={19} />
          </M3IconButton>
          <M3DropdownMenu
            placement="bottom-end"
            trigger={
              <M3IconButton variant="standard" aria-label={t('header.openMenu')}>
                <Icon name="more" size={20} />
              </M3IconButton>
            }
            items={overflowItems}
          />
        </mdui-top-app-bar>
      </header>

      {/* Main Content Workspace */}
      <main className="m3-main-viewport">
        <div className="m3-workspace-surface">{children}</div>
      </main>

      {/* Material 3 Bottom Navigation Bar (Mobile & Tablet < 840px) */}
      <nav className="m3-mobile-bottom-bar" aria-label={t('header.mainNav')}>
        <mdui-navigation-bar
          ref={barRef as unknown as React.Ref<HTMLElement>}
          value={page}
          label-visibility="labeled"
          style={{ position: 'static', backgroundColor: 'var(--canvas)' }}
        >
          {APP_NAVIGATION.map(item => (
            <mdui-navigation-bar-item
              key={item.id}
              value={item.id}
              onClick={() => onNavigate(item.id)}
            >
              <span slot="icon" className="m3-slot-icon">
                <Icon name={item.icon} size={20} />
              </span>
              {renderBadge(item.id)}
              {t(item.labelKey, item.fallback)}
            </mdui-navigation-bar-item>
          ))}
        </mdui-navigation-bar>
      </nav>
    </div>
  )
}
