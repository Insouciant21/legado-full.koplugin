import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import {
  api,
  type RssArticleSummary,
  type RssSortItem,
  type RssSortsResponse,
  type RssSourceSummary,
  splitSourceGroups,
  UNGROUPED_SOURCE_GROUP,
} from '../../api'
import { Icon } from '../../icons'
import { SourceLoginModal } from '../../SourceLoginModal'
import { toast } from '../../Toast'
import {
  M3Alert,
  M3Button,
  M3Card,
  M3Chip,
  M3EmptyState,
  M3IconButton,
  M3Select,
  M3Spinner,
  M3Tag,
  M3TextField,
} from '../../ui/m3'
import { RssDebugModal } from './RssDebugModal'
import { RssHistoryModal } from './RssHistoryModal'
import { RssReaderModal } from './RssReaderModal'
import { RssStarsModal } from './RssStarsModal'

type Props = {
  onManageRssSources: (sourceId?: string) => void
}

type MobileStep = 'sources' | 'articles'

const ARTICLE_STYLE_OPTIONS = [
  { value: '0', label: '样式 0 · 紧凑左图' },
  { value: '1', label: '样式 1 · 大图横幅' },
  { value: '2', label: '样式 2 · 双列瀑布' },
  { value: '3', label: '样式 3 · 纯文列表' },
  { value: '4', label: '样式 4 · 右侧缩略图' },
]

function readInitialSourceId(): string | null {
  try {
    return new URLSearchParams(window.location.search).get('source')
  } catch {
    return null
  }
}

function safeHttpUrl(url?: string | null): string | null {
  const trimmed = url?.trim() ?? ''
  if (!trimmed) return null
  return /^https?:\/\//i.test(trimmed) ? trimmed : null
}

function RssSourceAvatar({ src }: { src?: string }) {
  const [failed, setFailed] = useState(false)
  const valid = safeHttpUrl(src)
  if (!valid || failed) {
    return (
      <span className="m3-rss-avatar-fallback" aria-hidden="true">
        <Icon name="rss" size={16} />
      </span>
    )
  }
  return (
    <img
      src={valid}
      alt=""
      className="m3-rss-avatar"
      referrerPolicy="no-referrer"
      onError={() => setFailed(true)}
    />
  )
}

export default function RssPage({ onManageRssSources }: Props) {
  const [sources, setSources] = useState<RssSourceSummary[]>([])
  const [sourcesLoading, setSourcesLoading] = useState(true)
  const [query, setQuery] = useState('')
  const [groupFilter, setGroupFilter] = useState('')
  const [activeSourceId, setActiveSourceId] = useState<string | null>(readInitialSourceId)
  const [listCollapsed, setListCollapsed] = useState(false)
  const [mobileStep, setMobileStep] = useState<MobileStep>(() => (readInitialSourceId() ? 'articles' : 'sources'))

  const [sortsLoading, setSortsLoading] = useState(false)
  const [sortsError, setSortsError] = useState('')
  const [sortsResp, setSortsResp] = useState<RssSortsResponse | null>(null)
  const [activeSort, setActiveSort] = useState<RssSortItem | null>(null)

  const [articlesLoading, setArticlesLoading] = useState(false)
  const [loadingMore, setLoadingMore] = useState(false)
  const [articlesError, setArticlesError] = useState('')
  const [articles, setArticles] = useState<RssArticleSummary[]>([])
  const [cursor, setCursor] = useState<string | null>(null)
  const [hasMore, setHasMore] = useState(false)
  const [capped, setCapped] = useState(false)
  const [searchKey, setSearchKey] = useState('')

  const [readingIndex, setReadingIndex] = useState<number | null>(null)
  const [starsOpen, setStarsOpen] = useState(false)
  const [historyOpen, setHistoryOpen] = useState(false)
  const [loginOpen, setLoginOpen] = useState(false)
  const [debugOpen, setDebugOpen] = useState(false)

  const activeSourceIdRef = useRef<string | null>(activeSourceId)
  activeSourceIdRef.current = activeSourceId
  const activeSortNameRef = useRef<string>('')
  activeSortNameRef.current = activeSort?.name ?? ''
  const sortsReqSeqRef = useRef(0)
  const articlesReqSeqRef = useRef(0)

  const loadSources = useCallback(async () => {
    setSourcesLoading(true)
    try {
      const list = await api.rssSources({ enabled: true })
      setSources(list)
      setActiveSourceId(prev => {
        if (prev && list.some(s => s.id === prev)) return prev
        return list[0]?.id ?? null
      })
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '加载订阅源列表失败')
    } finally {
      setSourcesLoading(false)
    }
  }, [])

  useEffect(() => {
    void loadSources()
  }, [loadSources])

  const allGroups = useMemo(() => {
    const set = new Set<string>()
    for (const s of sources) {
      for (const token of splitSourceGroups(s.group)) {
        set.add(token)
      }
    }
    return Array.from(set).sort()
  }, [sources])

  const ungroupedCount = useMemo(
    () => sources.filter(s => splitSourceGroups(s.group).length === 0).length,
    [sources],
  )

  const filteredSources = useMemo(() => {
    const q = query.trim().toLowerCase()
    return sources.filter(source => {
      if (groupFilter === UNGROUPED_SOURCE_GROUP) {
        if (splitSourceGroups(source.group).length > 0) return false
      } else if (groupFilter) {
        const tokens = splitSourceGroups(source.group)
        if (!tokens.some(token => token.toLowerCase() === groupFilter.toLowerCase())) return false
      }
      if (!q) return true
      return (
        source.sourceName.toLowerCase().includes(q)
        || source.sourceUrl.toLowerCase().includes(q)
        || (source.group ?? '').toLowerCase().includes(q)
      )
    })
  }, [groupFilter, query, sources])

  const activeSource = useMemo(
    () => sources.find(s => s.id === activeSourceId) ?? null,
    [activeSourceId, sources],
  )

  const fetchArticles = useCallback(async (
    sourceId: string,
    sort: RssSortItem,
    opts?: { refresh?: boolean; key?: string },
  ) => {
    const seq = ++articlesReqSeqRef.current
    setArticlesLoading(true)
    setLoadingMore(false)
    setArticlesError('')
    setCursor(null)
    setHasMore(false)
    setCapped(false)
    try {
      let resp = opts?.refresh || opts?.key
        ? await api.refreshRssArticles(sourceId, {
            sortName: sort.name,
            sortUrl: sort.url,
            searchKey: opts?.key ?? null,
          })
        : await api.rssArticles(sourceId, sort.name)

      if (seq !== articlesReqSeqRef.current || activeSourceIdRef.current !== sourceId) return

      // 首次打开尚未缓存该分类时自动抓取第一页
      if (!opts?.refresh && !opts?.key && resp.articles.length === 0 && sort.url) {
        resp = await api.refreshRssArticles(sourceId, {
          sortName: sort.name,
          sortUrl: sort.url,
          searchKey: null,
        })
        if (seq !== articlesReqSeqRef.current || activeSourceIdRef.current !== sourceId) return
      }

      setArticles(resp.articles)
      setCursor(resp.cursor ?? null)
      setHasMore(resp.hasMore)
      setCapped(resp.capped)
      setReadingIndex(null)
    } catch (err) {
      if (seq !== articlesReqSeqRef.current || activeSourceIdRef.current !== sourceId) return
      setArticlesError(err instanceof Error ? err.message : '加载订阅列表失败')
    } finally {
      if (seq === articlesReqSeqRef.current && activeSourceIdRef.current === sourceId) {
        setArticlesLoading(false)
      }
    }
  }, [])

  const loadSortsAndArticles = useCallback(async (sourceId: string, forceRefreshSorts = false) => {
    const seq = ++sortsReqSeqRef.current
    setSortsLoading(true)
    setSortsError('')
    setSortsResp(null)
    setActiveSort(null)
    articlesReqSeqRef.current += 1
    setArticlesLoading(false)
    setLoadingMore(false)
    setArticles([])
    setCursor(null)
    setHasMore(false)
    setCapped(false)
    setArticlesError('')
    setSearchKey('')

    try {
      const resp = await api.rssSorts(sourceId, forceRefreshSorts)
      if (seq !== sortsReqSeqRef.current || activeSourceIdRef.current !== sourceId) return
      setSortsResp(resp)
      if (!resp.singleUrl) {
        const firstSort = resp.sorts[0] ?? { name: '默认', url: activeSource?.sourceUrl ?? '' }
        setActiveSort(firstSort)
        void fetchArticles(sourceId, firstSort, { refresh: forceRefreshSorts })
      }
    } catch (err) {
      if (seq !== sortsReqSeqRef.current || activeSourceIdRef.current !== sourceId) return
      setSortsError(err instanceof Error ? err.message : '解析分类失败')
    } finally {
      if (seq === sortsReqSeqRef.current && activeSourceIdRef.current === sourceId) {
        setSortsLoading(false)
      }
    }
  }, [activeSource?.sourceUrl, fetchArticles])

  useEffect(() => {
    if (!activeSourceId) return
    void loadSortsAndArticles(activeSourceId, false)
  }, [activeSourceId, loadSortsAndArticles])

  const selectSource = (source: RssSourceSummary) => {
    setActiveSourceId(source.id)
    setMobileStep('articles')
    try {
      const url = new URL(window.location.href)
      url.searchParams.set('source', source.id)
      history.replaceState(null, '', `${url.pathname}${url.search}`)
    } catch {
      // ignore history errors
    }
  }

  const handleSelectSort = (sort: RssSortItem) => {
    if (!activeSource) return
    setActiveSort(sort)
    setSearchKey('')
    void fetchArticles(activeSource.id, sort)
  }

  const handleLoadMore = async () => {
    if (!activeSource || !cursor || loadingMore) return
    const seq = ++articlesReqSeqRef.current
    const srcId = activeSource.id
    setLoadingMore(true)
    try {
      const resp = await api.loadMoreRssArticles(srcId, cursor)
      if (seq !== articlesReqSeqRef.current || activeSourceIdRef.current !== srcId) return
      setArticles(prev => {
        const seen = new Set(prev.map(item => item.id))
        const appended = resp.articles.filter(item => !seen.has(item.id))
        return [...prev, ...appended]
      })
      setCursor(resp.cursor ?? null)
      setHasMore(resp.hasMore)
      setCapped(resp.capped)
    } catch (err) {
      if (seq !== articlesReqSeqRef.current) return
      toast.error(err instanceof Error ? err.message : '加载下一页失败')
    } finally {
      if (seq === articlesReqSeqRef.current) setLoadingMore(false)
    }
  }

  const handleChangeArticleStyle = async (nextStyle: number) => {
    if (!activeSource) return
    const prevStyle = activeSource.articleStyle
    setSources(prev => prev.map(s => (s.id === activeSource.id ? { ...s, articleStyle: nextStyle } : s)))
    try {
      await api.patchRssSource(activeSource.id, { articleStyle: nextStyle })
    } catch (err) {
      setSources(prev => prev.map(s => (s.id === activeSource.id ? { ...s, articleStyle: prevStyle } : s)))
      toast.error(err instanceof Error ? err.message : '保存样式偏好失败')
    }
  }

  const markArticleReadInState = useCallback((articleId: string) => {
    setArticles(prev => prev.map(item => (item.id === articleId ? { ...item, read: true } : item)))
  }, [])

  const syncReadStateAfterHistoryChange = useCallback(() => {
    const currentSourceId = activeSourceIdRef.current
    if (!currentSourceId) return
    void api.rssHistory().then(records => {
      if (activeSourceIdRef.current !== currentSourceId) return
      const readLinks = new Set(records.map(r => r.record))
      setArticles(prev => prev.map(item => {
        const nextRead = readLinks.has(item.link)
        return item.read === nextRead ? item : { ...item, read: nextRead }
      }))
    }).catch(() => undefined)
  }, [])

  const articleStyle = activeSource?.articleStyle ?? 0
  const readingArticle = readingIndex !== null ? articles[readingIndex] ?? null : null
  const singleTargetUrl = safeHttpUrl(sortsResp?.resolvedUrl || activeSource?.sourceUrl)

  return (
    <div className="m3-page m3-stack" style={{ gap: 14 }}>
      <div
        className="m3-explore-layout"
        data-mobile-step={mobileStep}
        data-list-collapsed={listCollapsed ? 'true' : 'false'}
      >
        {/* 左侧已启用订阅源栏 */}
        <aside className="m3-explore-sources-pane m3-stack" style={{ gap: 10 }}>
          <div className="m3-between" style={{ gap: 8 }}>
            <div className="m3-row" style={{ gap: 8 }}>
              <Icon name="rss" size={18} />
              <span className="m3-title-md">订阅</span>
              <M3Tag tone="primary">{sources.length}</M3Tag>
            </div>
            <div className="m3-row" style={{ gap: 2 }}>
              <M3IconButton size="sm" title="收藏夹" aria-label="收藏夹" onClick={() => setStarsOpen(true)}>
                <Icon name="star" size={17} />
              </M3IconButton>
              <M3IconButton size="sm" title="阅读历史" aria-label="阅读历史" onClick={() => setHistoryOpen(true)}>
                <Icon name="history" size={17} />
              </M3IconButton>
              <M3IconButton size="sm" title="管理订阅源" aria-label="管理订阅源" onClick={() => onManageRssSources(activeSource?.id)}>
                <Icon name="settings" size={17} />
              </M3IconButton>
            </div>
          </div>

          <M3TextField
            value={query}
            placeholder="搜索已启用订阅源…"
            clearable
            onChange={setQuery}
            icon={<Icon name="search" size={16} />}
          />

          <M3Select
            value={groupFilter}
            onChange={setGroupFilter}
            aria-label="筛选订阅分组"
            options={[
              { value: '', label: `全部分组 (${sources.length})` },
              ...(ungroupedCount > 0 ? [{ value: UNGROUPED_SOURCE_GROUP, label: `${UNGROUPED_SOURCE_GROUP} (${ungroupedCount})` }] : []),
              ...allGroups.map(name => ({ value: name, label: name })),
            ]}
          />

          <div className="m3-sources-list-scroll m3-stack" style={{ gap: 8 }}>
            {sourcesLoading ? (
              <div className="m3-empty-state" style={{ minHeight: 180 }}>
                <M3Spinner size={20} />
              </div>
            ) : filteredSources.length === 0 ? (
              <M3EmptyState
                icon={<Icon name="rss" size={26} />}
                title={
                  <div className="m3-stack" style={{ gap: 4 }}>
                    <span>{sources.length === 0 ? '暂无已启用订阅源' : '没有匹配的订阅源'}</span>
                    <span className="m3-body-xs m3-muted">
                      {sources.length === 0 ? '点击右上角设置按钮导入或新建 RSS / 规则订阅源。' : '可尝试清空搜索关键词或切换分组。'}
                    </span>
                  </div>
                }
                action={
                  sources.length === 0 ? (
                    <M3Button size="sm" variant="filled" onClick={() => onManageRssSources()}>
                      去管理订阅源
                    </M3Button>
                  ) : undefined
                }
              />
            ) : (
              filteredSources.map(source => {
                const active = source.id === activeSourceId
                return (
                  <div
                    key={source.id}
                    className={`m3-card m3-card-outlined m3-interactive ${active ? 'm3-rss-row-active' : ''}`}
                    style={{ padding: '10px 12px', cursor: 'pointer' }}
                    onClick={() => selectSource(source)}
                  >
                    <div className="m3-between" style={{ gap: 8 }}>
                      <div className="m3-row" style={{ gap: 10, minWidth: 0, flex: 1 }}>
                        <RssSourceAvatar src={source.sourceIcon} />
                        <div className="m3-stack" style={{ gap: 2, minWidth: 0, flex: 1 }}>
                          <div className="m3-row" style={{ gap: 6 }}>
                            <span className="m3-title-sm m3-truncate">{source.sourceName}</span>
                            {source.singleUrl && <M3Tag tone="primary">单源</M3Tag>}
                          </div>
                          <span className="m3-body-xs m3-muted m3-truncate">
                            {source.group || '未分组'}
                          </span>
                        </div>
                      </div>
                      <Icon name="chevronRight" size={16} className="m3-muted" />
                    </div>
                  </div>
                )
              })
            )}
          </div>
        </aside>

        {/* 右侧文章流 */}
        <section className="m3-explore-content-pane m3-stack" style={{ gap: 12, minWidth: 0 }}>
          {!activeSource ? (
            <M3EmptyState
              className="m3-sources-empty"
              icon={<Icon name="rss" size={32} />}
              title={
                <div className="m3-stack" style={{ gap: 4 }}>
                  <span>选择一个订阅源开始阅读</span>
                  <span className="m3-body-xs m3-muted">支持标准 RSS / Atom 订阅与 Legado HTML/JS 规则订阅源，支持收藏夹与阅读历史同步。</span>
                </div>
              }
              action={
                <div className="m3-row" style={{ gap: 8, flexWrap: 'wrap' }}>
                  <M3Button size="sm" variant="tonal" icon={<Icon name="star" size={15} />} onClick={() => setStarsOpen(true)}>
                    打开收藏夹
                  </M3Button>
                  <M3Button size="sm" variant="outlined" icon={<Icon name="settings" size={15} />} onClick={() => onManageRssSources()}>
                    管理订阅源
                  </M3Button>
                </div>
              }
            />
          ) : (
            <>
              <M3Card variant="outlined" className="m3-explore-header-card">
                <div className="m3-stack" style={{ gap: 10 }}>
                  <div className="m3-between" style={{ flexWrap: 'wrap', gap: 10 }}>
                    <div className="m3-row" style={{ gap: 8, minWidth: 0, flex: 1 }}>
                      <M3IconButton
                        size="sm"
                        className="m3-mobile-only"
                        aria-label="返回订阅源列表"
                        onClick={() => setMobileStep('sources')}
                      >
                        <Icon name="arrowLeft" size={18} />
                      </M3IconButton>
                      <M3IconButton
                        size="sm"
                        className="m3-desktop-only"
                        title={listCollapsed ? '展开订阅源栏' : '收起订阅源栏'}
                        aria-label={listCollapsed ? '展开订阅源栏' : '收起订阅源栏'}
                        onClick={() => setListCollapsed(prev => !prev)}
                      >
                        <Icon name="panelLeft" size={17} />
                      </M3IconButton>
                      <RssSourceAvatar src={activeSource.sourceIcon} />
                      <div className="m3-stack" style={{ gap: 2, minWidth: 0, flex: 1 }}>
                        <div className="m3-row" style={{ gap: 6, flexWrap: 'wrap' }}>
                          <span className="m3-title-md m3-truncate">{activeSource.sourceName}</span>
                          {activeSource.group && <M3Tag tone="neutral">{activeSource.group}</M3Tag>}
                          {activeSource.singleUrl && <M3Tag tone="primary">单源</M3Tag>}
                        </div>
                        <span className="m3-body-xs m3-muted m3-mono m3-truncate">{activeSource.sourceUrl}</span>
                      </div>
                    </div>

                    <div className="m3-row" style={{ gap: 6, flexWrap: 'wrap' }}>
                      {!sortsResp?.singleUrl && (
                        <M3Select
                          value={String(articleStyle)}
                          onChange={v => void handleChangeArticleStyle(Number(v) || 0)}
                          options={ARTICLE_STYLE_OPTIONS}
                          aria-label="文章排版样式"
                          style={{ width: 162 }}
                        />
                      )}
                      {activeSource.hasLogin && (
                        <M3Button
                          size="xs"
                          variant="outlined"
                          tone="neutral"
                          icon={<Icon name="key" size={14} />}
                          onClick={() => setLoginOpen(true)}
                        >
                          登录
                        </M3Button>
                      )}
                      <M3Button
                        size="xs"
                        variant="outlined"
                        tone="neutral"
                        icon={<Icon name="bug" size={14} />}
                        onClick={() => setDebugOpen(true)}
                      >
                        调试
                      </M3Button>
                      <M3IconButton
                        size="sm"
                        title="刷新当前订阅"
                        aria-label="刷新当前订阅"
                        disabled={sortsLoading || articlesLoading}
                        onClick={() => {
                          if (sortsResp?.singleUrl) {
                            void loadSortsAndArticles(activeSource.id, true)
                          } else if (activeSort) {
                            void fetchArticles(activeSource.id, activeSort, { refresh: true, key: searchKey.trim() || undefined })
                          } else {
                            void loadSortsAndArticles(activeSource.id, true)
                          }
                        }}
                      >
                        <Icon name="refresh" size={17} />
                      </M3IconButton>
                      <M3IconButton
                        size="sm"
                        title="编辑订阅源规则"
                        aria-label="编辑订阅源规则"
                        onClick={() => onManageRssSources(activeSource.id)}
                      >
                        <Icon name="edit" size={16} />
                      </M3IconButton>
                    </div>
                  </div>

                  {/* 分类标签栏 */}
                  {!sortsResp?.singleUrl && (sortsResp?.sorts.length ?? 0) > 1 && (
                    <div className="m3-row-wrap" style={{ gap: 6 }}>
                      {sortsResp?.sorts.map(sort => (
                        <M3Chip
                          key={`${sort.name}::${sort.url}`}
                          variant="filter"
                          selected={activeSort?.name === sort.name && activeSort?.url === sort.url}
                          onClick={() => handleSelectSort(sort)}
                        >
                          {sort.name}
                        </M3Chip>
                      ))}
                    </div>
                  )}

                  {/* 源内搜索 */}
                  {!sortsResp?.singleUrl && activeSource.hasSearch && activeSort && (
                    <div className="m3-row" style={{ gap: 8 }}>
                      <M3TextField
                        value={searchKey}
                        placeholder="在该订阅源内搜索…"
                        clearable
                        onChange={setSearchKey}
                        style={{ flex: 1 }}
                        onKeyDown={e => {
                          if (e.key === 'Enter') {
                            e.preventDefault()
                            void fetchArticles(activeSource.id, activeSort, {
                              refresh: true,
                              key: searchKey.trim() || undefined,
                            })
                          }
                        }}
                      />
                      <M3Button
                        size="sm"
                        variant="tonal"
                        icon={<Icon name="search" size={15} />}
                        onClick={() =>
                          void fetchArticles(activeSource.id, activeSort, {
                            refresh: true,
                            key: searchKey.trim() || undefined,
                          })
                        }
                      >
                        搜索
                      </M3Button>
                    </div>
                  )}
                </div>
              </M3Card>

              {sortsError && (
                <M3Alert tone="error" icon={<Icon name="alert" size={18} />}>
                  {sortsError}
                </M3Alert>
              )}

              {sortsLoading ? (
                <div className="m3-empty-state" style={{ minHeight: 220 }}>
                  <div className="m3-row" style={{ gap: 10 }}>
                    <M3Spinner size={20} />
                    <span className="m3-body-sm m3-muted">正在解析订阅源分类…</span>
                  </div>
                </div>
              ) : sortsResp?.singleUrl ? (
                <M3Card variant="outlined" style={{ padding: 20 }}>
                  <div className="m3-stack" style={{ gap: 12 }}>
                    <div className="m3-row" style={{ gap: 8 }}>
                      <M3Tag tone="primary">单源模式 (singleUrl)</M3Tag>
                      <span className="m3-body-sm m3-muted">该订阅源直接指向单一网页地址</span>
                    </div>
                    <div className="m3-body-sm m3-mono" style={{ wordBreak: 'break-all' }}>
                      {sortsResp.resolvedUrl || activeSource.sourceUrl}
                    </div>
                    <div className="m3-row-wrap" style={{ gap: 8 }}>
                      {singleTargetUrl && (
                        <M3Button
                          variant="filled"
                          icon={<Icon name="externalLink" size={15} />}
                          onClick={() => window.open(singleTargetUrl, '_blank', 'noopener,noreferrer')}
                        >
                          打开目标页面
                        </M3Button>
                      )}
                      <M3Button
                        variant="outlined"
                        tone="neutral"
                        icon={<Icon name="refresh" size={15} />}
                        onClick={() => void loadSortsAndArticles(activeSource.id, true)}
                      >
                        重新解析地址
                      </M3Button>
                    </div>
                  </div>
                </M3Card>
              ) : articlesLoading ? (
                <div className="m3-empty-state" style={{ minHeight: 240 }}>
                  <div className="m3-row" style={{ gap: 10 }}>
                    <M3Spinner size={20} />
                    <span className="m3-body-sm m3-muted">正在拉取订阅文章…</span>
                  </div>
                </div>
              ) : articlesError ? (
                <M3Alert tone="error" icon={<Icon name="alert" size={18} />}>
                  <div className="m3-stack" style={{ gap: 8 }}>
                    <span>{articlesError}</span>
                    {activeSort && (
                      <div>
                        <M3Button
                          size="xs"
                          variant="tonal"
                          onClick={() => void fetchArticles(activeSource.id, activeSort, { refresh: true })}
                        >
                          重试抓取
                        </M3Button>
                      </div>
                    )}
                  </div>
                </M3Alert>
              ) : articles.length === 0 ? (
                <M3EmptyState
                  icon={<Icon name="rss" size={28} />}
                  title={
                    <div className="m3-stack" style={{ gap: 4 }}>
                      <span>当前分类暂无文章</span>
                      <span className="m3-body-xs m3-muted">可点击右上角刷新按钮重新抓取，或打开“调试”排查订阅源规则。</span>
                    </div>
                  }
                  action={
                    activeSort ? (
                      <M3Button
                        size="sm"
                        variant="tonal"
                        icon={<Icon name="refresh" size={15} />}
                        onClick={() => void fetchArticles(activeSource.id, activeSort, { refresh: true })}
                      >
                        立即刷新
                      </M3Button>
                    ) : undefined
                  }
                />
              ) : (
                <div className="m3-stack" style={{ gap: 12 }}>
                  {capped && (
                    <M3Alert tone="info">
                      该分类已达本地缓存上限，展示最近抓取的文章列表。
                    </M3Alert>
                  )}

                  <div className={`m3-rss-articles m3-rss-style-${articleStyle}`}>
                    {articles.map((article, idx) => {
                      const imgSrc = article.imageProxyUrl || safeHttpUrl(article.image) || ''
                      const showImage = articleStyle !== 3 && Boolean(imgSrc)
                      return (
                        <article
                          key={article.id}
                          className={`m3-card m3-card-outlined m3-interactive m3-rss-article-card ${article.read ? 'm3-rss-article-read' : ''}`}
                          onClick={() => setReadingIndex(idx)}
                        >
                          {showImage && (
                            <div className="m3-rss-article-thumb-wrap">
                              <img
                                src={imgSrc}
                                alt=""
                                loading="lazy"
                                referrerPolicy="no-referrer"
                                className="m3-rss-article-thumb"
                              />
                            </div>
                          )}
                          <div className="m3-rss-article-body">
                            <h3 className="m3-rss-article-title">{article.title}</h3>
                            {article.description && articleStyle !== 2 && (
                              <p className="m3-rss-article-desc">{article.description}</p>
                            )}
                            <div className="m3-rss-article-meta">
                              {article.sort && <M3Tag tone="neutral">{article.sort}</M3Tag>}
                              {article.pubDate && <span>{article.pubDate}</span>}
                              {article.read && <span className="m3-rss-read-pill">已读</span>}
                            </div>
                          </div>
                        </article>
                      )
                    })}
                  </div>

                  {hasMore && cursor && (
                    <div className="m3-row" style={{ justifyContent: 'center', paddingTop: 6 }}>
                      <M3Button
                        variant="outlined"
                        tone="neutral"
                        loading={loadingMore}
                        onClick={() => void handleLoadMore()}
                      >
                        加载更多
                      </M3Button>
                    </div>
                  )}
                </div>
              )}
            </>
          )}
        </section>
      </div>

      {readingArticle && activeSource && (
        <RssReaderModal
          sourceId={activeSource.id}
          articleId={readingArticle.id}
          titleHint={readingArticle.title}
          hasPrev={readingIndex !== null && readingIndex > 0}
          hasNext={readingIndex !== null && readingIndex < articles.length - 1}
          onPrevArticle={() => setReadingIndex(idx => (idx !== null && idx > 0 ? idx - 1 : idx))}
          onNextArticle={() => setReadingIndex(idx => (idx !== null && idx < articles.length - 1 ? idx + 1 : idx))}
          onMarkedRead={markArticleReadInState}
          onClose={() => setReadingIndex(null)}
        />
      )}

      {starsOpen && (
        <RssStarsModal onClose={() => setStarsOpen(false)} />
      )}

      {historyOpen && (
        <RssHistoryModal
          onClose={() => setHistoryOpen(false)}
          onChanged={syncReadStateAfterHistoryChange}
        />
      )}

      {loginOpen && activeSource && (
        <SourceLoginModal
          mode="rss"
          sourceId={activeSource.id}
          sourceName={activeSource.sourceName}
          onClose={() => setLoginOpen(false)}
          onToast={(msg, type) => {
            if (type === 'error') toast.error(msg)
            else if (type === 'success') toast.success(msg)
            else toast.info(msg)
          }}
        />
      )}

      {debugOpen && activeSource && (
        <RssDebugModal
          sourceId={activeSource.id}
          sourceName={activeSource.sourceName}
          initialKey={activeSort?.name || ''}
          onClose={() => setDebugOpen(false)}
        />
      )}
    </div>
  )
}
