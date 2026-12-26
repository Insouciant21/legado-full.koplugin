import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { api } from '../../api'
import { Icon } from '../../icons'
import type { OpenBook } from '../../openBook'
import { M3Button, M3IconButton, M3Tag } from '../../ui/m3'

type Props = {
  openBook: OpenBook
  onClose: () => void
  onBookChange: (book: OpenBook, index: number) => void
}

function resolveTotalPages(openBook: OpenBook): number {
  if (typeof openBook.localPageCount === 'number' && openBook.localPageCount > 0) {
    return openBook.localPageCount
  }
  const firstTitle = openBook.chapters[0]?.title || ''
  const match = /共\s*(\d+)\s*页/.exec(firstTitle)
  if (match) {
    const parsed = Number.parseInt(match[1], 10)
    if (Number.isFinite(parsed) && parsed > 0) return parsed
  }
  return Math.max(1, openBook.chapters.length)
}

export function LocalPdfViewer({ openBook, onClose, onBookChange }: Props) {
  const totalPages = useMemo(() => resolveTotalPages(openBook), [openBook])
  const initialPage = useMemo(() => {
    const ratio = openBook.progress?.scrollPosition ?? 0
    if (totalPages <= 1) return 1
    return Math.max(1, Math.min(totalPages, Math.round(ratio * (totalPages - 1)) + 1))
  }, [openBook.bookUrl, openBook.localFileSha256, totalPages])

  const [page, setPage] = useState(initialPage)
  const [pageInput, setPageInput] = useState(String(initialPage))
  const openBookRef = useRef(openBook)
  openBookRef.current = openBook
  const onBookChangeRef = useRef(onBookChange)
  onBookChangeRef.current = onBookChange
  const saveTimerRef = useRef<number | null>(null)
  const pendingPageRef = useRef<number | null>(null)

  const fileUrl = useMemo(
    () => api.localBookFileUrl(openBook.bookUrl, false, openBook.localFileSha256),
    [openBook.bookUrl, openBook.localFileSha256],
  )
  const downloadUrl = useMemo(
    () => api.localBookFileUrl(openBook.bookUrl, true, openBook.localFileSha256),
    [openBook.bookUrl, openBook.localFileSha256],
  )
  const iframeSrc = `${fileUrl}#page=${page}`

  const flushPage = useCallback(() => {
    if (saveTimerRef.current !== null) {
      window.clearTimeout(saveTimerRef.current)
      saveTimerRef.current = null
    }
    const pending = pendingPageRef.current
    if (pending === null) return
    pendingPageRef.current = null
    const book = openBookRef.current
    const ratio = totalPages > 1 ? (pending - 1) / (totalPages - 1) : 0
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
  }, [totalPages])

  const persistPage = (nextPage: number) => {
    const clamped = Math.max(1, Math.min(totalPages, nextPage))
    setPage(clamped)
    setPageInput(String(clamped))
    pendingPageRef.current = clamped
    if (saveTimerRef.current !== null) window.clearTimeout(saveTimerRef.current)
    saveTimerRef.current = window.setTimeout(() => {
      saveTimerRef.current = null
      flushPage()
    }, 300)
  }

  useEffect(() => {
    setPage(initialPage)
    setPageInput(String(initialPage))
  }, [initialPage])

  useEffect(() => {
    const handleHide = () => flushPage()
    window.addEventListener('pagehide', handleHide)
    document.addEventListener('visibilitychange', handleHide)
    return () => {
      window.removeEventListener('pagehide', handleHide)
      document.removeEventListener('visibilitychange', handleHide)
      flushPage()
    }
  }, [flushPage])

  const handleClose = () => {
    flushPage()
    onClose()
  }

  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: '100dvh', background: 'var(--mtrl-sys-color-surface)' }}>
      <header
        className="m3-between m3-wrap"
        style={{
          padding: '8px 14px',
          gap: 10,
          borderBottom: '1px solid var(--mtrl-sys-color-outline-variant)',
          background: 'var(--mtrl-sys-color-surface-container)',
          flexShrink: 0,
        }}
      >
        <div className="m3-row m3-gap-2" style={{ minWidth: 0, flex: 1 }}>
          <M3IconButton size="sm" onClick={handleClose} aria-label="返回书架">
            <Icon name="arrowLeft" size={18} />
          </M3IconButton>
          <span className="m3-title-sm m3-truncate">{openBook.details.name}</span>
          <M3Tag tone="primary">PDF</M3Tag>
          <span className="m3-body-xs m3-muted" style={{ whiteSpace: 'nowrap' }}>
            通过页码控件翻页同步进度
          </span>
        </div>

        <div className="m3-row m3-gap-2" style={{ flexShrink: 0 }}>
          <M3IconButton
            size="sm"
            disabled={page <= 1}
            onClick={() => persistPage(page - 1)}
            aria-label="上一页"
          >
            <Icon name="arrowLeft" size={16} />
          </M3IconButton>
          <form
            onSubmit={e => {
              e.preventDefault()
              const parsed = Number.parseInt(pageInput, 10)
              if (Number.isFinite(parsed)) persistPage(parsed)
            }}
            className="m3-row m3-gap-1"
          >
            <input
              type="number"
              min={1}
              max={totalPages}
              value={pageInput}
              onChange={e => setPageInput(e.target.value)}
              onBlur={() => {
                const parsed = Number.parseInt(pageInput, 10)
                if (Number.isFinite(parsed)) persistPage(parsed)
                else setPageInput(String(page))
              }}
              style={{
                width: 60,
                padding: '4px 6px',
                borderRadius: 6,
                border: '1px solid var(--mtrl-sys-color-outline)',
                background: 'var(--mtrl-sys-color-surface)',
                color: 'var(--mtrl-sys-color-on-surface)',
                textAlign: 'center',
                fontSize: 13,
              }}
            />
            <span className="m3-body-xs m3-muted">/ {totalPages} 页</span>
          </form>
          <M3IconButton
            size="sm"
            disabled={page >= totalPages}
            onClick={() => persistPage(page + 1)}
            aria-label="下一页"
          >
            <Icon name="arrowRight" size={16} />
          </M3IconButton>
          <M3Button
            size="xs"
            variant="outlined"
            tone="neutral"
            icon={<Icon name="externalLink" size={14} />}
            onClick={() => window.open(iframeSrc, '_blank', 'noopener,noreferrer')}
          >
            新窗口
          </M3Button>
          <M3Button
            size="xs"
            variant="tonal"
            icon={<Icon name="download" size={14} />}
            onClick={() => {
              const a = document.createElement('a')
              a.href = downloadUrl
              a.download = `${openBook.details.name}.pdf`
              a.click()
            }}
          >
            下载原文件
          </M3Button>
        </div>
      </header>

      <div style={{ flex: 1, minHeight: 0, position: 'relative' }}>
        <iframe
          key={iframeSrc}
          src={iframeSrc}
          title={openBook.details.name}
          style={{ width: '100%', height: '100%', border: 'none', display: 'block', background: '#525659' }}
        />
      </div>
    </div>
  )
}
