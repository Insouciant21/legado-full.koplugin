import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { api, SourceGroupSummary, SourceSummary } from '../../api'
import { BookCover } from '../../BookCover'
import { CacheConcurrencyDialog } from '../../CacheConcurrencyDialog'
import { Icon } from '../../icons'
import { isLocalBook } from '../../localBook'
import { sourceLoginContext, type OpenBook } from '../../openBook'
import { SearchBox } from '../../SearchBox'
import { cleanAuthor, cleanTitle, filterSearchGroups, isExactMatch, isPopularMatch, SearchFilters, SortMode } from '../../searchFilters'
import { removeGroupSourceOverrides, SearchScopeBar } from '../../SearchScopeBar'
import { SearchScopePickerModal } from '../../SearchScopePickerModal'
import { groupSearchResults, searchStore, SourceChoice, useSearchStore } from '../../searchStore'
import { clearStoredInspections, getInitialOrStoredInspections, inspectAllSourcesConcurrently, SourceHealthInspection } from '../../sourceInspector'
import { SourceLoginModal } from '../../SourceLoginModal'
import { toast } from '../../Toast'
import {
  M3Alert,
  M3Button,
  M3Card,
  M3Checkbox,
  M3Dialog,
  M3EmptyState,
  M3IconButton,
  M3Progress,
  M3Select,
  M3Spinner,
  M3Tag,
  M3TextField,
} from '../../ui/m3'

function SourceChoiceList({
  choices,
  inspections,
  active,
  onChoose,
  onRecheck,
  checking,
}: {
  choices: SourceChoice[]
  inspections: Map<string, SourceHealthInspection>
  active?: string
  onChoose: (choice: SourceChoice) => void
  onRecheck: () => void
  checking: boolean
}) {
  const { t } = useTranslation()

  const sortedChoices = useMemo(() => {
    return [...choices].sort((a, b) => {
      const keyA = `${a.result.sourceId}\u0000${a.result.bookUrl}`
      const keyB = `${b.result.sourceId}\u0000${b.result.bookUrl}`
      const inspA = inspections.get(keyA)
      const inspB = inspections.get(keyB)
      const scoreA = inspA ? inspA.score : (a.status === 'loaded' ? 5000 : 0)
      const scoreB = inspB ? inspB.score : (b.status === 'loaded' ? 5000 : 0)
      if (scoreB !== scoreA) return scoreB - scoreA
      return (inspB?.totalChapters ?? 0) - (inspA?.totalChapters ?? 0)
    })
  }, [choices, inspections])

  const completedCount = useMemo(() => {
    let count = 0
    for (const choice of choices) {
      const insp = inspections.get(`${choice.result.sourceId}\u0000${choice.result.bookUrl}`)
      if (insp && insp.status !== 'checking' && insp.status !== 'idle') count++
    }
    return count
  }, [choices, inspections])

  return (
    <div className="m3-surface-box m3-stack" aria-label={t('source.sourceChoicesList', '可用书源切换列表')}>
      <div className="m3-between">
        <div className="m3-row" style={{ gap: 8 }}>
          <span className="m3-title-sm">
            {t('source.availableSources', '可用书源 ({{count}})', { count: choices.length })}
          </span>
          {checking && <span className="m3-body-xs m3-muted">{completedCount}/{choices.length}</span>}
        </div>
        <M3Button
          size="xs"
          variant="outlined"
          tone="neutral"
          icon={<Icon name="refresh" size={14} className={checking ? 'spin' : ''} />}
          onClick={onRecheck}
          disabled={checking}
        >
          {checking ? t('source.probing', '探测中') : t('source.recheck', '重新校验')}
        </M3Button>
      </div>

      <div className="m3-grid-2">
        {sortedChoices.map(choice => {
          const key = `${choice.result.sourceId}\u0000${choice.result.bookUrl}`
          const isSelected = active === choice.result.bookUrl
          const isLoading = choice.status === 'loading'
          const inspection = inspections.get(key)

          let badge = null
          let statusText = ''

          if (inspection) {
            if (inspection.status === 'checking') {
              badge = <M3Tag tone="neutral" size="xs">{t('source.probingWithDots', '探测中')}</M3Tag>
            } else if (inspection.status === 'valid') {
              badge = <M3Tag tone="success" size="xs">{t('source.healthBadgeValid', '可读')}</M3Tag>
              statusText = `${inspection.totalChapters ?? 0} 章 · 均 ${inspection.avgLateChapterLength ?? 0} 字`
            } else if (inspection.status === 'vip_restricted') {
              badge = <M3Tag tone="warning" size="xs">{t('source.healthBadgeVip', 'VIP')}</M3Tag>
              statusText = `${inspection.totalChapters ?? 0} 章 · 均 ${inspection.avgLateChapterLength ?? 0} 字`
            } else if (inspection.status === 'incomplete') {
              badge = <M3Tag tone="warning" size="xs">{t('source.healthBadgeIncomplete', '残卷')}</M3Tag>
              statusText = `${inspection.totalChapters ?? 0} 章`
            } else if (inspection.status === 'error') {
              badge = <M3Tag tone="error" size="xs">{t('source.healthBadgeError', '异常')}</M3Tag>
              statusText = inspection.error === '目录为空'
                ? t('source.emptyToc', '目录为空')
                : inspection.error === '书源连接失败'
                ? t('source.connectFailed', '连接失败')
                : (inspection.error || '')
            }
          } else if (isLoading) {
            statusText = t('source.readingToc', '读取中...')
          } else if (choice.status === 'error') {
            statusText = t('source.failedToLoadToc', '目录读取失败')
          } else if (choice.status === 'loaded' && choice.book) {
            statusText = `${choice.book.chapters.length} 章`
          }

          return (
            <M3Card
              key={key}
              variant={isSelected ? 'filled' : 'outlined'}
              clickable={!isLoading}
              onClick={() => { if (!isLoading) onChoose(choice) }}
              style={{
                padding: '10px 12px',
                cursor: isLoading ? 'wait' : 'pointer',
                borderColor: isSelected ? 'rgb(var(--mdui-color-primary))' : undefined,
                backgroundColor: isSelected ? 'rgb(var(--mdui-color-primary-container))' : undefined,
                color: isSelected ? 'rgb(var(--mdui-color-on-primary-container))' : undefined,
              }}
            >
              <div className="m3-stack" style={{ gap: 4 }}>
                <div className="m3-between" style={{ gap: 8 }}>
                  <span className="m3-body-sm m3-truncate" style={{ fontWeight: 600 }}>
                    {choice.result.sourceId}
                  </span>
                  {badge}
                </div>
                {statusText && (
                  <span className="m3-body-xs m3-truncate" style={{ opacity: 0.8 }}>
                    {statusText}
                  </span>
                )}
              </div>
            </M3Card>
          )
        })}
      </div>
    </div>
  )
}

function BookDetailModal({
  book,
  choices,
  source,
  loading,
  error,
  onChooseSource,
  onRead,
  onOpenShelf,
  onClose,
}: {
  book: OpenBook
  choices: SourceChoice[]
  source?: SourceSummary
  loading: boolean
  error: string
  onChooseSource: (choice: SourceChoice) => void
  onRead: (book: OpenBook) => void
  onOpenShelf: () => void
  onClose: () => void
}) {
  const { t } = useTranslation()
  const [introExpanded, setIntroExpanded] = useState(false)
  const [inspections, setInspections] = useState<Map<string, SourceHealthInspection>>(() =>
    getInitialOrStoredInspections(choices.map(c => c.result)),
  )
  const [checking, setChecking] = useState(false)
  const [inShelf, setInShelf] = useState<boolean | null>(null)
  const [shelfBusy, setShelfBusy] = useState(false)
  const [cacheBusy, setCacheBusy] = useState(false)
  const [cacheConcurrencyOpen, setCacheConcurrencyOpen] = useState(false)
  const [loginOpen, setLoginOpen] = useState(false)
  const abortControllerRef = useRef<AbortController | null>(null)
  const cancelInspectRef = useRef(false)

  const latestChapter = book.chapters.at(-1)
  const availableSources = choices.length
  const canLogin = !isLocalBook({ sourceId: book.details.sourceId, bookUrl: book.bookUrl }) && source?.hasLogin !== false
  const childDialogOpen = loginOpen || cacheConcurrencyOpen

  const runInspection = useCallback((forceRefresh = false) => {
    abortControllerRef.current?.abort()
    const controller = new AbortController()
    abortControllerRef.current = controller
    cancelInspectRef.current = false
    const rawSources = choices.map(c => c.result)
    if (forceRefresh) {
      clearStoredInspections(rawSources)
      setInspections(getInitialOrStoredInspections(rawSources))
    }
    setChecking(true)
    void inspectAllSourcesConcurrently(
      rawSources,
      3,
      updated => {
        if (!cancelInspectRef.current && !controller.signal.aborted) setInspections(updated)
      },
      () => cancelInspectRef.current || controller.signal.aborted,
      undefined,
      controller.signal,
    ).finally(() => {
      if (!cancelInspectRef.current && !controller.signal.aborted) setChecking(false)
    })
  }, [choices])

  useEffect(() => {
    if (loading || error) return
    runInspection()
    return () => {
      cancelInspectRef.current = true
      abortControllerRef.current?.abort()
    }
  }, [runInspection, loading, error])

  const handleClose = useCallback(() => {
    cancelInspectRef.current = true
    abortControllerRef.current?.abort()
    onClose()
  }, [onClose])

  useEffect(() => {
    if (loading || error) return
    let active = true
    void api.bookshelf().then(items => {
      if (!active) return
      const found = items.some(
        item => (item.sourceId === book.details.sourceId && item.bookUrl === book.bookUrl) ||
          (cleanTitle(item.name).toLowerCase() === cleanTitle(book.details.name).toLowerCase() &&
            (cleanAuthor(item.author) || '').toLowerCase() === (cleanAuthor(book.details.author) || '').toLowerCase()),
      )
      setInShelf(found)
    }).catch(() => {
      if (active) setInShelf(false)
    })
    return () => { active = false }
  }, [book.details.sourceId, book.bookUrl, book.details.name, book.details.author, loading, error])

  const toggleShelf = async () => {
    if (shelfBusy) return
    setShelfBusy(true)
    try {
      if (inShelf) {
        await api.removeFromBookshelf(book.details.sourceId, book.bookUrl)
        setInShelf(false)
        toast.info(t('shelf.removedFromShelfToast', { name: book.details.name, defaultValue: `《${book.details.name}》已移出书架` }))
      } else {
        const fallbackCover = book.details.coverUrl || choices.find(c => c.result.coverUrl?.trim())?.result.coverUrl?.trim()
        await api.addToBookshelf({
          sourceId: book.details.sourceId,
          bookUrl: book.bookUrl,
          name: book.details.name,
          author: book.details.author,
          tocUrl: book.details.tocUrl,
          coverUrl: fallbackCover || undefined,
          alternateSources: choices.map(c => c.result).filter(s => s.sourceId !== book.details.sourceId || s.bookUrl !== book.bookUrl),
          catalogChapters: book.chapters.length,
        })
        setInShelf(true)
        toast.success(t('shelf.addedToShelfToast', { name: book.details.name, defaultValue: `《${book.details.name}》已加入书架` }))
      }
    } catch (err) {
      toast.error(err instanceof Error ? err.message : t('shelf.toggleShelfFailed', { defaultValue: '操作书架失败' }))
    } finally {
      setShelfBusy(false)
    }
  }

  const cacheBook = async (chapterConcurrency?: number) => {
    if (cacheBusy || shelfBusy) return
    setCacheBusy(true)
    try {
      if (inShelf !== true) {
        const fallbackCover = book.details.coverUrl || choices.find(choice => choice.result.coverUrl?.trim())?.result.coverUrl?.trim()
        await api.addToBookshelf({
          sourceId: book.details.sourceId,
          bookUrl: book.bookUrl,
          name: book.details.name,
          author: book.details.author,
          tocUrl: book.details.tocUrl,
          coverUrl: fallbackCover || undefined,
          alternateSources: choices.map(choice => choice.result).filter(s => s.sourceId !== book.details.sourceId || s.bookUrl !== book.bookUrl),
          catalogChapters: book.chapters.length,
        })
        setInShelf(true)
      }
      await api.cacheBookshelfBook(book.details.sourceId, book.bookUrl, chapterConcurrency)
      setCacheConcurrencyOpen(false)
      toast.success(chapterConcurrency == null
        ? t('shelf.cacheStartedToast', { name: book.details.name, defaultValue: `《${book.details.name}》已加入全本缓存队列` })
        : t('shelf.cacheStartedWithConcurrency', {
            name: book.details.name,
            count: chapterConcurrency,
            defaultValue: `《${book.details.name}》已按 ${chapterConcurrency} 章并发加入缓存队列`,
          }))
    } catch (err) {
      toast.error(err instanceof Error ? err.message : t('shelf.cacheStartFailed', '启动缓存失败'))
    } finally {
      setCacheBusy(false)
    }
  }

  const handleSelectChoice = (choice: SourceChoice) => {
    const key = `${choice.result.sourceId}\u0000${choice.result.bookUrl}`
    const insp = inspections.get(key)
    const fallbackCover = book.details.coverUrl || choices.find(c => c.result.coverUrl?.trim())?.result.coverUrl?.trim()
    const fallbackIntro = book.details.intro || choices.find(c => c.result.intro?.trim())?.result.intro?.trim()

    if (insp?.book) {
      const mergedBook: OpenBook = {
        ...insp.book,
        details: {
          ...insp.book.details,
          name: (cleanTitle(insp.book.details.name) && cleanTitle(insp.book.details.name) !== '未命名书籍' && cleanTitle(insp.book.details.name) !== '未知书名')
            ? cleanTitle(insp.book.details.name)
            : book.details.name,
          author: cleanAuthor(insp.book.details.author) || book.details.author,
          coverUrl: insp.book.details.coverUrl || fallbackCover || undefined,
          intro: insp.book.details.intro || fallbackIntro || undefined,
          alternateSources: choices.map(c => c.result).filter(s => s.sourceId !== choice.result.sourceId || s.bookUrl !== choice.result.bookUrl),
        },
      }
      onChooseSource({ ...choice, book: mergedBook, status: 'loaded' })
    } else {
      onChooseSource(choice)
    }
  }

  return (
    <>
      <M3Dialog
        open
        onClose={handleClose}
        size="xl"
        className="m3-book-detail"
        closeOnEsc={!childDialogOpen}
        closeOnOverlayClick={!childDialogOpen}
        headline={
          <div className="m3-between">
            <span className="m3-clamp-2" title={book.details.name}>{book.details.name}</span>
            <div className="m3-row" style={{ flexShrink: 0 }}>
              {canLogin && (
                <M3Button size="xs" variant="text" disabled={loading} icon={<Icon name="key" size={14} />} onClick={() => setLoginOpen(true)}>
                  {t('source.loginButton', '登录')}
                </M3Button>
              )}
              <M3IconButton size="sm" onClick={handleClose} aria-label={t('common.close', '关闭')}>
                <Icon name="close" size={18} />
              </M3IconButton>
            </div>
          </div>
        }
      >
        <div className="m3-stack" style={{ gap: 16 }}>
          <div className="m3-row-wrap" style={{ alignItems: 'flex-start', gap: 16 }}>
            <div style={{ width: 88 }} className="legado-cover-frame">
              <BookCover coverUrl={book.details.coverUrl} name={book.details.name} />
            </div>
            <div className="m3-stack" style={{ flex: '1 1 144px', gap: 8 }}>
              <span className="m3-body-sm m3-muted">
                {book.details.author || t('common.unknownAuthor', '未知作者')}
              </span>
              <div className="m3-row-wrap" style={{ gap: 6 }}>
                {book.details.kind && <M3Tag tone="neutral">{book.details.kind}</M3Tag>}
                {book.details.wordCount && <M3Tag tone="neutral">{book.details.wordCount}</M3Tag>}
                <M3Tag tone="primary">
                  {t('reader.totalChapters', { count: book.chapters.length, defaultValue: `${book.chapters.length} 章` })}
                </M3Tag>
                {availableSources > 1 && <M3Tag tone="warning">{availableSources} 源</M3Tag>}
              </div>
              {(book.details.lastChapter || latestChapter) && (
                <span className="m3-body-xs m3-muted m3-truncate">
                  最新：{book.details.lastChapter || latestChapter!.title}
                </span>
              )}
              <div className="m3-row-wrap" style={{ paddingTop: 4 }}>
                <M3Button
                  size="sm"
                  variant={inShelf ? 'tonal' : 'filled'}
                  icon={<Icon name={inShelf ? 'check' : 'plus'} size={15} />}
                  onClick={inShelf ? onOpenShelf : toggleShelf}
                  disabled={shelfBusy || inShelf === null || loading || Boolean(error)}
                >
                  {inShelf ? '在书架中' : '加入书架'}
                </M3Button>
                <M3Button
                  size="sm"
                  variant="outlined"
                  tone="neutral"
                  loading={cacheBusy}
                  icon={<Icon name="cloudDownload" size={15} />}
                  disabled={loading || Boolean(error) || cacheBusy || shelfBusy}
                  onClick={() => {
                    if ((book.details.bookKind ?? 'novel') === 'novel') setCacheConcurrencyOpen(true)
                    else void cacheBook()
                  }}
                >
                  {cacheBusy ? t('shelf.startingCache', '启动中...') : '缓存全本'}
                </M3Button>
                <M3Button
                  size="sm"
                  variant="text"
                  icon={<Icon name="bookOpen" size={15} />}
                  disabled={loading || Boolean(error) || book.chapters.length === 0}
                  onClick={() => onRead(book)}
                >
                  阅读
                </M3Button>
              </div>
            </div>
          </div>

          {loading ? (
            <div className="m3-row" style={{ justifyContent: 'center', padding: '28px 0' }} role="status">
              <M3Spinner size={22} />
              <span className="m3-body-sm m3-muted">{t('library.loadingBookDetail', '正在获取书籍详情与目录…')}</span>
            </div>
          ) : error ? (
            <M3Alert tone="error" icon={<Icon name="alert" size={18} />}>
              {error}
            </M3Alert>
          ) : (
            <div className="m3-stack" style={{ gap: 14 }}>
              {choices.length > 1 && (
                <SourceChoiceList
                  choices={choices}
                  inspections={inspections}
                  active={book.bookUrl}
                  onChoose={handleSelectChoice}
                  onRecheck={() => runInspection(true)}
                  checking={checking}
                />
              )}

              {book.details.intro && (
                <div className="m3-surface-box m3-stack" style={{ gap: 6 }}>
                  <span className="m3-body-xs m3-muted" style={{ fontWeight: 600 }}>
                    {t('shelf.bookIntro', '书籍简介')}
                  </span>
                  <div
                    className={introExpanded ? 'm3-body-sm' : 'm3-body-sm m3-clamp-2'}
                    style={{ whiteSpace: 'pre-line', WebkitLineClamp: introExpanded ? undefined : 4 }}
                  >
                    {book.details.intro}
                  </div>
                  {book.details.intro.length > 120 && (
                    <M3Button
                      size="xs"
                      variant="text"
                      style={{ alignSelf: 'flex-start' }}
                      onClick={() => setIntroExpanded(v => !v)}
                    >
                      {introExpanded ? t('shelf.collapseIntro', '收起简介') : t('shelf.expandIntro', '展开简介')}
                    </M3Button>
                  )}
                </div>
              )}

              <div className="m3-stack" style={{ gap: 8 }}>
                <div className="m3-between">
                  <span className="m3-title-sm">{t('reader.previewToc', '目录预览')}</span>
                  <span className="m3-body-xs m3-muted">
                    {t('reader.totalChapters', { count: book.chapters.length, defaultValue: `共 ${book.chapters.length} 章` })}
                  </span>
                </div>
                <div className="m3-grid-2" style={{ gap: 6 }}>
                  {book.chapters.slice(0, 16).map(item => (
                    <div
                      key={item.url}
                      className="m3-between"
                      style={{
                        padding: '8px 12px',
                        borderRadius: 10,
                        backgroundColor: item.isVolume ? 'var(--surface-high)' : 'var(--surface-low)',
                        border: '1px solid var(--line)',
                      }}
                    >
                      <span className="m3-body-xs m3-truncate" style={{ fontWeight: item.isVolume ? 600 : 400 }}>
                        {item.title}
                      </span>
                      {(item.isVip || item.isPay || item.tag || item.wordCount) && (
                        <span className="m3-body-xs m3-muted" style={{ flexShrink: 0 }}>
                          {[
                            item.isVip ? t('reader.vip', 'VIP') : '',
                            item.isPay ? t('reader.purchased', '已购') : '',
                            item.tag || '',
                            item.wordCount || '',
                          ].filter(Boolean).join(' · ')}
                        </span>
                      )}
                    </div>
                  ))}
                </div>
              </div>
            </div>
          )}
        </div>
      </M3Dialog>

      {loginOpen && (
        <SourceLoginModal
          sourceId={book.details.sourceId}
          sourceName={source?.name}
          context={sourceLoginContext(book)}
          onBookRefresh={searchStore.applyLoginBookRefresh}
          onClose={() => setLoginOpen(false)}
          onToast={toast.show}
        />
      )}
      {cacheConcurrencyOpen && (
        <CacheConcurrencyDialog
          bookName={book.details.name}
          busy={cacheBusy}
          onCancel={() => setCacheConcurrencyOpen(false)}
          onConfirm={chapterConcurrency => void cacheBook(chapterConcurrency)}
        />
      )}
    </>
  )
}

function HighlightText({ text, keyword }: { text: string; keyword: string }) {
  const cleanK = cleanTitle(keyword).trim()
  if (!cleanK || !text) return <>{text}</>

  const escaped = cleanK.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
  const parts = text.split(new RegExp(`(${escaped})`, 'gi'))

  return (
    <>
      {parts.map((part, i) =>
        part.toLowerCase() === cleanK.toLowerCase() ? (
          <mark key={i} className="legado-highlight">{part}</mark>
        ) : (
          part
        ),
      )}
    </>
  )
}

export default function LibraryPage({
  sources,
  onRead,
  onOpenShelf,
}: {
  sources: SourceSummary[]
  onRead: (book: OpenBook) => void
  onOpenShelf: () => void
}) {
  const { t } = useTranslation()
  const search = useSearchStore()
  const [sourceGroups, setSourceGroups] = useState<SourceGroupSummary[]>([])
  const [showScopePicker, setShowScopePicker] = useState(false)

  useEffect(() => {
    void api.sourceGroups().then(setSourceGroups).catch(() => undefined)
  }, [sources])

  const groups = useMemo(() => groupSearchResults(search.results), [search.results])
  const visibleGroups = useMemo(() => filterSearchGroups(groups, search.filters, search.keyword), [groups, search.filters, search.keyword])
  const hasFilters = Boolean(
    search.filters.query ||
    search.filters.minimumSources > 1 ||
    search.filters.withIntro ||
    search.filters.withCover ||
    search.filters.sortMode !== 'smart',
  )
  const completed = search.progress?.completedSources ?? 0
  const total = search.progress?.totalSources ?? 0
  const failures = search.progress?.failedSources ?? 0
  const empty = search.progress?.emptySources ?? 0
  const searchFinished = !search.loading && (search.progress?.type === 'done' || Boolean(search.message))
  const enabledSources = sources.filter(source => source.enabled).length
  const isInitialLanding = !search.loading && !search.stopped && groups.length === 0 && !searchFinished && !search.message

  const failureCategoryLabels = {
    verification: t('library.searchFailure.verification', '待验证'),
    network: t('library.searchFailure.network', '网络失败'),
    rule: t('library.searchFailure.rule', '规则失败'),
    unknown: t('library.searchFailure.unknown', '未知失败'),
  }

  return (
    <div className="m3-stack" style={{ gap: 18 }}>
      <div
        className="m3-stack"
        style={{
          gap: 14,
          maxWidth: isInitialLanding ? 740 : undefined,
          width: '100%',
          margin: isInitialLanding ? '0 auto' : undefined,
          paddingTop: isInitialLanding ? 'clamp(20px, 6vh, 64px)' : 0,
        }}
      >
        <div className="m3-between">
          <h1 className={isInitialLanding ? 'm3-title-lg' : 'm3-title-lg m3-desktop-title'}>{t('header.findBooks', '找书')}</h1>
          <M3Tag tone="neutral" style={{ marginLeft: 'auto' }}>{enabledSources} / {sources.length} 书源</M3Tag>
        </div>

        <SearchBox
          keyword={search.keyword}
          loading={search.loading}
          onChange={search.setKeyword}
          onSubmit={() => search.startSearch()}
          onStop={search.stopSearch}
        />

        <SearchScopeBar
          groups={sourceGroups}
          selectedGroups={search.selectedGroups}
          selectedSourceIds={search.selectedSourceIds}
          onSelectAll={() => search.setSearchScope([], [])}
          onToggleGroup={group => {
            const selected = search.selectedGroups.includes(group)
            const next = selected
              ? search.selectedGroups.filter(item => item !== group)
              : [...search.selectedGroups, group]
            search.setSelectedGroups(next)
            if (!selected && search.selectedSourceIds.length > 0) {
              void api.sourcePicker('', [group]).then(result => {
                const sourceIds = removeGroupSourceOverrides(
                  searchStore.getSnapshot().selectedSourceIds,
                  result.items.map(item => item.id),
                )
                searchStore.setSelectedSourceIds(sourceIds)
              }).catch(() => undefined)
            }
          }}
          onOpenPicker={() => setShowScopePicker(true)}
        />
      </div>

      {showScopePicker && (
        <SearchScopePickerModal
          selectedGroups={search.selectedGroups}
          selectedSourceIds={search.selectedSourceIds}
          onApply={(nextGroups, sourceIds) => search.setSearchScope(nextGroups, sourceIds)}
          onClose={() => setShowScopePicker(false)}
        />
      )}

      {(search.loading || search.stopped) && (
        <div className="m3-surface-box m3-stack" style={{ gap: 8 }}>
          <span className="m3-body-xs m3-muted">
            {search.stopped
              ? `已停止 · ${groups.length} 本`
              : `${groups.length} 本 · ${completed}/${total} 书源` +
                (failures ? ` · ${failures} 失败` : '') +
                (empty ? ` · ${empty} 无结果` : '')}
          </span>
          {search.loading && total > 0 && (
            <M3Progress value={Math.max(4, Math.round((completed / total) * 100))} />
          )}
        </div>
      )}

      {searchFinished && groups.length === 0 && (
        <M3EmptyState
          icon={<Icon name="search" size={22} />}
          title={t('library.noMatches', '没有匹配结果')}
        />
      )}

      {search.sourceFailures.length > 0 && (
        <mdui-collapse>
          <mdui-collapse-item value="failures">
            <mdui-list-item slot="header" rounded>
              {t('library.searchFailureDetails', { count: search.sourceFailures.length, defaultValue: `失败书源（${search.sourceFailures.length}）` })}
            </mdui-list-item>
            <div className="m3-stack" style={{ gap: 6, padding: '8px 16px 14px', maxHeight: 220, overflowY: 'auto' }}>
              {search.sourceFailures.map(failure => (
                <div key={failure.sourceId} className="m3-between">
                  <div className="m3-row" style={{ gap: 6 }}>
                    <span className="m3-body-xs" style={{ fontWeight: 600 }}>{failure.sourceId}</span>
                    <M3Tag tone="error" size="xs">{failureCategoryLabels[failure.category]}</M3Tag>
                  </div>
                  {failure.reason && <span className="m3-body-xs m3-muted m3-truncate">{failure.reason}</span>}
                </div>
              ))}
            </div>
          </mdui-collapse-item>
        </mdui-collapse>
      )}

      {search.message && (
        <M3Alert tone="error" icon={<Icon name="alert" size={18} />}>
          {search.message}
        </M3Alert>
      )}

      {groups.length > 0 && (
        <div className="m3-stack" style={{ gap: 14 }}>
          <div className="m3-surface-box" aria-label={t('library.filterResults', '筛选搜索结果')}>
            <div className="m3-row-wrap" style={{ gap: 10 }}>
              <M3TextField
                clearable
                icon={<Icon name="search" size={16} />}
                value={search.filters.query}
                onChange={value => search.setFilters(current => ({ ...current, query: value }))}
                placeholder={t('library.filterPlaceholder', '筛选结果')}
                style={{ flex: '1 1 180px', minWidth: 160 }}
              />
              <M3Select
                aria-label={t('library.sortLabel', '排序')}
                value={search.filters.sortMode}
                onChange={value => search.setFilters(current => ({ ...current, sortMode: (value as SortMode) || 'smart' }))}
                style={{ width: 140 }}
                options={[
                  { value: 'smart', label: t('library.sortSmart', '智能排序') },
                  { value: 'sources', label: t('library.sortSources', '书源最多') },
                  { value: 'exact', label: t('library.sortExact', '精准优先') },
                  { value: 'name', label: t('library.sortName', '书名 A-Z') },
                ]}
              />
              <M3Select
                aria-label={t('header.sources', '书源')}
                value={String(search.filters.minimumSources)}
                onChange={value => search.setFilters(current => ({
                  ...current,
                  minimumSources: Number(value || 1) as SearchFilters['minimumSources'],
                }))}
                style={{ width: 132 }}
                options={[
                  { value: '1', label: t('common.all', '全部书源数') },
                  { value: '2', label: t('library.minSources2', '≥ 2 源') },
                  { value: '3', label: t('library.minSources3', '≥ 3 源') },
                ]}
              />
              <M3Checkbox
                label={t('library.withIntro', '有简介')}
                checked={search.filters.withIntro}
                onChange={checked => search.setFilters(current => ({ ...current, withIntro: checked }))}
              />
              <M3Checkbox
                label={t('library.withCover', '有封面')}
                checked={search.filters.withCover}
                onChange={checked => search.setFilters(current => ({ ...current, withCover: checked }))}
              />
              {hasFilters && (
                <M3Button
                  size="xs"
                  variant="text"
                  tone="neutral"
                  onClick={() => search.setFilters({
                    query: '',
                    minimumSources: 1,
                    withIntro: false,
                    withCover: false,
                    sortMode: 'smart',
                  })}
                >
                  重置
                </M3Button>
              )}
            </div>
          </div>

          <div className="m3-between">
            <span className="m3-body-sm m3-muted">
              {visibleGroups.length}{hasFilters ? ` / ${groups.length}` : ''} 本
            </span>
          </div>

          <div
            style={{
              display: 'grid',
              gridTemplateColumns: 'repeat(auto-fill, minmax(min(100%, 310px), 1fr))',
              gap: 12,
            }}
          >
            {visibleGroups.map(group => {
              const isExact = isExactMatch(group, search.keyword)
              const isPopular = isPopularMatch(group)
              const coverUrl = group.sources.find(source => source.coverUrl?.trim())?.coverUrl
              const kind = group.sources.find(source => source.kind?.trim())?.kind
              const wordCount = group.sources.find(source => source.wordCount?.trim())?.wordCount
              const lastChapter = group.sources.find(source => source.lastChapter?.trim())?.lastChapter

              return (
                <M3Card
                  key={group.key}
                  variant="outlined"
                  clickable={!search.detailLoading}
                  onClick={() => { if (!search.detailLoading) void search.openGroup(group) }}
                  style={{
                    padding: 12,
                    borderColor: isExact ? 'rgb(var(--mdui-color-primary))' : undefined,
                  }}
                >
                  <div className="m3-row" style={{ alignItems: 'flex-start', gap: 12 }}>
                    <div style={{ width: 64 }} className="legado-cover-frame">
                      <BookCover coverUrl={coverUrl} name={group.name} />
                    </div>
                    <div className="m3-stack" style={{ flex: 1, gap: 5 }}>
                      <div className="m3-row" style={{ gap: 6 }}>
                        <span className="m3-title-sm m3-truncate" style={{ flex: 1 }}>
                          <HighlightText text={group.name} keyword={search.keyword} />
                        </span>
                        {isExact && <M3Tag tone="primary" size="xs">精准</M3Tag>}
                        {isPopular && <M3Tag tone="warning" size="xs">{group.sources.length} 源</M3Tag>}
                      </div>
                      <span className="m3-body-xs m3-muted m3-truncate">
                        <HighlightText text={group.author || t('common.unknownAuthor', '未知作者')} keyword={search.keyword} />
                        {!isPopular && ` · ${group.sources.length} 源`}
                      </span>
                      {(kind || wordCount) && (
                        <div className="m3-row-wrap" style={{ gap: 4 }}>
                          {kind && <M3Tag tone="neutral" size="xs">{kind}</M3Tag>}
                          {wordCount && <M3Tag tone="neutral" size="xs">{wordCount}</M3Tag>}
                        </div>
                      )}
                      {lastChapter && (
                        <span className="m3-body-xs m3-muted m3-truncate">
                          {lastChapter}
                        </span>
                      )}
                    </div>
                  </div>
                </M3Card>
              )
            })}
          </div>

          {visibleGroups.length === 0 && (
            <M3EmptyState
              icon={<Icon name="search" size={20} />}
              title={t('library.filterEmpty', '无匹配结果')}
            />
          )}

          <div className="m3-row" style={{ justifyContent: 'center', paddingTop: 4 }}>
            <M3Button
              variant="outlined"
              tone="neutral"
              loading={search.nextPageLoading}
              disabled={search.loading}
              onClick={search.loadMore}
            >
              {search.nextPageLoading
                ? t('library.loadingNextPage', '加载中…')
                : t('library.nextSearchPage', { page: search.page + 1, defaultValue: `加载第 ${search.page + 1} 页` })}
            </M3Button>
          </div>
        </div>
      )}

      {search.openBook && (
        <BookDetailModal
          book={search.openBook}
          choices={search.choices}
          source={sources.find(source => source.id === search.openBook?.details.sourceId)}
          loading={search.detailLoading}
          error={search.detailError}
          onChooseSource={choice => { if (!search.detailLoading) void search.chooseSource(choice) }}
          onRead={selectedBook => {
            search.setOpenBook(null)
            onRead(selectedBook)
          }}
          onOpenShelf={() => {
            search.setOpenBook(null)
            onOpenShelf()
          }}
          onClose={() => search.setOpenBook(null)}
        />
      )}
    </div>
  )
}
