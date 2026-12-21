import { useCallback, useEffect, useMemo, useReducer, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import {
  api,
  BookGroup,
  BookshelfItem,
  BookshelfRefreshStatus,
  BookshelfRefreshTarget,
  Chapter,
  SearchResult,
  SourceSummary,
} from '../../api'
import { confirmDialog } from '../../ConfirmDialog'
import { AutomationCenter } from '../../AutomationCenter'
import { BookCover } from '../../BookCover'
import { BookExportModal } from '../../BookExportModal'
import type { DeviceTaskTab } from '../../appRoutes'
import { Icon } from '../../icons'
import { parseBookVariables } from '../../lib/bookVariables'
import { isLocalBook } from '../../localBook'
import { clearOfflineBook, getShelfSnapshot, saveShelfSnapshot } from '../../offlineStorage'
import { ReaderTheme } from '../../readerSettings'
import { cleanAuthor, cleanTitle } from '../../searchFilters'
import { ClearCacheScope, stepsForScope } from '../../shelfClearCache'
import { ShelfKindTag } from '../../ShelfKindTag'
import { SHELF_MODAL_SHELF, shelfItemKey, shelfModalReducer } from '../../shelfModalStack'
import { SourceSwitchModal } from '../../SourceSwitchModal'
import { toast } from '../../Toast'
import {
  M3Alert,
  M3Badge,
  M3Button,
  M3Card,
  M3Checkbox,
  M3ChipSet,
  M3EmptyState,
  M3FloatingToolbar,
  M3IconButton,
  M3Progress,
  M3Segmented,
  M3Select,
  M3Spinner,
  M3SplitButton,
  M3Tag,
  M3TextField,
  type M3TagTone,
} from '../../ui/m3'
import {
  BatchMoveGroupModal,
  BookManageModal,
  ClearCacheScopeModal,
  GroupManageModal,
  ShelfBookDetailModal,
} from './ShelfModals'

const CACHE_POLL_GRACE_MS = 30_000
const SHELF_REFRESH_POLL_MS = 900
const SHELF_REFRESH_ONLY_FINISHED_KEY = 'legado-shelf-refresh-only-finished-v1'
const SHELF_VIEW_MODE_KEY = 'legado-shelf-view-mode-v1'

type ShelfSortMode = 'lastRead' | 'latestUpdate' | 'name' | 'progress'
type ShelfViewMode = 'grid' | 'list'

function needsShelfAttention(item: BookshelfItem) {
  return item.cacheState === 'failed' || item.cacheState === 'paused' || item.updateError
}

function hasCacheTask(item: BookshelfItem) {
  return item.cacheState === 'pending' || item.cacheState === 'caching'
}

function canRefreshBook(item: BookshelfItem) {
  return item.canUpdate !== false && !isLocalBook(item)
}

function readOnlyFinishedPreference(group: string): boolean {
  try {
    const raw = localStorage.getItem(SHELF_REFRESH_ONLY_FINISHED_KEY)
    if (!raw) return false
    const parsed = JSON.parse(raw) as unknown
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return false
    return (parsed as Record<string, unknown>)[group] === true
  } catch {
    return false
  }
}

function saveOnlyFinishedPreference(group: string, value: boolean) {
  try {
    const raw = localStorage.getItem(SHELF_REFRESH_ONLY_FINISHED_KEY)
    const parsed = raw ? JSON.parse(raw) as unknown : null
    const values = parsed && typeof parsed === 'object' && !Array.isArray(parsed)
      ? parsed as Record<string, unknown>
      : {}
    values[group] = value
    localStorage.setItem(SHELF_REFRESH_ONLY_FINISHED_KEY, JSON.stringify(values))
  } catch {
    // ignore
  }
}

function readViewMode(): ShelfViewMode {
  try {
    return localStorage.getItem(SHELF_VIEW_MODE_KEY) === 'list' ? 'list' : 'grid'
  } catch {
    return 'grid'
  }
}

function formatRelativeTime(timestampMs?: number): string {
  if (!timestampMs || timestampMs <= 0) return ''
  const diff = Date.now() - timestampMs
  if (diff < 60_000) return '刚刚'
  const mins = Math.floor(diff / 60_000)
  if (mins < 60) return `${mins} 分钟前`
  const hours = Math.floor(mins / 60)
  if (hours < 24) return `${hours} 小时前`
  const days = Math.floor(hours / 24)
  if (days < 30) return `${days} 天前`
  return new Date(timestampMs).toLocaleDateString()
}

export default function ShelfPage({ onOpenBook, onOpenTasks, onShelfItemsChange, onRefreshRunningChange, sources, theme }: {
  onOpenBook: (item: BookshelfItem) => void
  onOpenTasks: (section?: DeviceTaskTab) => void
  onShelfItemsChange: (items: BookshelfItem[]) => void
  onRefreshRunningChange: (running: boolean) => void
  sources: SourceSummary[]
  theme: ReaderTheme
}) {
  const { t } = useTranslation()
  const [items, setItems] = useState<BookshelfItem[]>([])
  const [shelfLoaded, setShelfLoaded] = useState(false)
  const [groups, setGroups] = useState<BookGroup[]>([])
  const [selectedGroup, setSelectedGroup] = useState<string>('all')
  const [statusFilter, setStatusFilter] = useState<'all' | 'unread' | 'reading' | 'finished' | 'attention'>('all')
  const [searchQuery, setSearchQuery] = useState('')
  const [sortMode, setSortMode] = useState<ShelfSortMode>('lastRead')
  const [viewMode, setViewMode] = useState<ShelfViewMode>(readViewMode)
  const [message, setMessage] = useState('')
  const [switchingItem, setSwitchingItem] = useState<BookshelfItem | null>(null)
  const [exportingItem, setExportingItem] = useState<BookshelfItem | null>(null)
  const [detailItem, setDetailItem] = useState<BookshelfItem | null>(null)
  const [shelfModal, dispatchShelfModal] = useReducer(shelfModalReducer, SHELF_MODAL_SHELF)
  const managingItem = shelfModal.layer === 'manage' ? shelfModal.item : null
  const clearingCacheItem = shelfModal.layer === 'clearCacheScope' ? shelfModal.item : null
  const [clearingCache, setClearingCache] = useState(false)
  const [clearingScope, setClearingScope] = useState<ClearCacheScope | null>(null)
  const [uploading, setUploading] = useState(false)
  const [dragOver, setDragOver] = useState(false)
  const fileInputRef = useRef<HTMLInputElement>(null)
  const [managingGroups, setManagingGroups] = useState(false)
  const [batchMode, setBatchMode] = useState(false)
  const [selectedKeys, setSelectedKeys] = useState<Set<string>>(new Set())
  const [batchMoving, setBatchMoving] = useState(false)
  const previousStateRef = useRef<Map<string, string>>(new Map())
  const [refreshStatus, setRefreshStatus] = useState<BookshelfRefreshStatus | null>(null)
  const refreshWasRunningRef = useRef(false)
  const [refreshStarting, setRefreshStarting] = useState(false)
  const [onlyFinishedRefresh, setOnlyFinishedRefresh] = useState(() => readOnlyFinishedPreference('all'))
  const [updatingRefreshSettingKey, setUpdatingRefreshSettingKey] = useState<string | null>(null)
  const [removingBookKeys, setRemovingBookKeys] = useState<Set<string>>(() => new Set())
  const shelfModalOriginRef = useRef<HTMLElement | null>(null)
  const hadShelfBookModalRef = useRef(false)
  const hasShelfBookModal = Boolean(managingItem || clearingCacheItem || detailItem || switchingItem || exportingItem)

  const openManageFromShelf = useCallback((item: BookshelfItem, triggerEl?: HTMLElement | null) => {
    shelfModalOriginRef.current = triggerEl ?? (document.activeElement instanceof HTMLElement ? document.activeElement : null)
    dispatchShelfModal({ type: 'openManage', item })
  }, [])

  const openDetailFromShelf = useCallback((item: BookshelfItem, triggerEl?: HTMLElement | null) => {
    shelfModalOriginRef.current = triggerEl ?? (document.activeElement instanceof HTMLElement ? document.activeElement : null)
    setDetailItem(item)
  }, [])

  useEffect(() => {
    const hadModal = hadShelfBookModalRef.current
    hadShelfBookModalRef.current = hasShelfBookModal
    if (!hadModal || hasShelfBookModal) return
    const originEl = shelfModalOriginRef.current
    shelfModalOriginRef.current = null
    if (!originEl || typeof window === 'undefined') return
    const frame = window.requestAnimationFrame(() => {
      if (!originEl.isConnected) return
      if (document.querySelector('m-dialog[open]')) return
      const active = document.activeElement
      if (!active || active === document.body || active === document.documentElement) {
        originEl.focus({ preventScroll: true })
      }
    })
    return () => window.cancelAnimationFrame(frame)
  }, [hasShelfBookModal])

  const sourceNameById = useMemo(
    () => new Map(sources.map(s => [s.id, s.name])),
    [sources],
  )

  const handleViewModeChange = (next: ShelfViewMode) => {
    setViewMode(next)
    try {
      localStorage.setItem(SHELF_VIEW_MODE_KEY, next)
    } catch {
      // ignore
    }
  }

  const load = useCallback(async () => {
    try {
      const [list, groupList] = await Promise.all([
        api.bookshelf(),
        api.bookGroups(),
      ])
      list.forEach(curr => {
        const key = `${curr.sourceId}\u0000${curr.bookUrl}`
        const prevState = previousStateRef.current.get(key)
        const hadCacheTask = prevState === 'pending' || prevState === 'caching'
        if (hadCacheTask && curr.cacheState === 'ready') {
          toast.success(t('shelf.allCachedDone', '《{{name}}》全本离线缓存完成（共 {{count}} 章）', { name: curr.name, count: curr.cachedChapters }))
        } else if (hadCacheTask && curr.cacheState === 'failed') {
          toast.warning(t('shelf.cacheInterrupted', '《{{name}}》缓存中断：{{error}}', { name: curr.name, error: curr.cacheError || t('reader.incomplete', '未全部完成') }))
        }
        previousStateRef.current.set(key, curr.cacheState)
      })
      setItems(list)
      setShelfLoaded(true)
      saveShelfSnapshot(list)
      setGroups(groupList)
      setDetailItem(current => current
        ? list.find(item => item.sourceId === current.sourceId && item.bookUrl === current.bookUrl) ?? null
        : null)
    } catch (error) {
      const snapshot = getShelfSnapshot()
      if (snapshot) {
        setItems(snapshot as BookshelfItem[])
        setShelfLoaded(true)
        setMessage(t('shelf.offlineSnapshot', '服务器暂时不可用，正在显示本地书架快照'))
      } else {
        setMessage(error instanceof Error ? error.message : t('shelf.cannotLoad', '无法载入书架'))
      }
    }
  }, [t])

  useEffect(() => {
    void load()
  }, [load])

  const applyRefreshStatus = useCallback((status: BookshelfRefreshStatus) => {
    const wasRunning = refreshWasRunningRef.current
    setRefreshStatus(status)
    if (status.state === 'running') {
      refreshWasRunningRef.current = true
      return
    }
    if (!wasRunning) return

    refreshWasRunningRef.current = false
    void load()
    if (status.total === 0) {
      toast.info(t('shelf.refreshNoEligible', '当前范围内没有可刷新的在线书籍'))
      return
    }
    const newChapters = status.items.reduce((total, item) => total + Math.max(0, item.newChapters), 0)
    if (status.failed > 0) {
      toast.warning(t('shelf.refreshFinishedPartial', '目录刷新完成：成功 {{success}} 本，失败 {{failed}} 本，新增 {{chapters}} 章', {
        success: status.succeeded,
        failed: status.failed,
        chapters: newChapters,
      }))
    } else {
      toast.success(t('shelf.refreshFinished', '目录刷新完成：更新 {{count}} 本，新增 {{chapters}} 章', {
        count: status.succeeded,
        chapters: newChapters,
      }))
    }
  }, [load, t])

  useEffect(() => {
    let active = true
    void api.bookshelfRefreshStatus().then(status => {
      if (active) applyRefreshStatus(status)
    }).catch(() => undefined)
    return () => { active = false }
  }, [applyRefreshStatus])

  useEffect(() => {
    if (refreshStatus?.state !== 'running') return
    let active = true
    let polling = false
    const poll = async () => {
      if (polling) return
      polling = true
      try {
        const status = await api.bookshelfRefreshStatus()
        if (active) applyRefreshStatus(status)
      } catch {
        // continue next tick
      } finally {
        polling = false
      }
    }
    const timer = window.setInterval(() => void poll(), SHELF_REFRESH_POLL_MS)
    return () => {
      active = false
      window.clearInterval(timer)
    }
  }, [applyRefreshStatus, refreshStatus?.state])

  useEffect(() => {
    setOnlyFinishedRefresh(readOnlyFinishedPreference(selectedGroup))
  }, [selectedGroup])

  const setOnlyFinished = (value: boolean) => {
    setOnlyFinishedRefresh(value)
    saveOnlyFinishedPreference(selectedGroup, value)
  }

  const refreshBooks = async (targets: BookshelfRefreshTarget[], { onlyFinished = onlyFinishedRefresh, concurrency = 9 } = {}) => {
    if (refreshStarting || refreshStatus?.state === 'running') return
    if (targets.length === 0) {
      toast.info(t('shelf.refreshNothingSelected', '当前没有可刷新的书籍'))
      return
    }
    refreshWasRunningRef.current = true
    setRefreshStarting(true)
    try {
      const status = await api.refreshBookshelf({
        books: targets.map(({ sourceId, bookUrl }) => ({ sourceId, bookUrl })),
        onlyFinished,
        concurrency,
      })
      applyRefreshStatus(status)
    } catch (error) {
      refreshWasRunningRef.current = false
      toast.error(error instanceof Error ? error.message : t('shelf.refreshStartFailed', '无法开始刷新书架'))
    } finally {
      setRefreshStarting(false)
    }
  }

  const setCanUpdate = async (item: BookshelfItem, canUpdate: boolean) => {
    const key = `${item.sourceId}\u0000${item.bookUrl}`
    setUpdatingRefreshSettingKey(key)
    try {
      const updated = await api.setBookshelfCanUpdate(item.sourceId, item.bookUrl, canUpdate)
      setItems(values => values.map(value => value.sourceId === updated.sourceId && value.bookUrl === updated.bookUrl ? updated : value))
      dispatchShelfModal({ type: 'updateItem', item: updated })
      toast.success(canUpdate
        ? t('shelf.resumeUpdatesSuccess', '已恢复《{{name}}》的目录更新', { name: item.name })
        : t('shelf.pauseUpdatesSuccess', '已停止《{{name}}》的目录更新', { name: item.name }))
    } catch (error) {
      toast.error(error instanceof Error ? error.message : t('shelf.updateRefreshSettingFailed', '更新目录设置失败'))
    } finally {
      setUpdatingRefreshSettingKey(null)
    }
  }

  const handleImportFiles = async (files: FileList | File[]) => {
    const list = Array.from(files).filter(f => {
      const n = f.name.toLowerCase()
      return n.endsWith('.txt') || n.endsWith('.epub') || n.endsWith('.text')
    })
    if (list.length === 0) {
      toast.warning(t('shelf.pleaseSelectEbook', '请选择 .txt 或 .epub 格式的电子书文件'))
      return
    }
    setUploading(true)
    toast.info(t('shelf.parsingImportingBooks', '正在解析并导入 {{count}} 本本地书籍…', { count: list.length }))
    try {
      const resp = await api.importLocalBooks(list)
      if (resp.imported > 0) toast.success(t('shelf.importSuccessBooks', '成功导入 {{count}} 本本地书籍', { count: resp.imported }))
      if (resp.failed > 0) {
        const errorMsg = resp.results.filter(r => !r.success).map(r => `${r.filename}: ${r.error}`).join('; ')
        toast.error(t('shelf.importPartialFailedBooks', '部分导入失败 ({{count}} 本): {{error}}', { count: resp.failed, error: errorMsg }))
      }
      await load()
    } catch (e) {
      toast.error(e instanceof Error ? e.message : t('shelf.importLocalBooksFailed', '导入本地书籍失败'))
    } finally {
      setUploading(false)
    }
  }

  const caching = items.some(hasCacheTask)
  const cachingRef = useRef(caching)
  cachingRef.current = caching
  const pollGraceRef = useRef(0)

  useEffect(() => {
    if (!caching && Date.now() > pollGraceRef.current) return
    const timer = window.setInterval(() => {
      if (!cachingRef.current && Date.now() > pollGraceRef.current) {
        window.clearInterval(timer)
        return
      }
      void load()
    }, 1200)
    return () => window.clearInterval(timer)
  }, [caching, load])

  useEffect(() => {
    dispatchShelfModal({ type: 'syncSnapshot', items })
  }, [items])

  const remove = async (item: BookshelfItem): Promise<boolean> => {
    const confirmed = await confirmDialog({
      title: t('shelf.removeFromShelfTitle', '移出书架'),
      message: t('shelf.removeFromShelfConfirmDetailed', '移出“{{name}}”将清除书架、阅读进度和缓存封面，确定继续吗？', { name: item.name }),
      confirmLabel: t('shelf.removeAction', '移出'),
      tone: 'danger',
    })
    if (!confirmed) return false
    const itemKey = shelfItemKey(item)
    setRemovingBookKeys(prev => {
      if (prev.has(itemKey)) return prev
      const next = new Set(prev)
      next.add(itemKey)
      return next
    })
    try {
      await api.removeFromBookshelf(item.sourceId, item.bookUrl)
      setItems(values => values.filter(value => value.sourceId !== item.sourceId || value.bookUrl !== item.bookUrl))
      toast.info(t('shelf.bookRemoved', '《{{name}}》已移出书架', { name: item.name }))
      void load()
      return true
    } catch (error) {
      toast.error(error instanceof Error ? error.message : t('shelf.removeFailed', '移出失败'))
      return false
    } finally {
      setRemovingBookKeys(prev => {
        if (!prev.has(itemKey)) return prev
        const next = new Set(prev)
        next.delete(itemKey)
        return next
      })
    }
  }

  const cache = async (item: BookshelfItem, chapterConcurrency?: number): Promise<boolean> => {
    try {
      await api.cacheBookshelfBook(item.sourceId, item.bookUrl, chapterConcurrency)
      pollGraceRef.current = Date.now() + CACHE_POLL_GRACE_MS
      setItems(values => values.map(value => value.sourceId === item.sourceId && value.bookUrl === item.bookUrl ? { ...value, cacheState: 'caching', cacheError: undefined } : value))
      previousStateRef.current.set(`${item.sourceId}\u0000${item.bookUrl}`, 'caching')
      toast.info(chapterConcurrency == null
        ? t('shelf.addedToCacheQueue', { name: item.name, defaultValue: `已加入离线缓存队列：《${item.name}》` })
        : t('shelf.addedToCacheQueueWithConcurrency', { name: item.name, count: chapterConcurrency, defaultValue: `《${item.name}》已按 ${chapterConcurrency} 并发加入缓存队列` }))
      return true
    } catch (error) {
      toast.error(error instanceof Error ? error.message : t('shelf.cannotStartCache', '无法开始缓存'))
      return false
    }
  }

  const cancelCache = async (item: BookshelfItem) => {
    try {
      await api.cancelBookCache(item.sourceId, item.bookUrl)
      setItems(values => values.map(value => value.sourceId === item.sourceId && value.bookUrl === item.bookUrl ? { ...value, cacheState: 'failed', cacheError: t('shelf.cacheErrorCancelled', '已取消缓存') } : value))
      previousStateRef.current.set(`${item.sourceId}\u0000${item.bookUrl}`, 'failed')
      toast.info(t('shelf.cacheCancelled', '已取消《{{name}}》的离线缓存', { name: item.name }))
    } catch (error) {
      toast.error(error instanceof Error ? error.message : t('shelf.cancelCacheFailed', '取消缓存失败'))
    }
  }

  const clearCache = async (item: BookshelfItem, scope: ClearCacheScope) => {
    setClearingCache(true)
    setClearingScope(scope)
    const failedParts: string[] = []
    try {
      for (const step of stepsForScope(scope)) {
        try {
          if (step === 'content') await api.clearBookCacheData(item.sourceId, item.bookUrl)
          else await clearOfflineBook(item.sourceId, item.bookUrl)
        } catch {
          failedParts.push(step === 'content' ? '正文缓存' : '本机离线正文')
        }
      }
    } finally {
      setClearingCache(false)
      setClearingScope(null)
      dispatchShelfModal({ type: 'closeClearCacheScope' })
    }
    if (failedParts.length === 0) toast.success(t('shelf.clearCacheSuccess', '《{{name}}》缓存已清除', { name: item.name }))
    else toast.warning(t('shelf.clearCachePartial', '《{{name}}》部分缓存未清除：{{parts}}', { name: item.name, parts: failedParts.join('、') }))
    void load()
  }

  const handleSwitchShelfSource = async (chosen: { result: SearchResult; chapters: Chapter[]; targetChapterIndex: number }) => {
    const target = switchingItem
    if (!target) return
    const details = await api.details(chosen.result.sourceId, chosen.result.bookUrl, {
      name: chosen.result.name || target.name,
      author: chosen.result.author || target.author,
      tocUrl: chosen.result.tocUrl,
      bookKind: chosen.result.bookKind || target.bookKind,
      variables: parseBookVariables(target.variable),
    })
    const fallbackCover = details.coverUrl?.trim() ||
      chosen.result.coverUrl?.trim() ||
      target.alternateSources?.find(s => s.coverUrl?.trim())?.coverUrl?.trim()

    await api.switchBookshelfSource({
      oldSourceId: target.sourceId,
      oldBookUrl: target.bookUrl,
      book: {
        sourceId: details.sourceId,
        bookUrl: chosen.result.bookUrl,
        name: cleanTitle(details.name?.trim() || target.name) || target.name,
        author: cleanAuthor(details.author?.trim() || target.author) || target.author,
        tocUrl: details.tocUrl,
        coverUrl: fallbackCover || undefined,
        groupName: target.groupName,
        catalogChapters: chosen.chapters.length,
      },
      alternateSources: target.alternateSources,
    })
    setSwitchingItem(current =>
      current && current.sourceId === target.sourceId && current.bookUrl === target.bookUrl
        ? null
        : current,
    )
    await load()
  }

  const setCompleted = async (item: BookshelfItem, completed: boolean) => {
    try {
      const updated = await api.setBookshelfCompleted(item.sourceId, item.bookUrl, completed)
      setItems(values => values.map(value => value.sourceId === item.sourceId && value.bookUrl === item.bookUrl ? updated : value))
      toast.success(completed ? `已将《${item.name}》标记为已读` : `已将《${item.name}》恢复为在读`)
    } catch (error) {
      toast.error(error instanceof Error ? error.message : '更新阅读状态失败')
    }
  }

  const cacheStatusMeta = (item: BookshelfItem): { label: string; tone: M3TagTone } | null => {
    if (isLocalBook(item)) {
      const count = item.cachedChapters || item.totalChapters || 0
      return count > 0 ? { label: `${count} 章`, tone: 'neutral' } : null
    }
    if (item.cacheState === 'pending') return { label: '缓存排队', tone: 'primary' }
    if (item.cacheState === 'caching') {
      const pct = Math.min(100, Math.round((item.cachedChapters / Math.max(1, item.totalChapters || 1)) * 100))
      return { label: `缓存 ${pct}%`, tone: 'primary' }
    }
    if (item.cacheState === 'ready') return { label: `已缓存 ${item.cachedChapters}`, tone: 'success' }
    if (item.cacheState === 'failed') return { label: `缓存中断 ${item.cachedChapters}/${item.totalChapters || '?'}`, tone: 'error' }
    if (item.cacheState === 'paused') return { label: `已暂停 ${item.cachedChapters}/${item.totalChapters || '?'}`, tone: 'warning' }
    if (item.cachedChapters > 0) return { label: `已缓存 ${item.cachedChapters}/${item.totalChapters || item.catalogChapters || '?'}`, tone: 'neutral' }
    return null
  }

  const groupFilteredItems = useMemo(() => {
    if (selectedGroup === 'all') return items
    if (selectedGroup === '__ungrouped__') return items.filter(i => !i.groupName)
    return items.filter(i => i.groupName === selectedGroup)
  }, [items, selectedGroup])

  const visibleItems = useMemo(() => {
    const byStatus = statusFilter === 'all'
      ? groupFilteredItems
      : statusFilter === 'attention'
        ? groupFilteredItems.filter(needsShelfAttention)
        : statusFilter === 'finished'
          ? groupFilteredItems.filter(i => i.isReadFinished)
          : statusFilter === 'reading'
            ? groupFilteredItems.filter(i => i.isReading)
            : groupFilteredItems.filter(i => i.isUnread)

    const kw = searchQuery.trim().toLowerCase()
    const filtered = !kw
      ? byStatus
      : byStatus.filter(item => {
          const srcName = sourceNameById.get(item.sourceId) || item.sourceId
          return (
            item.name.toLowerCase().includes(kw) ||
            (item.author || '').toLowerCase().includes(kw) ||
            srcName.toLowerCase().includes(kw) ||
            (item.latestChapterTitle || '').toLowerCase().includes(kw)
          )
        })

    return [...filtered].sort((a, b) => {
      if (sortMode === 'name') return a.name.localeCompare(b.name, 'zh-CN')
      if (sortMode === 'latestUpdate') return (b.latestChapterTime || 0) - (a.latestChapterTime || 0)
      if (sortMode === 'progress') {
        const pa = (a.catalogChapters || a.totalChapters) > 0 ? ((a.chapterIndex ?? -1) + 1) / (a.catalogChapters || a.totalChapters) : 0
        const pb = (b.catalogChapters || b.totalChapters) > 0 ? ((b.chapterIndex ?? -1) + 1) / (b.catalogChapters || b.totalChapters) : 0
        return pb - pa
      }
      return (b.lastReadAt || 0) - (a.lastReadAt || 0)
    })
  }, [groupFilteredItems, statusFilter, searchQuery, sortMode, sourceNameById])

  const refreshStatusByBook = useMemo(
    () => new Map((refreshStatus?.items ?? []).map(item => [`${item.sourceId}\u0000${item.bookUrl}`, item])),
    [refreshStatus],
  )

  const visibleRefreshableItems = useMemo(
    () => visibleItems.filter(item => canRefreshBook(item) && (!onlyFinishedRefresh || item.isReadFinished)),
    [onlyFinishedRefresh, visibleItems],
  )

  const refreshRunning = refreshStarting || refreshStatus?.state === 'running'
  const refreshableBookKeys = useMemo(
    () => new Set(items.filter(canRefreshBook).map(item => `${item.sourceId}\u0000${item.bookUrl}`)),
    [items],
  )

  const groupCounts = useMemo(() => {
    let ungrouped = 0
    items.forEach(i => { if (!i.groupName) ungrouped++ })
    return { ungrouped, all: items.length }
  }, [items])

  const statusCounts = useMemo(() => ({
    all: groupFilteredItems.length,
    unread: groupFilteredItems.filter(i => i.isUnread).length,
    reading: groupFilteredItems.filter(i => i.isReading).length,
    finished: groupFilteredItems.filter(i => i.isReadFinished).length,
    attention: groupFilteredItems.filter(needsShelfAttention).length,
  }), [groupFilteredItems])

  const shelfMetrics = useMemo(() => ({
    total: items.length,
    reading: items.filter(item => item.isReading).length,
    finished: items.filter(item => item.isReadFinished).length,
    unread: items.filter(item => item.isUnread).length,
    cached: items.filter(item => item.cacheState === 'ready' || isLocalBook(item)).length,
    updated: items.filter(item => item.lastCheckCount > 0).length,
    interrupted: items.filter(needsShelfAttention).length,
  }), [items])

  const continueReading = useMemo(
    () => [...items]
      .filter(item => item.isReading && !item.isReadFinished)
      .sort((a, b) => b.lastReadAt - a.lastReadAt)
      .slice(0, 3),
    [items],
  )

  useEffect(() => {
    if (!shelfLoaded) return
    onShelfItemsChange(items)
  }, [items, onShelfItemsChange, shelfLoaded])

  useEffect(() => {
    onRefreshRunningChange(refreshStatus?.state === 'running')
  }, [onRefreshRunningChange, refreshStatus?.state])

  const toggleSelectKey = (key: string) => {
    setSelectedKeys(prev => {
      const next = new Set(prev)
      if (next.has(key)) next.delete(key)
      else next.add(key)
      return next
    })
  }

  const getSelectedBookKeys = () => Array.from(selectedKeys).map(k => {
    const [sourceId, bookUrl] = k.split('\u0000')
    return { sourceId, bookUrl }
  })

  const handleBatchMoveGroup = async (targetGroup: string | null) => {
    const keys = getSelectedBookKeys()
    if (keys.length === 0) return
    try {
      await api.batchBookshelf({ action: 'move_group', items: keys, targetGroup: targetGroup ?? '' })
      toast.success(targetGroup ? `已将 ${keys.length} 本移至「${targetGroup}」` : `已将 ${keys.length} 本移至「未分组」`)
      setSelectedKeys(new Set())
      setBatchMode(false)
      await load()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '批量移动失败')
    }
  }

  const handleBatchMarkCompleted = async (completed: boolean) => {
    const keys = getSelectedBookKeys()
    if (keys.length === 0) return
    try {
      await api.batchBookshelf({ action: 'mark_completed', items: keys, completed })
      toast.success(completed ? `已将 ${keys.length} 本标为已读` : `已将 ${keys.length} 本标为在读`)
      setSelectedKeys(new Set())
      await load()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '批量更新阅读状态失败')
    }
  }

  const handleBatchDelete = async () => {
    const keys = getSelectedBookKeys()
    if (keys.length === 0) return
    const confirmed = await confirmDialog({
      title: '批量移出书架',
      message: `确定将选中的 ${keys.length} 本书籍移出书架吗？将清除阅读进度与离线缓存。`,
      confirmLabel: '移出',
      tone: 'danger',
    })
    if (!confirmed) return
    try {
      await api.batchBookshelf({ action: 'delete', items: keys })
      toast.info(`已移出 ${keys.length} 本书籍`)
      setSelectedKeys(new Set())
      setBatchMode(false)
      await load()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '批量移出失败')
    }
  }

  const handleBatchReclean = async () => {
    const keys = getSelectedBookKeys()
    if (keys.length === 0) return
    try {
      const res = await api.batchRecleanBookCache(keys)
      toast.success(`批量重洗完成，共处理 ${res.totalRecleaned} 章`)
      setSelectedKeys(new Set())
      setBatchMode(false)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '批量重洗失败')
    }
  }

  return (
    <div
      className={dragOver ? 'legado-dropzone-active m3-stack' : 'm3-stack'}
      style={{ gap: 16, borderRadius: 16 }}
      onDragOver={e => { e.preventDefault(); setDragOver(true) }}
      onDragLeave={e => { if (!e.currentTarget.contains(e.relatedTarget as Node)) setDragOver(false) }}
      onDrop={e => {
        e.preventDefault()
        setDragOver(false)
        if (e.dataTransfer.files && e.dataTransfer.files.length > 0) void handleImportFiles(e.dataTransfer.files)
      }}
    >
      {/* Header Row */}
      <div className="m3-between m3-wrap m3-gap-2-5">
        <div className="m3-row m3-gap-2-5">
          <h1 className="m3-title-lg m3-desktop-title">{t('header.shelf', '书架')}</h1>
          <M3Tag tone="primary">{items.length} 本</M3Tag>
        </div>

        <div className="m3-row-wrap">
          <M3SplitButton
            size="sm"
            variant="outlined"
            tone="neutral"
            loading={refreshRunning}
            disabled={refreshRunning || uploading}
            icon={<Icon name="refresh" size={15} />}
            label={
              refreshRunning
                ? `${refreshStatus?.completed ?? 0}/${refreshStatus?.total ?? 0}`
                : onlyFinishedRefresh ? '更新已读完' : '更新目录'
            }
            trailingLabel="更新选项"
            groupLabel="更新目录与分组选项"
            onClick={() => {
              if (visibleRefreshableItems.length === 0) {
                toast.info(t('shelf.refreshNothingSelected', '当前没有可刷新的书籍'))
                return
              }
              void refreshBooks(visibleItems)
            }}
            items={[
              {
                key: 'only-finished',
                label: `${onlyFinishedRefresh ? '✓ ' : ''}仅更新已读完`,
                onClick: () => setOnlyFinished(!onlyFinishedRefresh),
              },
              {
                key: 'manage-groups',
                label: '管理分组',
                icon: <Icon name="folder" size={15} />,
                onClick: () => setManagingGroups(true),
              },
            ]}
          />

          <input
            ref={fileInputRef}
            type="file"
            multiple
            accept=".txt,.epub,.text,application/epub+zip,text/plain"
            style={{ display: 'none' }}
            onChange={e => {
              if (e.target.files && e.target.files.length > 0) {
                void handleImportFiles(e.target.files)
                e.target.value = ''
              }
            }}
          />
          <M3Button
            size="sm"
            variant="outlined"
            tone="neutral"
            loading={uploading}
            icon={<Icon name="upload" size={15} />}
            onClick={() => fileInputRef.current?.click()}
          >
            {uploading ? '导入中…' : '导入'}
          </M3Button>

          <M3Button
            size="sm"
            variant={batchMode ? 'filled' : 'tonal'}
            icon={<Icon name={batchMode ? 'check' : 'list'} size={15} />}
            onClick={() => {
              if (batchMode) {
                setBatchMode(false)
                setSelectedKeys(new Set())
              } else {
                setBatchMode(true)
              }
            }}
          >
            {batchMode ? '完成' : '批量'}
          </M3Button>
        </div>
      </div>

      {/* High-Signal Bookshelf Overview Tiles */}
      {items.length > 0 && (
        <div className="m3-grid-stats">
          <div className="m3-stat-tile">
            <span className="m3-stat-label">藏书 · {groups.length} 分组</span>
            <span className="m3-stat-value">{shelfMetrics.total}</span>
          </div>
          <div className="m3-stat-tile">
            <span className="m3-stat-label">在读 · 已读 {shelfMetrics.finished}</span>
            <span className="m3-stat-value">{shelfMetrics.reading}</span>
          </div>
          <div className="m3-stat-tile">
            <span className="m3-stat-label">已全本离线</span>
            <span className="m3-stat-value">{shelfMetrics.cached}</span>
          </div>
          <div
            className="m3-stat-tile"
            style={{
              cursor: shelfMetrics.interrupted > 0 ? 'pointer' : undefined,
              borderColor: shelfMetrics.interrupted > 0 ? 'var(--mtrl-sys-color-error)' : undefined,
            }}
            onClick={() => {
              if (shelfMetrics.interrupted > 0) setStatusFilter('attention')
            }}
          >
            <span className="m3-stat-label">
              {shelfMetrics.interrupted > 0 ? '需处理异常' : shelfMetrics.updated > 0 ? '有新章节' : '未读'}
            </span>
            <span
              className="m3-stat-value"
              style={{ color: shelfMetrics.interrupted > 0 ? 'var(--mtrl-sys-color-error)' : undefined }}
            >
              {shelfMetrics.interrupted > 0
                ? shelfMetrics.interrupted
                : shelfMetrics.updated > 0
                  ? shelfMetrics.updated
                  : shelfMetrics.unread}
            </span>
          </div>
        </div>
      )}

      {/* Continue Reading Strip */}
      {continueReading.length > 0 && (
        <div className="m3-stack m3-gap-2">
          <span className="m3-body-xs m3-muted m3-strong">继续阅读</span>
          <div
            style={{
              display: 'grid',
              gridTemplateColumns: 'repeat(auto-fit, minmax(min(100%, 260px), 1fr))',
              gap: 10,
            }}
          >
            {continueReading.map(item => {
              const total = item.catalogChapters || item.totalChapters || 0
              const current = total > 0 ? Math.min(total, (item.chapterIndex ?? 0) + 1) : 0
              const pct = total > 0 ? Math.round((current / total) * 100) : 0
              const readTime = formatRelativeTime(item.lastReadAt)
              return (
                <M3Card
                  key={`${item.sourceId}\u0000${item.bookUrl}`}
                  variant="filled"
                  clickable
                  onClick={() => onOpenBook(item)}
                  style={{ padding: 10 }}
                >
                  <div className="m3-row m3-gap-3">
                    <div style={{ width: 44 }} className="legado-cover-frame">
                      <BookCover coverKey={item.coverKey} coverUrl={item.coverUrl} name={item.name} />
                    </div>
                    <div className="m3-stack m3-flex-1 m3-gap-1">
                      <div className="m3-between m3-gap-1-5">
                        <span className="m3-title-sm m3-truncate">{item.name}</span>
                        {readTime && <span className="m3-body-xs m3-muted m3-shrink-0">{readTime}</span>}
                      </div>
                      <span className="m3-body-xs m3-muted m3-truncate">
                        {current > 0 ? `第 ${current}/${total || '?'} 章` : '未开始'}
                        {total > 0 ? ` · ${pct}%` : ''}
                        {item.author ? ` · ${item.author}` : ''}
                      </span>
                      {total > 0 && <M3Progress value={pct} shape="flat" />}
                    </div>
                    <Icon name="chevronRight" size={16} />
                  </div>
                </M3Card>
              )
            })}
          </div>
        </div>
      )}

      <AutomationCenter
        items={items}
        refreshStatus={refreshStatus}
        caching={caching}
        onOpenBook={item => dispatchShelfModal({ type: 'openManage', item })}
        onOpenTasks={onOpenTasks}
      />

      {/* Group Chips + Search/Sort/View Controls */}
      <div className="m3-stack m3-gap-4">
        <div className="m3-between m3-gap-2">
          <M3ChipSet
            selection="single"
            selectionRequired
            scrollable
            aria-label="书架分组筛选"
            className="m3-flex-1"
            items={[
              {
                key: 'all',
                label: `全部 (${groupCounts.all})`,
                variant: 'filter',
                selected: selectedGroup === 'all',
                onClick: () => setSelectedGroup('all'),
              },
              {
                key: '__ungrouped__',
                label: `未分组 (${groupCounts.ungrouped})`,
                variant: 'filter',
                selected: selectedGroup === '__ungrouped__',
                onClick: () => setSelectedGroup('__ungrouped__'),
              },
              ...groups.map(g => ({
                key: String(g.id),
                label: `${g.name} (${g.bookCount})`,
                variant: 'filter' as const,
                selected: selectedGroup === g.name,
                onClick: () => setSelectedGroup(g.name),
              })),
            ]}
          />
          <M3IconButton size="sm" onClick={() => setManagingGroups(true)} title="管理分组" aria-label="管理分组">
            <Icon name="settings" size={17} />
          </M3IconButton>
        </div>

        <div className="m3-shelf-filter-bar">
          <M3ChipSet
            selection="single"
            selectionRequired
            scrollable
            aria-label="阅读状态筛选"
            style={{ flex: '1 1 auto' }}
            items={([
              ['all', '全部'],
              ['reading', '在读'],
              ['unread', '未读'],
              ['finished', '已读'],
              ...(statusCounts.attention > 0 || statusFilter === 'attention' ? [['attention', '需处理'] as const] : []),
            ] as ReadonlyArray<readonly ['all' | 'unread' | 'reading' | 'finished' | 'attention', string]>).map(([key, label]) => ({
              key,
              label: `${label} ${statusCounts[key]}`,
              variant: 'filter' as const,
              selected: statusFilter === key,
              onClick: () => setStatusFilter(key),
            }))}
          />

          <div className="m3-shelf-controls">
            <M3TextField
              clearable
              density="compact"
              icon={<Icon name="search" size={15} />}
              placeholder="书名、作者或书源"
              aria-label="筛选书名、作者或书源"
              value={searchQuery}
              onChange={setSearchQuery}
              className="m3-shelf-search"
            />
            <div className="m3-shelf-sort-view">
              <M3Select
                aria-label="排序方式"
                density="compact"
                value={sortMode}
                onChange={v => setSortMode((v as ShelfSortMode) || 'lastRead')}
                className="m3-shelf-sort"
                options={[
                  { value: 'lastRead', label: '最近阅读' },
                  { value: 'latestUpdate', label: '最近更新' },
                  { value: 'progress', label: '阅读进度' },
                  { value: 'name', label: '书名排序' },
                ]}
              />
              <M3Segmented
                value={viewMode}
                onChange={handleViewModeChange}
                size="s"
                aria-label="视图切换"
                options={[
                  { value: 'grid', label: '网格', icon: <Icon name="grid" size={14} /> },
                  { value: 'list', label: '列表', icon: <Icon name="list" size={14} /> },
                ]}
              />
            </div>
          </div>
        </div>
      </div>

      {message && (
        <M3Alert tone="warning" icon={<Icon name="alert" size={18} />}>
          {message}
        </M3Alert>
      )}

      {refreshStatus && refreshStatus.total > 0 && (refreshStatus.state === 'running' || refreshStatus.failed > 0) && (
        <div className="m3-surface-box m3-stack m3-gap-2">
          <div className="m3-between">
            <div className="m3-row">
              <Icon name={refreshStatus.state === 'running' ? 'refresh' : 'activity'} size={16} className={refreshStatus.state === 'running' ? 'spin' : undefined} />
              <span className="m3-title-sm">
                {refreshStatus.state === 'running' ? '正在刷新目录' : '目录刷新完成'}
              </span>
            </div>
            <M3Tag tone="primary">{refreshStatus.completed} / {refreshStatus.total}</M3Tag>
          </div>
          <M3Progress value={Math.round((refreshStatus.completed / Math.max(1, refreshStatus.total)) * 100)} />
          {refreshStatus.failed > 0 && (
            <div className="m3-stack m3-gap-1-5">
              {refreshStatus.items.filter(item => item.state === 'failed').map(item => (
                <div key={`${item.sourceId}\u0000${item.bookUrl}`} className="m3-between m3-wrap">
                  <span className="m3-body-xs m3-truncate" style={{ color: 'var(--mtrl-sys-color-error)', flex: 1 }}>
                    {item.name}{item.error ? `：${item.error}` : ''}
                  </span>
                  <M3Button
                    size="xs"
                    variant="tonal"
                    tone="danger"
                    icon={<Icon name="refresh" size={13} />}
                    disabled={refreshRunning || !refreshableBookKeys.has(`${item.sourceId}\u0000${item.bookUrl}`)}
                    onClick={() => void refreshBooks([item], { onlyFinished: false, concurrency: 1 })}
                  >
                    重试目录
                  </M3Button>
                </div>
              ))}
            </div>
          )}
        </div>
      )}

      {/* Shelf Items */}
      {items.length === 0 && !message ? (
        <M3EmptyState
          icon={<Icon name="book" size={24} />}
          title={t('shelf.emptyTitle', '书架为空')}
          action={
            <M3Button
              variant="filled"
              loading={uploading}
              icon={<Icon name="upload" size={16} />}
              onClick={() => fileInputRef.current?.click()}
            >
              导入本地书籍
            </M3Button>
          }
        />
      ) : visibleItems.length === 0 ? (
        <M3EmptyState
          icon={<Icon name="search" size={22} />}
          title={t('shelf.emptyFilterTitle', '无匹配书籍')}
        />
      ) : viewMode === 'list' ? (
        <div className="m3-stack m3-gap-2-5">
          {visibleItems.map(item => {
            const itemKey = `${item.sourceId}\u0000${item.bookUrl}`
            const isSelected = selectedKeys.has(itemKey)
            const cacheMeta = cacheStatusMeta(item)
            const isCaching = item.cacheState === 'caching'
            const cachePct = Math.min(100, Math.round((item.cachedChapters / Math.max(1, item.totalChapters || 1)) * 100))
            const readingTotal = item.catalogChapters || item.totalChapters || 0
            const readingChapter = readingTotal > 0
              ? item.isUnread && !item.isReadFinished
                ? 0
                : Math.min(readingTotal, item.chapterIndex == null ? 0 : item.chapterIndex + 1)
              : 0
            const readingPct = readingTotal > 0 ? Math.round((readingChapter / readingTotal) * 100) : 0
            const srcLabel = isLocalBook(item) ? '本地文件' : (sourceNameById.get(item.sourceId) || item.sourceId)
            const lastReadLabel = formatRelativeTime(item.lastReadAt)
            const lastUpdateLabel = formatRelativeTime(item.latestChapterTime)

            return (
              <M3Card
                key={itemKey}
                variant={isSelected ? 'filled' : 'outlined'}
                clickable={batchMode}
                onClick={batchMode ? () => toggleSelectKey(itemKey) : undefined}
                style={{
                  padding: 12,
                  borderColor: isSelected
                    ? 'var(--mtrl-sys-color-primary)'
                    : item.updateError
                      ? 'var(--mtrl-sys-color-error)'
                      : undefined,
                }}
              >
                <div className="m3-row" style={{ alignItems: 'flex-start', gap: 14 }}>
                  {batchMode && (
                    <span onClick={e => e.stopPropagation()} style={{ paddingTop: 2 }}>
                      <M3Checkbox
                        checked={isSelected}
                        aria-label={`选择《${item.name}》`}
                        onChange={() => toggleSelectKey(itemKey)}
                      />
                    </span>
                  )}

                  <div
                    className="legado-cover-frame"
                    style={{ width: 64, cursor: 'pointer' }}
                    onClick={() => (batchMode ? toggleSelectKey(itemKey) : onOpenBook(item))}
                  >
                    <BookCover coverKey={item.coverKey} coverUrl={item.coverUrl} name={item.name} />
                    <ShelfKindTag bookKind={item.bookKind} local={isLocalBook(item)} />
                  </div>

                  <div className="m3-stack m3-flex-1 m3-gap-1-5">
                    <div className="m3-between m3-wrap m3-gap-2">
                      <div className="m3-row" style={{ gap: 8, flex: 1, minWidth: 160 }}>
                        <span
                          className="m3-title-md m3-truncate"
                          style={{ cursor: 'pointer' }}
                          onClick={() => (batchMode ? toggleSelectKey(itemKey) : onOpenBook(item))}
                        >
                          {item.name}
                        </span>
                        {item.lastCheckCount > 0 && (
                          <M3Tag tone="primary" variant="filled" size="xs">+{item.lastCheckCount} 新章</M3Tag>
                        )}
                      </div>
                      <div className="m3-row m3-gap-1-5">
                        {lastReadLabel && <span className="m3-body-xs m3-muted">读于 {lastReadLabel}</span>}
                        {lastUpdateLabel && <span className="m3-body-xs m3-muted">· 更于 {lastUpdateLabel}</span>}
                      </div>
                    </div>

                    <div className="m3-row-wrap m3-gap-1-5">
                      <span className="m3-body-xs m3-muted">
                        {item.author || t('common.unknownAuthor', '未知作者')} · {srcLabel}
                      </span>
                      {item.groupName && <M3Tag tone="neutral" variant="outlined" size="xs">{item.groupName}</M3Tag>}
                      {cacheMeta && <M3Tag tone={cacheMeta.tone} size="xs">{cacheMeta.label}</M3Tag>}
                      {item.canUpdate === false && !isLocalBook(item) && <M3Tag tone="neutral" size="xs">已停更</M3Tag>}
                      {item.updateError && <M3Tag tone="error" size="xs">更新失败</M3Tag>}
                    </div>

                    {item.latestChapterTitle && (
                      <span className="m3-body-xs m3-muted m3-truncate" title={item.latestChapterTitle}>
                        最新：{item.latestChapterTitle}
                      </span>
                    )}

                    <div className="m3-row m3-gap-2-5">
                      <div style={{ flex: 1, maxWidth: 260 }}>
                        <M3Progress value={isCaching ? cachePct : readingPct} shape={isCaching ? 'wavy' : 'flat'} />
                      </div>
                      <span className="m3-body-xs m3-muted" style={{ fontVariantNumeric: 'tabular-nums' }}>
                        {item.isReadFinished
                          ? `已读完 (${readingTotal} 章)`
                          : readingTotal > 0
                            ? `第 ${readingChapter}/${readingTotal} 章 (${readingPct}%)`
                            : '未开始'}
                      </span>
                    </div>
                  </div>

                  {!batchMode && (
                    <div className="m3-row" style={{ gap: 4, flexShrink: 0, alignSelf: 'center' }}>
                      <M3Button size="xs" variant="tonal" onClick={() => onOpenBook(item)}>
                        {item.isReading ? '继续' : '阅读'}
                      </M3Button>
                      <M3IconButton size="sm" onClick={e => openDetailFromShelf(item, e.currentTarget)} title="书籍详情">
                        <Icon name="file" size={16} />
                      </M3IconButton>
                      <M3IconButton size="sm" onClick={e => openManageFromShelf(item, e.currentTarget)} title="书籍管理">
                        <Icon name="more" size={16} />
                      </M3IconButton>
                    </div>
                  )}
                </div>
              </M3Card>
            )
          })}
        </div>
      ) : (
        <div className="m3-grid-books">
          {visibleItems.map(item => {
            const openItem = () => onOpenBook(item)
            const cacheMeta = cacheStatusMeta(item)
            const isCaching = item.cacheState === 'caching'
            const cachePct = Math.min(100, Math.round((item.cachedChapters / Math.max(1, item.totalChapters || 1)) * 100))
            const itemKey = `${item.sourceId}\u0000${item.bookUrl}`
            const isSelected = selectedKeys.has(itemKey)
            const refreshItemStatus = refreshStatusByBook.get(itemKey)
            const isRefreshingItem = refreshItemStatus?.state === 'queued' || refreshItemStatus?.state === 'running'
            const readingTotal = item.catalogChapters || item.totalChapters || 0
            const readingChapter = readingTotal > 0
              ? item.isUnread && !item.isReadFinished
                ? 0
                : Math.min(readingTotal, item.chapterIndex == null ? 0 : item.chapterIndex + 1)
              : 0
            const readingPct = readingTotal > 0 ? Math.round((readingChapter / readingTotal) * 100) : 0
            const srcLabel = isLocalBook(item) ? '本地' : (sourceNameById.get(item.sourceId) || item.sourceId)
            const timeLabel = formatRelativeTime(item.lastReadAt || item.latestChapterTime)

            return (
              <M3Card
                key={itemKey}
                variant={isSelected ? 'filled' : 'outlined'}
                className="legado-book-card"
                onClick={batchMode ? () => toggleSelectKey(itemKey) : undefined}
                style={{
                  cursor: batchMode ? 'pointer' : undefined,
                  borderColor: isSelected
                    ? 'var(--mtrl-sys-color-primary)'
                    : item.updateError
                      ? 'var(--mtrl-sys-color-error)'
                      : undefined,
                }}
              >
                <div className="legado-book-card-body">
                {/* Cover */}
                <div
                  className="legado-cover-frame"
                  style={{ cursor: 'pointer', width: '100%' }}
                  onClick={batchMode ? e => { e.stopPropagation(); toggleSelectKey(itemKey) } : openItem}
                  role="button"
                  tabIndex={0}
                  onKeyDown={e => {
                    if (e.key === 'Enter' || e.key === ' ') {
                      e.preventDefault()
                      if (batchMode) toggleSelectKey(itemKey)
                      else openItem()
                    }
                  }}
                  aria-label={batchMode ? `选择 ${item.name}` : `阅读 ${item.name}`}
                >
                  <BookCover coverKey={item.coverKey} coverUrl={item.coverUrl} name={item.name} />
                  <ShelfKindTag bookKind={item.bookKind} local={isLocalBook(item)} />

                  {batchMode && (
                    <div style={{ position: 'absolute', top: 6, left: 6, zIndex: 3 }} onClick={e => e.stopPropagation()}>
                      <M3Checkbox
                        checked={isSelected}
                        aria-label={`选择《${item.name}》`}
                        onChange={() => toggleSelectKey(itemKey)}
                      />
                    </div>
                  )}

                  {!batchMode && item.lastCheckCount > 0 && (
                    <M3Badge
                      color="primary"
                      label={`+${item.lastCheckCount}`}
                      max={999}
                      aria-label={`新增 ${item.lastCheckCount} 章`}
                      style={{ position: 'absolute', top: 6, left: 6, zIndex: 3 }}
                    />
                  )}

                  {cacheMeta && (
                    <M3Tag
                      tone={cacheMeta.tone}
                      variant="filled"
                      size="xs"
                      style={{
                        position: 'absolute',
                        bottom: isCaching ? 12 : 6,
                        left: 6,
                        zIndex: 2,
                        maxWidth: 'calc(100% - 12px)',
                      }}
                    >
                      {cacheMeta.label}
                    </M3Tag>
                  )}

                  {isRefreshingItem && (
                    <div
                      style={{
                        position: 'absolute',
                        inset: 0,
                        zIndex: 4,
                        display: 'flex',
                        flexDirection: 'column',
                        alignItems: 'center',
                        justifyContent: 'center',
                        gap: 6,
                        background: 'color-mix(in srgb, var(--legado-surface-elevated) 84%, transparent)',
                      }}
                    >
                      <M3Spinner size={22} />
                      <span className="m3-body-xs m3-strong">
                        {refreshItemStatus?.state === 'running' ? '刷新中' : '排队中'}
                      </span>
                    </div>
                  )}

                  {isCaching && (
                    <div style={{ position: 'absolute', bottom: 0, left: 0, right: 0, zIndex: 3, lineHeight: 0 }}>
                      <M3Progress value={cachePct} shape="flat" />
                    </div>
                  )}
                </div>

                {/* Rich Structured Metadata */}
                <div className="m3-stack" style={{ flex: 1, gap: 5 }}>
                  <span
                    className="m3-title-sm m3-truncate"
                    title={item.name}
                    style={{ cursor: 'pointer' }}
                    onClick={batchMode ? e => { e.stopPropagation(); toggleSelectKey(itemKey) } : openItem}
                  >
                    {item.name}
                  </span>

                  <span className="m3-body-xs m3-muted m3-truncate" title={`${item.author || '未知作者'} · ${srcLabel}`}>
                    {item.author || '未知作者'} · {srcLabel}
                  </span>

                  {item.latestChapterTitle && (
                    <span className="m3-body-xs m3-muted m3-truncate" title={item.latestChapterTitle}>
                      最新：{item.latestChapterTitle}
                    </span>
                  )}

                  {/* Reading Progress Bar + Numbers */}
                  <div className="m3-stack" style={{ gap: 3, marginTop: 'auto', paddingTop: 2 }}>
                    <div className="m3-between m3-gap-1">
                      <span className="m3-body-xs m3-muted" style={{ fontVariantNumeric: 'tabular-nums' }}>
                        {item.isReadFinished
                          ? '已读完'
                          : readingTotal > 0
                            ? `${readingChapter}/${readingTotal} 章 · ${readingPct}%`
                            : '未读'}
                      </span>
                      {timeLabel && <span className="m3-body-xs m3-muted">{timeLabel}</span>}
                    </div>
                    {readingTotal > 0 && <M3Progress value={item.isReadFinished ? 100 : readingPct} shape="flat" />}
                  </div>

                  {/* Status / Group / Error Chips */}
                  <div className="m3-row-wrap m3-gap-1">
                    {item.groupName && <M3Tag tone="neutral" variant="outlined" size="xs">{item.groupName}</M3Tag>}
                    {item.canUpdate === false && !isLocalBook(item) && <M3Tag tone="neutral" size="xs">停更</M3Tag>}
                    {item.updateError && <M3Tag tone="error" size="xs">更新失败</M3Tag>}
                  </div>

                  {(item.cacheState === 'failed' || item.cacheState === 'paused') && !batchMode && (
                    <M3Button
                      size="xs"
                      variant="tonal"
                      tone="danger"
                      fullWidth
                      icon={<Icon name="alert" size={13} />}
                      onClick={e => {
                        e.stopPropagation()
                        dispatchShelfModal({ type: 'openManage', item })
                      }}
                    >
                      {item.cacheError || '缓存中断'}
                    </M3Button>
                  )}

                  {item.updateError && !batchMode && canRefreshBook(item) && (
                    <M3Button
                      size="xs"
                      variant="tonal"
                      tone="danger"
                      fullWidth
                      icon={<Icon name="refresh" size={13} />}
                      disabled={refreshRunning || !refreshableBookKeys.has(itemKey)}
                      onClick={e => {
                        e.stopPropagation()
                        void refreshBooks([item], { onlyFinished: false, concurrency: 1 })
                      }}
                    >
                      重试目录
                    </M3Button>
                  )}
                </div>

                {/* Card Actions */}
                {!batchMode && (
                  <div className="m3-row legado-book-card-actions m3-gap-0-5">
                    <M3Button size="xs" variant="tonal" className="legado-book-card-read-btn" onClick={openItem}>
                      {item.isReading ? '继续阅读' : '阅读'}
                    </M3Button>
                    <M3IconButton size="sm" onClick={e => openDetailFromShelf(item, e.currentTarget)} title="书籍详情">
                      <Icon name="file" size={15} />
                    </M3IconButton>
                    <M3IconButton size="sm" onClick={e => openManageFromShelf(item, e.currentTarget)} title="书籍管理">
                      <Icon name="more" size={15} />
                    </M3IconButton>
                  </div>
                )}
                </div>
              </M3Card>
            )
          })}
        </div>
      )}

      {/* Floating Batch Toolbar */}
      {batchMode && (
        <M3FloatingToolbar className="legado-batch-affix" aria-label="批量操作栏">
          <M3Tag tone="primary" variant="filled">已选 {selectedKeys.size} 本</M3Tag>
          <M3Button
            size="xs"
            variant="text"
            onClick={() => {
              if (selectedKeys.size === visibleItems.length && visibleItems.length > 0) setSelectedKeys(new Set())
              else setSelectedKeys(new Set(visibleItems.map(i => `${i.sourceId}\u0000${i.bookUrl}`)))
            }}
          >
            {selectedKeys.size === visibleItems.length && visibleItems.length > 0 ? '取消全选' : '全选当前'}
          </M3Button>
          <M3Button
            size="xs"
            variant="outlined"
            tone="neutral"
            loading={refreshRunning}
            disabled={selectedKeys.size === 0 || refreshRunning}
            icon={<Icon name="refresh" size={13} />}
            onClick={() => void refreshBooks(visibleItems.filter(item => selectedKeys.has(`${item.sourceId}\u0000${item.bookUrl}`)))}
          >
            更新目录
          </M3Button>
          <M3Button size="xs" variant="outlined" tone="neutral" disabled={selectedKeys.size === 0} icon={<Icon name="bookmark" size={13} />} onClick={() => setBatchMoving(true)}>
            移动分组
          </M3Button>
          <M3Button size="xs" variant="outlined" tone="neutral" disabled={selectedKeys.size === 0} icon={<Icon name="check" size={13} />} onClick={() => void handleBatchMarkCompleted(true)}>
            标为已读
          </M3Button>
          <M3Button size="xs" variant="outlined" tone="neutral" disabled={selectedKeys.size === 0} icon={<Icon name="refresh" size={13} />} onClick={() => void handleBatchMarkCompleted(false)}>
            标为在读
          </M3Button>
          <M3Button size="xs" variant="outlined" tone="neutral" disabled={selectedKeys.size === 0} icon={<Icon name="sliders" size={13} />} onClick={() => void handleBatchReclean()}>
            重洗规则
          </M3Button>
          <M3Button size="xs" variant="tonal" tone="danger" disabled={selectedKeys.size === 0} icon={<Icon name="trash" size={13} />} onClick={() => void handleBatchDelete()}>
            移出书架
          </M3Button>
          <M3Button size="xs" variant="filled" className="m3-batch-toolbar-done" onClick={() => { setBatchMode(false); setSelectedKeys(new Set()) }}>
            完成
          </M3Button>
        </M3FloatingToolbar>
      )}

      {detailItem && (
        <ShelfBookDetailModal
          key={`${detailItem.sourceId}\u0000${detailItem.bookUrl}`}
          item={detailItem}
          source={sources.find(source => source.id === detailItem.sourceId)}
          onShelfChanged={() => void load()}
          onClose={() => setDetailItem(null)}
          onRead={() => {
            const target = detailItem
            setDetailItem(null)
            onOpenBook(target)
          }}
          onManage={() => {
            const target = detailItem
            setDetailItem(null)
            dispatchShelfModal({ type: 'openManage', item: target })
          }}
        />
      )}

      {managingItem && (() => {
        const managingItemKey = shelfItemKey(managingItem)
        return (
          <BookManageModal
            key={managingItemKey}
            item={managingItem}
            groups={groups}
            onClose={() => dispatchShelfModal({ type: 'closeManage', itemKey: managingItemKey })}
            onOpenDetail={() => {
              const target = managingItem
              dispatchShelfModal({ type: 'closeManage', itemKey: managingItemKey })
              setDetailItem(target)
            }}
            onExport={() => {
              const target = managingItem
              dispatchShelfModal({ type: 'closeManage', itemKey: managingItemKey })
              setExportingItem(target)
            }}
            onSwitchSource={() => {
              const target = managingItem
              dispatchShelfModal({ type: 'closeManage', itemKey: managingItemKey })
              setSwitchingItem(target)
            }}
            onCache={chapterConcurrency => cache(managingItem, chapterConcurrency)}
            onCancelCache={() => {
              void cancelCache(managingItem)
              dispatchShelfModal({ type: 'updateItem', item: { ...managingItem, cacheState: 'failed', cacheError: '已取消缓存' } })
            }}
            onSetCanUpdate={canUpdate => setCanUpdate(managingItem, canUpdate)}
            updateSettingBusy={updatingRefreshSettingKey === managingItemKey}
            onToggleCompleted={() => setCompleted(managingItem, !managingItem.completed)}
            onUpdateInfo={updated => {
              setItems(values => values.map(v => v.sourceId === updated.sourceId && v.bookUrl === updated.bookUrl ? updated : v))
              dispatchShelfModal({ type: 'updateItem', item: updated })
              void load()
            }}
            onClearCache={() => dispatchShelfModal({ type: 'openClearCacheScope' })}
            removeBusy={removingBookKeys.has(managingItemKey)}
            onRemove={() => remove(managingItem)}
          />
        )
      })()}

      {clearingCacheItem && (
        <ClearCacheScopeModal
          item={clearingCacheItem}
          theme={theme}
          busy={clearingCache}
          busyScope={clearingScope}
          onClose={() => dispatchShelfModal({ type: 'closeClearCacheScope' })}
          onPick={scope => void clearCache(clearingCacheItem, scope)}
        />
      )}

      {switchingItem && (
        <SourceSwitchModal
          bookName={switchingItem.name}
          author={switchingItem.author}
          currentSourceId={switchingItem.sourceId}
          currentBookUrl={switchingItem.bookUrl}
          currentChapterIndex={switchingItem.chapterIndex}
          knownAlternateSources={switchingItem.alternateSources}
          onSwitch={handleSwitchShelfSource}
          onClose={() => setSwitchingItem(null)}
        />
      )}

      {exportingItem && (
        <BookExportModal item={exportingItem} onClose={() => setExportingItem(null)} />
      )}

      {managingGroups && (
        <GroupManageModal
          groups={groups}
          onClose={() => setManagingGroups(false)}
          onGroupsChanged={load}
        />
      )}

      {batchMoving && (
        <BatchMoveGroupModal
          groups={groups}
          selectedCount={selectedKeys.size}
          onClose={() => setBatchMoving(false)}
          onSelectGroup={handleBatchMoveGroup}
        />
      )}
    </div>
  )
}
