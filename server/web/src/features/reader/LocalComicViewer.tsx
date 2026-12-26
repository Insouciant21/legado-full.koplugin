import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { api, type LocalComicPage } from '../../api'
import { Icon } from '../../icons'
import type { OpenBook } from '../../openBook'
import { M3Alert, M3Button, M3IconButton, M3Spinner, M3Tag } from '../../ui/m3'

type Props = {
  openBook: OpenBook
  onClose: () => void
  onBookChange: (book: OpenBook, index: number) => void
}

export function LocalComicViewer({ openBook, onClose, onBookChange }: Props) {
  const [pages, setPages] = useState<LocalComicPage[]>([])
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const [viewMode, setViewMode] = useState<'single' | 'scroll'>('single')
  const [currentIndex, setCurrentIndex] = useState(0)

  const openBookRef = useRef(openBook)
  openBookRef.current = openBook
  const onBookChangeRef = useRef(onBookChange)
  onBookChangeRef.current = onBookChange
  const saveTimerRef = useRef<number | null>(null)
  const pendingSaveRef = useRef<{ idx: number; total: number } | null>(null)
  const pageRefs = useRef<Array<HTMLDivElement | null>>([])
  const scrollContainerRef = useRef<HTMLElement | null>(null)
  const currentIndexRef = useRef(0)
  currentIndexRef.current = currentIndex

  const extLabel = (openBook.localFileExt || 'cbz').toUpperCase()
  const downloadUrl = useMemo(
    () => api.localBookFileUrl(openBook.bookUrl, true, openBook.localFileSha256),
    [openBook.bookUrl, openBook.localFileSha256],
  )

  const flushProgress = useCallback(() => {
    if (saveTimerRef.current !== null) {
      window.clearTimeout(saveTimerRef.current)
      saveTimerRef.current = null
    }
    const pending = pendingSaveRef.current
    if (!pending || pending.total <= 0) return
    pendingSaveRef.current = null
    const book = openBookRef.current
    const ratio = pending.total > 1 ? Math.max(0, Math.min(1, pending.idx / (pending.total - 1))) : 0
    const chapterUrl = book.chapters[0]?.url || `${book.bookUrl}/chapter_1`
    const chapterTitle = book.chapters[0]?.title || book.details.name
    const targetBookUrl = book.bookUrl
    void api.saveProgress(
      book.details.sourceId,
      targetBookUrl,
      chapterUrl,
      0,
      ratio,
      chapterTitle,
      undefined,
      book.bookKind || 'local',
    ).then(saved => {
      if (openBookRef.current.bookUrl === targetBookUrl) {
        onBookChangeRef.current({ ...openBookRef.current, progress: saved }, 0)
      }
    }).catch(() => undefined)
  }, [])

  const scheduleProgressSave = useCallback((idx: number, total: number) => {
    if (total <= 0) return
    pendingSaveRef.current = { idx, total }
    if (saveTimerRef.current !== null) window.clearTimeout(saveTimerRef.current)
    saveTimerRef.current = window.setTimeout(() => {
      saveTimerRef.current = null
      flushProgress()
    }, 350)
  }, [flushProgress])

  // 目录仅在书籍标识或原文件版本变化时加载，绝不因保存进度回写而重新加载
  useEffect(() => {
    let cancelled = false
    setLoading(true)
    setError('')
    void api.localComicPages(openBook.bookUrl)
      .then(resp => {
        if (cancelled) return
        setPages(resp.pages)
        const total = resp.pages.length
        const ratio = openBookRef.current.progress?.scrollPosition ?? 0
        const startIdx = total > 1 ? Math.max(0, Math.min(total - 1, Math.round(ratio * (total - 1)))) : 0
        setCurrentIndex(startIdx)
      })
      .catch(err => {
        if (!cancelled) setError(err instanceof Error ? err.message : '加载本地漫画失败')
      })
      .finally(() => {
        if (!cancelled) setLoading(false)
      })
    return () => {
      cancelled = true
      flushProgress()
    }
  }, [openBook.bookUrl, openBook.localFileSha256, flushProgress])

  useEffect(() => {
    const handleHide = () => flushProgress()
    window.addEventListener('pagehide', handleHide)
    document.addEventListener('visibilitychange', handleHide)
    return () => {
      window.removeEventListener('pagehide', handleHide)
      document.removeEventListener('visibilitychange', handleHide)
    }
  }, [flushProgress])

  // 下拉模式：用 IntersectionObserver 持续跟踪当前可视页并保存进度，切入下拉模式时滚动到当前页
  useEffect(() => {
    if (viewMode !== 'scroll' || pages.length === 0) return
    const targetEl = pageRefs.current[currentIndexRef.current]
    if (targetEl) {
      targetEl.scrollIntoView({ behavior: 'auto', block: 'start' })
    }
    const root = scrollContainerRef.current
    if (!root || typeof IntersectionObserver === 'undefined') return
    const ratios = new Map<number, number>()
    const observer = new IntersectionObserver(
      entries => {
        for (const entry of entries) {
          const idx = Number((entry.target as HTMLElement).dataset.pageIndex)
          if (Number.isFinite(idx)) {
            if (entry.isIntersecting) ratios.set(idx, entry.intersectionRatio)
            else ratios.delete(idx)
          }
        }
        let bestIdx = -1
        let bestRatio = -1
        for (const [idx, r] of ratios.entries()) {
          if (r > bestRatio || (r === bestRatio && idx > bestIdx)) {
            bestRatio = r
            bestIdx = idx
          }
        }
        if (bestIdx >= 0 && bestIdx !== currentIndexRef.current) {
          setCurrentIndex(bestIdx)
          scheduleProgressSave(bestIdx, pages.length)
        }
      },
      { root, threshold: [0.1, 0.35, 0.65] },
    )
    for (let i = 0; i < pages.length; i++) {
      const el = pageRefs.current[i]
      if (el) observer.observe(el)
    }
    return () => observer.disconnect()
  }, [viewMode, pages.length, scheduleProgressSave])

  const goToIndex = useCallback((nextIdx: number) => {
    if (pages.length === 0) return
    const clamped = Math.max(0, Math.min(pages.length - 1, nextIdx))
    setCurrentIndex(clamped)
    scheduleProgressSave(clamped, pages.length)
    if (viewMode === 'scroll') {
      pageRefs.current[clamped]?.scrollIntoView({ behavior: 'smooth', block: 'start' })
    }
  }, [pages.length, scheduleProgressSave, viewMode])

  useEffect(() => {
    if (viewMode !== 'single') return
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'ArrowRight' || e.key === 'PageDown' || e.key === ' ') {
        e.preventDefault()
        goToIndex(currentIndex + 1)
      } else if (e.key === 'ArrowLeft' || e.key === 'PageUp') {
        e.preventDefault()
        goToIndex(currentIndex - 1)
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [currentIndex, goToIndex, viewMode])

  const handleClose = () => {
    flushProgress()
    onClose()
  }

  const currentPage = pages[currentIndex]

  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: '100dvh', background: '#111318', color: '#f1f5f9' }}>
      <header
        className="m3-between m3-wrap"
        style={{
          padding: '8px 14px',
          gap: 10,
          borderBottom: '1px solid rgba(255,255,255,0.12)',
          background: '#181c24',
          flexShrink: 0,
        }}
      >
        <div className="m3-row m3-gap-2" style={{ minWidth: 0, flex: 1 }}>
          <M3IconButton size="sm" onClick={handleClose} aria-label="返回书架">
            <Icon name="arrowLeft" size={18} />
          </M3IconButton>
          <span className="m3-title-sm m3-truncate" style={{ color: '#f8fafc' }}>{openBook.details.name}</span>
          <M3Tag tone="primary">{extLabel}</M3Tag>
        </div>

        <div className="m3-row m3-gap-2" style={{ flexShrink: 0 }}>
          <M3Button
            size="xs"
            variant="outlined"
            tone="neutral"
            onClick={() => setViewMode(m => (m === 'single' ? 'scroll' : 'single'))}
          >
            {viewMode === 'single' ? '切换下拉模式' : '切换翻页模式'}
          </M3Button>
          <M3Button
            size="xs"
            variant="tonal"
            icon={<Icon name="download" size={14} />}
            onClick={() => {
              const a = document.createElement('a')
              a.href = downloadUrl
              a.download = `${openBook.details.name}.${openBook.localFileExt || 'cbz'}`
              a.click()
            }}
          >
            下载原文件
          </M3Button>
        </div>
      </header>

      <main
        ref={scrollContainerRef}
        style={{ flex: 1, minHeight: 0, overflowY: 'auto', display: 'flex', flexDirection: 'column', alignItems: 'center' }}
      >
        {loading ? (
          <div className="m3-row m3-gap-2" style={{ margin: 'auto' }}>
            <M3Spinner size={22} />
            <span>正在加载漫画页面…</span>
          </div>
        ) : error ? (
          <div style={{ margin: 'auto', maxWidth: 420, padding: 16 }}>
            <M3Alert tone="error">{error}</M3Alert>
          </div>
        ) : pages.length === 0 ? (
          <div style={{ margin: 'auto', opacity: 0.7 }}>未在漫画归档中找到图片</div>
        ) : viewMode === 'single' ? (
          <div
            style={{
              width: '100%',
              flex: 1,
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'center',
              padding: 12,
              cursor: 'pointer',
              userSelect: 'none',
            }}
            onClick={e => {
              const rect = e.currentTarget.getBoundingClientRect()
              if (e.clientX - rect.left < rect.width * 0.35) goToIndex(currentIndex - 1)
              else goToIndex(currentIndex + 1)
            }}
          >
            {currentPage && (
              <img
                src={currentPage.url}
                alt={currentPage.name}
                style={{
                  maxWidth: '100%',
                  maxHeight: 'calc(100dvh - 120px)',
                  objectFit: 'contain',
                  display: 'block',
                }}
              />
            )}
          </div>
        ) : (
          <div style={{ width: '100%', maxWidth: 920, padding: '8px 0' }}>
            {pages.map((p, idx) => (
              <div
                key={p.index}
                data-page-index={idx}
                ref={el => { pageRefs.current[idx] = el }}
                onClick={() => {
                  setCurrentIndex(idx)
                  scheduleProgressSave(idx, pages.length)
                }}
                style={{ marginBottom: 4, textAlign: 'center' }}
              >
                <img
                  src={p.url}
                  alt={p.name}
                  loading="lazy"
                  style={{ width: '100%', height: 'auto', display: 'block', margin: '0 auto' }}
                />
              </div>
            ))}
          </div>
        )}
      </main>

      {pages.length > 0 && (
        <footer
          className="m3-between"
          style={{
            padding: '8px 14px',
            gap: 12,
            borderTop: '1px solid rgba(255,255,255,0.12)',
            background: '#181c24',
            flexShrink: 0,
          }}
        >
          <M3Button size="xs" variant="outlined" tone="neutral" disabled={currentIndex <= 0} onClick={() => goToIndex(currentIndex - 1)}>
            上一页
          </M3Button>
          <div className="m3-row m3-gap-2" style={{ flex: 1, maxWidth: 420 }}>
            <input
              type="range"
              min={0}
              max={Math.max(0, pages.length - 1)}
              value={currentIndex}
              onChange={e => goToIndex(Number(e.target.value))}
              style={{ flex: 1 }}
            />
            <span className="m3-body-xs" style={{ minWidth: 72, textAlign: 'right' }}>
              {currentIndex + 1} / {pages.length}
            </span>
          </div>
          <M3Button size="xs" variant="outlined" tone="neutral" disabled={currentIndex >= pages.length - 1} onClick={() => goToIndex(currentIndex + 1)}>
            下一页
          </M3Button>
        </footer>
      )}
    </div>
  )
}
