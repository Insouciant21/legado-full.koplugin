import type { ReactNode } from 'react'
import { useEffect } from 'react'
import {
  AppBar,
  NavigationBar,
  NavigationBarItem,
  NavigationRail,
  NavigationRailItem,
} from 'material/react'
import { useTranslation } from 'react-i18next'
import type { AppPage } from './appRoutes'
import { Icon } from './icons'
import { useKindleAutoStatus } from './kindleRealtimeStore'
import { Logo } from './Logo'
import type { ReaderSettings } from './readerSettings'
import { renderIconHtml } from './ui/iconHtml'
import { M3DropdownMenu, M3IconButton } from './ui/m3'

export type { AppPage } from './appRoutes'

export interface AppHeaderProps {
  page: AppPage
  settings: ReaderSettings
  searching?: boolean
  shelfTaskCount?: number
  settingsTaskCount?: number
  onSettingsTaskCountChange?: (count: number) => void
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
  { id: 'shelf', icon: 'library', labelKey: 'header.myReading', fallback: '书架' },
  { id: 'rss', icon: 'rss', labelKey: 'header.rss', fallback: '订阅' },
  { id: 'explore', icon: 'compass', labelKey: 'header.explore', fallback: '发现' },
  { id: 'settings', icon: 'settings', labelKey: 'header.settings', fallback: '设置' },
] as const

export function AppHeader({
  page,
  settings,
  searching,
  shelfTaskCount = 0,
  settingsTaskCount = 0,
  onSettingsTaskCountChange,
  onSettingsChange,
  onNavigate,
  onOpenConfigImport,
  onLogout,
  children,
}: AppHeaderProps) {
  const { t } = useTranslation()
  const devicesAutoStatus = useKindleAutoStatus(true)

  useEffect(() => {
    const publishActive = devicesAutoStatus &&
      ['waiting', 'publishing', 'failed'].includes(devicesAutoStatus.state)
      ? 1
      : 0
    onSettingsTaskCountChange?.(publishActive)
  }, [devicesAutoStatus, onSettingsTaskCountChange])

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

  const resolveBadge = (id: (typeof APP_NAVIGATION)[number]['id']): string | undefined => {
    if (id === 'library' && searching) return ''
    if (id === 'shelf' && shelfTaskCount > 0) return shelfTaskCount > 99 ? '99+' : String(shelfTaskCount)
    if (id === 'settings' && settingsTaskCount > 0) return settingsTaskCount > 99 ? '99+' : String(settingsTaskCount)
    return undefined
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

  const handleNavChange = (event: CustomEvent<{ value: string }>) => {
    const next = event.detail?.value as AppPage | undefined
    if (next && next !== page) onNavigate(next)
  }

  return (
    <div className="m3-app-shell">
      {/* Material 3 Expressive Navigation Rail (Desktop >= 840px) */}
      <aside className="m3-desktop-rail" aria-label={t('header.mainNav')}>
        <NavigationRail
          value={page}
          noToggle
          collapsedWidth={88}
          className="m3-nav-rail"
          header={
            <div className="m3-rail-header">
              <M3IconButton
                variant="standard"
                title={t('login.brand')}
                aria-label={t('login.brand')}
                onClick={() => onNavigate('library')}
              >
                <Logo size={26} />
              </M3IconButton>
            </div>
          }
          onChange={handleNavChange}
        >
          {APP_NAVIGATION.map(item => (
            <NavigationRailItem
              key={item.id}
              value={item.id}
              label={t(item.labelKey, item.fallback)}
              icon={renderIconHtml(<Icon name={item.icon} size={20} />)}
              badge={resolveBadge(item.id)}
            />
          ))}
        </NavigationRail>

        <div className="m3-rail-footer">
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
      </aside>

      {/* Material 3 Expressive App Bar (Mobile & Tablet < 840px) */}
      <header className="m3-mobile-top-bar">
        <AppBar
          type="small"
          headline={t(currentNav.labelKey, currentNav.fallback)}
          noScroll
          className="m3-mobile-app-bar"
          leading={
            <M3IconButton
              variant="standard"
              aria-label={t('login.brand')}
              onClick={() => onNavigate('library')}
            >
              <Logo size={24} />
            </M3IconButton>
          }
          trailing={
            <div className="m3-row" style={{ gap: 2 }}>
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
            </div>
          }
        />
      </header>

      {/* Main Content Workspace */}
      <main className="m3-main-viewport">
        <div className="m3-workspace-surface">{children}</div>
      </main>

      {/* Material 3 Expressive Navigation Bar (Mobile & Tablet < 840px) */}
      <nav className="m3-mobile-bottom-bar" aria-label={t('header.mainNav')}>
        <NavigationBar
          value={page}
          itemLayout="vertical"
          className="m3-mobile-nav-bar"
          onChange={handleNavChange}
        >
          {APP_NAVIGATION.map(item => (
            <NavigationBarItem
              key={item.id}
              value={item.id}
              label={t(item.labelKey, item.fallback)}
              icon={renderIconHtml(<Icon name={item.icon} size={20} />)}
              badge={resolveBadge(item.id)}
            />
          ))}
        </NavigationBar>
      </nav>
    </div>
  )
}
