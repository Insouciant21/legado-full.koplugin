export type AppPage = 'library' | 'explore' | 'rss' | 'shelf' | 'settings' | 'reader'
export type SettingsTab = 'sources' | 'rss' | 'devices'
export type DeviceTaskTab = 'devices' | 'cache' | 'sync' | 'publish'

const PAGE_PATHS: Record<AppPage, string> = {
  library: '/',
  explore: '/explore/',
  rss: '/rss/',
  shelf: '/library/',
  settings: '/settings/',
  reader: '/reader/',
}

const LEGACY_HASH_PAGES = new Set<AppPage>(['library', 'explore', 'rss', 'shelf', 'settings', 'reader'])

function normalizePath(pathname: string): string {
  if (!pathname || pathname === '/') return '/'
  return pathname.endsWith('/') ? pathname : `${pathname}/`
}

export function pageFromPath(pathname: string, hash = ''): AppPage {
  const normalized = normalizePath(pathname)
  if (normalized === '/sources/' || normalized === '/devices/') {
    return 'settings'
  }
  const matched = (Object.keys(PAGE_PATHS) as AppPage[]).find(page => PAGE_PATHS[page] === normalized)
  if (matched) return matched

  const legacy = hash.replace(/^#/, '')
  if (legacy === 'sources' || legacy === 'devices') return 'settings'
  if (LEGACY_HASH_PAGES.has(legacy as AppPage)) return legacy as AppPage
  return 'library'
}

export function settingsTabFromLocation(pathname: string, search = '', hash = ''): SettingsTab {
  const params = new URLSearchParams(search)
  const tabParam = params.get('tab')
  if (tabParam === 'sources' || tabParam === 'rss' || tabParam === 'devices') {
    return tabParam
  }
  const normalized = normalizePath(pathname)
  if (normalized === '/devices/') return 'devices'
  if (normalized === '/sources/') return 'sources'
  const legacy = hash.replace(/^#/, '')
  if (legacy === 'devices') return 'devices'
  if (legacy === 'sources') return 'sources'
  return 'sources'
}

export function deviceTaskTabFromLocation(search = ''): DeviceTaskTab {
  const section = new URLSearchParams(search).get('section')
  if (section === 'cache' || section === 'sync' || section === 'publish' || section === 'devices') {
    return section
  }
  return 'devices'
}

export function pathForPage(page: AppPage): string {
  return PAGE_PATHS[page]
}

export function pathForSettingsTab(tab: SettingsTab, section?: DeviceTaskTab): string {
  const params = new URLSearchParams({ tab })
  if (tab === 'devices' && section && section !== 'devices') {
    params.set('section', section)
  }
  return `${PAGE_PATHS.settings}?${params.toString()}`
}
