import { lazy, Suspense, useCallback, useEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import '../ui/m3Boot'
import { api, BookDetails, BookshelfItem, Chapter, setCsrfToken, SourceSummary } from '../api'
import { AppHeader } from '../AppHeader'
import {
  deviceTaskTabFromLocation,
  pageFromPath,
  pathForPage,
  pathForSettingsTab,
  settingsTabFromLocation,
  type AppPage,
  type DeviceTaskTab,
  type SettingsTab,
} from '../appRoutes'
import { ConfigImportModal } from '../ConfigImportModal'
import { ErrorBoundary } from '../ErrorBoundary'
import { kindleRealtimeStore } from '../kindleRealtimeStore'
import { parseBookVariables } from '../lib/bookVariables'
import { Login } from '../Login'
import type { OpenBook } from '../openBook'
import { flushOfflineProgress, getShelfSnapshot } from '../offlineStorage'
import { PwaManager } from '../PwaManager'
import { loadMediaReaderState, loadReaderSettings, ReaderSettings, saveReaderSettings } from '../readerSettings'
import { cleanAuthor, cleanTitle } from '../searchFilters'
import { useSearchStore } from '../searchStore'
import { applyThemeClasses } from '../theme'
import { cancelAllConfirmDialogs, ConfirmDialogHost, isConfirmDialogOpen } from '../ConfirmDialog'
import { toast, ToastContainer } from '../Toast'
import { M3Spinner } from '../ui/m3'
import { VerificationPanel } from '../VerificationPanel'
import '../i18n'

const LibraryPage = lazy(() => import('../features/library/LibraryPage'))
const ExplorePage = lazy(() => import('../features/explore/ExplorePage'))
const RssPage = lazy(() => import('../features/rss/RssPage'))
const ShelfPage = lazy(() => import('../features/shelf/ShelfPage'))
const SettingsPage = lazy(() => import('../features/settings/SettingsPage'))
const ReaderPage = lazy(() => import('../features/reader/ReaderPage'))

type Page = AppPage
const readerStorageKey = 'legado-open-book-v1'
const PAGE_TITLES: Record<Page, string> = {
  library: '找书 · 阅读',
  explore: '发现 · 阅读',
  rss: '订阅 · 阅读',
  shelf: '书架 · 阅读',
  settings: '设置 · 阅读',
  reader: '阅读正文 · 阅读',
}

function countShelfTasks(items: BookshelfItem[], refreshRunning: boolean): number {
  let count = refreshRunning ? 1 : 0
  for (const item of items) {
    if (
      item.cacheState === 'pending' ||
      item.cacheState === 'caching' ||
      item.cacheState === 'failed' ||
      item.cacheState === 'paused' ||
      item.updateError
    ) {
      count += 1
    }
  }
  return count
}

export default function App() {
  const { t } = useTranslation()
  const [ready, setReady] = useState(false)
  const [authenticated, setAuthenticated] = useState(false)
  const [settings, setSettings] = useState<ReaderSettings>(loadReaderSettings)
  const [page, setPage] = useState<Page>(() => pageFromPath(location.pathname, location.hash))
  const [settingsTab, setSettingsTab] = useState<SettingsTab>(() =>
    settingsTabFromLocation(location.pathname, location.search, location.hash),
  )
  const [deviceTaskTab, setDeviceTaskTab] = useState<DeviceTaskTab>(() =>
    deviceTaskTabFromLocation(location.search),
  )
  const [selectedRssSourceId, setSelectedRssSourceId] = useState<string | null>(null)
  const [readerReturnPage, setReaderReturnPage] = useState<Page>('shelf')
  const [configImportOpen, setConfigImportOpen] = useState(false)
  const [dataRefreshVersion, setDataRefreshVersion] = useState(0)
  const [shelfTaskCount, setShelfTaskCount] = useState(0)
  const [settingsTaskCount, setSettingsTaskCount] = useState(0)
  const shelfItemsRef = useRef<BookshelfItem[]>([])
  const shelfRefreshRunningRef = useRef(false)
  const [sources, setSources] = useState<SourceSummary[]>([])
  const [selected, setSelected] = useState<SourceSummary | null>(null)
  const [reader, setReader] = useState<{ book: OpenBook; index: number } | null>(() => {
    try {
      return loadMediaReaderState<{ book: OpenBook; index: number }>(sessionStorage, readerStorageKey)
    } catch {
      return null
    }
  })
  const search = useSearchStore()
  const authCheckSeqRef = useRef(0)

  const syncShelfTaskCount = useCallback(() => {
    setShelfTaskCount(countShelfTasks(shelfItemsRef.current, shelfRefreshRunningRef.current))
  }, [])

  const handleShelfItemsChange = useCallback((nextItems: BookshelfItem[]) => {
    shelfItemsRef.current = nextItems
    syncShelfTaskCount()
  }, [syncShelfTaskCount])

  const handleShelfRefreshRunningChange = useCallback((running: boolean) => {
    shelfRefreshRunningRef.current = running
    syncShelfTaskCount()
  }, [syncShelfTaskCount])

  const clearSessionState = useCallback(() => {
    cancelAllConfirmDialogs(false)
    authCheckSeqRef.current += 1
    shelfItemsRef.current = []
    shelfRefreshRunningRef.current = false
    setShelfTaskCount(0)
    setSettingsTaskCount(0)
    setCsrfToken(null)
    setAuthenticated(false)
  }, [])

  useEffect(() => {
    saveReaderSettings(settings)
    applyThemeClasses(settings.theme)
  }, [settings])

  useEffect(() => {
    const handleOnline = () => {
      void flushOfflineProgress(async item => {
        await api.saveProgress(item.sourceId, item.bookUrl, item.chapterUrl, item.chapterIndex, item.scrollPosition)
      })
    }
    window.addEventListener('online', handleOnline)
    return () => window.removeEventListener('online', handleOnline)
  }, [])

  useEffect(() => {
    const seq = ++authCheckSeqRef.current
    void api.session()
      .then(async result => {
        if (seq !== authCheckSeqRef.current) return
        setAuthenticated(result.authenticated)
        setCsrfToken(result.csrfToken ?? null)
        if (result.authenticated) {
          void api.sources().then(setSources).catch(() => undefined)
        }
      })
      .catch(() => {
        if (seq !== authCheckSeqRef.current) return
        if (getShelfSnapshot() !== null) setAuthenticated(true)
      })
      .finally(() => {
        if (seq === authCheckSeqRef.current) setReady(true)
      })
  }, [])

  useEffect(() => {
    return kindleRealtimeStore.onAuthError(event => {
      const seq = ++authCheckSeqRef.current
      void api.session()
        .then(result => {
          if (seq !== authCheckSeqRef.current) return
          if (result.authenticated && result.csrfToken) {
            setAuthenticated(true)
            setCsrfToken(result.csrfToken)
            if (event.source === 'http' && event.kind === 'forbidden') {
              // HTTP snapshot returned 403 while session is valid: restore auth state and arm
              // delayed periodic fallback recovery without triggering an immediate retry loop.
              kindleRealtimeStore.recoverAuthenticatedSession('deferred_fallback', event.message)
              return
            }
            kindleRealtimeStore.recoverAuthenticatedSession(
              event.kind === 'forbidden' ? 'fallback_only' : 'realtime',
            )
          } else {
            clearSessionState()
          }
        })
        .catch(() => {
          if (seq !== authCheckSeqRef.current) return
          clearSessionState()
        })
    })
  }, [clearSessionState])

  const currentHistoryIdxRef = useRef<number>(0)
  const ignoringPopRef = useRef<boolean>(false)

  const pushHistoryUrl = (url: string) => {
    const nextIdx = currentHistoryIdxRef.current + 1
    history.pushState({ __legadoIdx: nextIdx }, '', url)
    currentHistoryIdxRef.current = nextIdx
  }

  const replaceHistoryUrl = (url: string) => {
    history.replaceState({ __legadoIdx: currentHistoryIdxRef.current }, '', url)
  }

  useEffect(() => {
    const initialIdx = typeof history.state?.__legadoIdx === 'number' ? history.state.__legadoIdx : 0
    currentHistoryIdxRef.current = initialIdx
    const initial = pageFromPath(location.pathname, location.hash)
    if (initial === 'settings') {
      const nextTab = settingsTabFromLocation(location.pathname, location.search, location.hash)
      const nextDeviceTab = deviceTaskTabFromLocation(location.search)
      setSettingsTab(nextTab)
      setDeviceTaskTab(nextDeviceTab)
      const targetUrl = pathForSettingsTab(nextTab, nextTab === 'devices' ? nextDeviceTab : undefined)
      replaceHistoryUrl(targetUrl)
    } else {
      const initialPath = pathForPage(initial)
      replaceHistoryUrl(`${initialPath}${location.search}`)
    }

    const sync = (event: Event) => {
      if (ignoringPopRef.current) {
        ignoringPopRef.current = false
        return
      }
      if (isConfirmDialogOpen()) {
        cancelAllConfirmDialogs(true)
        if (event.type === 'popstate') {
          const targetIdx = typeof history.state?.__legadoIdx === 'number'
            ? history.state.__legadoIdx
            : currentHistoryIdxRef.current - 1
          const delta = currentHistoryIdxRef.current - targetIdx
          if (delta !== 0) {
            ignoringPopRef.current = true
            history.go(delta)
            return
          }
        }
      }
      if (event.type === 'popstate' && typeof history.state?.__legadoIdx === 'number') {
        currentHistoryIdxRef.current = history.state.__legadoIdx
      }
      const routed = pageFromPath(location.pathname, location.hash)
      setPage(routed)
      if (routed === 'settings') {
        const nextTab = settingsTabFromLocation(location.pathname, location.search, location.hash)
        const nextDeviceTab = deviceTaskTabFromLocation(location.search)
        setSettingsTab(nextTab)
        setDeviceTaskTab(nextDeviceTab)
        const targetUrl = pathForSettingsTab(nextTab, nextTab === 'devices' ? nextDeviceTab : undefined)
        if (location.hash || location.pathname !== pathForPage('settings')) {
          replaceHistoryUrl(targetUrl)
        }
      } else if (location.hash) {
        replaceHistoryUrl(`${pathForPage(routed)}${location.search}`)
      }
    }
    addEventListener('popstate', sync)
    addEventListener('hashchange', sync)
    return () => {
      removeEventListener('popstate', sync)
      removeEventListener('hashchange', sync)
    }
  }, [])

  useEffect(() => {
    document.title = PAGE_TITLES[page]
  }, [page])

  useEffect(() => {
    if (page !== 'reader' || reader) return
    const path = pathForPage('shelf')
    replaceHistoryUrl(path)
    setPage('shelf')
  }, [page, reader])

  const navigate = (next: Page) => {
    if (next === 'reader' && !reader) return
    cancelAllConfirmDialogs(false)
    const target = next === 'settings'
      ? pathForSettingsTab(settingsTab, settingsTab === 'devices' ? deviceTaskTab : undefined)
      : pathForPage(next)
    if (`${location.pathname}${location.search}` !== target) pushHistoryUrl(target)
    setPage(next)
    window.scrollTo({ top: 0, behavior: 'instant' })
  }

  const navigateSettings = (tab: SettingsTab, rssSourceId?: string, section?: DeviceTaskTab) => {
    cancelAllConfirmDialogs(false)
    setSettingsTab(tab)
    if (rssSourceId !== undefined) setSelectedRssSourceId(rssSourceId)
    const nextSection = tab === 'devices' ? (section ?? 'devices') : undefined
    if (tab === 'devices') setDeviceTaskTab(nextSection ?? 'devices')
    const target = pathForSettingsTab(tab, nextSection)
    if (`${location.pathname}${location.search}` !== target) pushHistoryUrl(target)
    setPage('settings')
    window.scrollTo({ top: 0, behavior: 'instant' })
  }

  const changeSettingsTab = (tab: SettingsTab) => {
    cancelAllConfirmDialogs(false)
    setSettingsTab(tab)
    const target = pathForSettingsTab(tab, tab === 'devices' ? deviceTaskTab : undefined)
    if (`${location.pathname}${location.search}` !== target) replaceHistoryUrl(target)
  }

  const changeDeviceTaskTab = (section: DeviceTaskTab) => {
    cancelAllConfirmDialogs(false)
    setDeviceTaskTab(section)
    const target = pathForSettingsTab('devices', section)
    if (`${location.pathname}${location.search}` !== target) replaceHistoryUrl(target)
  }

  const rememberReader = (book: OpenBook, index: number) => {
    const value = { book, index }
    setReader(value)
    try {
      sessionStorage.setItem(readerStorageKey, JSON.stringify(value))
    } catch {
      // ignore storage errors in private mode
    }
  }

  const openReader = (book: OpenBook, index: number, origin: Page = 'library') => {
    cancelAllConfirmDialogs(false)
    rememberReader(book, index)
    setReaderReturnPage(origin)
    const path = pathForPage('reader')
    if (location.pathname !== path) pushHistoryUrl(path)
    setPage('reader')
  }

  const openShelfItem = async (item: BookshelfItem) => {
    const fallbackCover = item.coverKey
      ? api.cover(item.coverKey)
      : (item.alternateSources?.find(s => s.coverUrl?.trim())?.coverUrl?.trim() || item.coverUrl || undefined)
    const safeDetails: BookDetails = {
      sourceId: item.sourceId,
      name: cleanTitle(item.name) || item.name,
      author: cleanAuthor(item.author) || item.author,
      coverUrl: fallbackCover,
      intro: undefined,
      tocUrl: item.tocUrl,
      variables: parseBookVariables(item.variable),
      bookKind: item.bookKind,
      alternateSources: item.alternateSources,
    }

    try {
      const [chapters, progress] = await Promise.all([
        api.chapters(safeDetails.sourceId, item.bookUrl, safeDetails.tocUrl, {
          name: safeDetails.name,
          author: safeDetails.author,
          tocUrl: safeDetails.tocUrl,
          bookKind: safeDetails.bookKind,
          variables: safeDetails.variables,
        }),
        api.progress(safeDetails.sourceId, item.bookUrl).catch(() => undefined),
      ])

      let mergedProgress = progress
      try {
        const merged = await api.mergeProgress({
          sourceId: safeDetails.sourceId,
          bookUrl: item.bookUrl,
          chapters,
          bookKind: item.bookKind,
        })
        if (merged?.progress) mergedProgress = merged.progress
      } catch {
        // ignore merge errors
      }

      const resumeIdx = mergedProgress?.chapterIndex ?? item.chapterIndex ?? 0
      openReader({
        details: safeDetails,
        bookUrl: item.bookUrl,
        chapters,
        bookKind: item.bookKind,
        progress: mergedProgress || (item.chapterIndex !== undefined ? {
          sourceId: item.sourceId,
          bookUrl: item.bookUrl,
          chapterUrl: chapters[resumeIdx]?.url || '',
          chapterIndex: resumeIdx,
          scrollPosition: item.scrollPosition ?? 0,
          updatedAt: item.lastReadAt,
        } : undefined),
      }, resumeIdx, 'shelf')
    } catch {
      const resumeIdx = item.chapterIndex ?? 0
      const fallbackChapters: Chapter[] = [
        { index: resumeIdx, title: t('shelf.chapterAt', '第 {{count}} 章', { count: resumeIdx + 1 }), url: item.tocUrl },
      ]
      openReader({
        details: safeDetails,
        bookUrl: item.bookUrl,
        chapters: fallbackChapters,
        progress: {
          sourceId: item.sourceId,
          bookUrl: item.bookUrl,
          chapterUrl: item.tocUrl,
          chapterIndex: resumeIdx,
          scrollPosition: item.scrollPosition ?? 0,
          updatedAt: item.lastReadAt,
        },
        bookKind: item.bookKind,
      }, resumeIdx, 'shelf')
      toast.warning(t('reader.slowSourceOfflineFallback', '书源网络较慢，已为您进入离线阅读模式'))
    }
  }

  const logout = async () => {
    authCheckSeqRef.current += 1
    try {
      await api.logout()
    } catch {
      // Clear local session even if the server returns 503 / network error.
    } finally {
      clearSessionState()
    }
  }

  const loadingFallback = (
    <main className="app-loading">
      <div className="m3-row m3-gap-2-5">
        <M3Spinner size={22} />
        <span>{t('common.loading', '正在载入…')}</span>
      </div>
    </main>
  )

  return (
    <>
      <ToastContainer />
      <ConfirmDialogHost />
      <PwaManager />
      {!ready ? (
        loadingFallback
      ) : !authenticated ? (
        <Login
          onLogin={() => {
            authCheckSeqRef.current += 1
            setAuthenticated(true)
            void api.sources().then(setSources).catch(() => undefined)
          }}
        />
      ) : page === 'reader' && reader ? (
        <>
          <Suspense fallback={loadingFallback}>
            <ReaderPage
              book={reader.book}
              startIndex={reader.index}
              onClose={() => navigate(readerReturnPage)}
              onBookChange={rememberReader}
              onThemeChange={nextTheme => setSettings(current => ({ ...current, theme: nextTheme }))}
              source={sources.find(source => source.id === reader.book.details.sourceId)}
              theme={settings.theme}
            />
          </Suspense>
          <VerificationPanel />
        </>
      ) : (
        <>
          <AppHeader
            page={page}
            settings={settings}
            searching={search.loading}
            shelfTaskCount={shelfTaskCount}
            settingsTaskCount={settingsTaskCount}
            onSettingsTaskCountChange={setSettingsTaskCount}
            onSettingsChange={setSettings}
            onNavigate={navigate}
            onOpenConfigImport={() => setConfigImportOpen(true)}
            onLogout={() => void logout()}
          >
            <ErrorBoundary>
              <Suspense fallback={loadingFallback}>
                {page === 'settings' ? (
                  <SettingsPage
                    key={`settings-${dataRefreshVersion}`}
                    theme={settings.theme}
                    tab={settingsTab}
                    onTabChange={changeSettingsTab}
                    deviceTab={deviceTaskTab}
                    onDeviceTabChange={changeDeviceTaskTab}
                    onOpenShelf={() => navigate('shelf')}
                    onShelfItemsChange={handleShelfItemsChange}
                    selectedSource={selected}
                    onSelectSource={setSelected}
                    onSourcesChange={setSources}
                    selectedRssSourceId={selectedRssSourceId}
                    onSelectRssSourceId={setSelectedRssSourceId}
                    taskCount={settingsTaskCount}
                  />
                ) : page === 'rss' ? (
                  <RssPage
                    key={`rss-${dataRefreshVersion}`}
                    onManageRssSources={sourceId => navigateSettings('rss', sourceId ?? '')}
                  />
                ) : page === 'explore' ? (
                  <ExplorePage
                    key={`explore-${dataRefreshVersion}`}
                    sources={sources}
                    onRead={book => openReader(book, book.progress?.chapterIndex ?? 0, 'explore')}
                    onOpenShelf={() => navigate('shelf')}
                    onEditSource={source => {
                      setSelected(source)
                      navigateSettings('sources')
                    }}
                    onSearchSource={source => {
                      search.setSearchScope([], [source.id])
                      navigate('library')
                    }}
                    onSourcesChange={() => {
                      void api.sources().then(setSources).catch(() => undefined)
                    }}
                  />
                ) : page === 'shelf' ? (
                  <ShelfPage
                    key={`shelf-${dataRefreshVersion}`}
                    theme={settings.theme}
                    sources={sources}
                    onOpenBook={item => void openShelfItem(item)}
                    onOpenTasks={section => navigateSettings('devices', undefined, section)}
                    onShelfItemsChange={handleShelfItemsChange}
                    onRefreshRunningChange={handleShelfRefreshRunningChange}
                  />
                ) : (
                  <LibraryPage
                    sources={sources}
                    onRead={book => openReader(book, book.progress?.chapterIndex ?? 0)}
                    onOpenShelf={() => navigate('shelf')}
                  />
                )}
              </Suspense>
            </ErrorBoundary>
          </AppHeader>
          {configImportOpen && (
            <ConfigImportModal
              theme={settings.theme}
              onClose={() => setConfigImportOpen(false)}
              onImported={() => {
                setDataRefreshVersion(version => version + 1)
                void api.sources().then(setSources).catch(() => undefined)
              }}
            />
          )}
          <VerificationPanel />
        </>
      )}
    </>
  )
}
