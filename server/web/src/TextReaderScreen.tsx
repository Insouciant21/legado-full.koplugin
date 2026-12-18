import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { api, BookRequestContext, SourceLoginBookRefresh, SourceLoginContext, SourceSummary } from './api'
import { APP_THEMES } from './AppHeader'
import { Icon } from './icons'
import { isLocalBook } from './localBook'
import { applySourceLoginBookRefresh, sourceLoginContext, type OpenBook } from './openBook'
import type { ReaderTheme } from './readerSettings'
import { sanitizeImageUrl } from './sourceImport'
import { SourceLoginModal } from './SourceLoginModal'
import { toast } from './Toast'
import {
  M3Alert,
  M3Button,
  M3Drawer,
  M3DropdownMenu,
  M3IconButton,
  M3Progress,
  M3Spinner,
  M3Tag,
} from './ui/m3'

type Props = {
  openBook: OpenBook
  startIndex: number
  onClose: () => void
  onBookChange: (book: OpenBook, index: number) => void
  onThemeChange?: (theme: ReaderTheme) => void
  source?: SourceSummary
  theme: ReaderTheme
}

type ContentLine =
  | { type: 'text'; value: string }
  | { type: 'image'; src: string; alt: string }

const BLOCK_TAGS = 'address|article|aside|blockquote|dd|div|dl|dt|figcaption|figure|footer|h[1-6]|header|hr|li|main|nav|ol|p|pre|section|table|tbody|td|tfoot|th|thead|tr|ul'

function decodeHtmlText(value: string): string {
  const textarea = document.createElement('textarea')
  textarea.innerHTML = value
  return textarea.value
}

function imageAttribute(tag: string, name: string): string {
  const match = new RegExp(`\\b${name}\\s*=\\s*(?:"([^"]*)"|'([^']*)'|([^\\s>]+))`, 'i').exec(tag)
  return decodeHtmlText(match?.[1] ?? match?.[2] ?? match?.[3] ?? '')
}

function illustrationProxyUrl(
  upstreamUrl: string,
  sourceId: string,
  chapterUrl: string,
  bookUrl: string,
  chapterIndex: number,
): string {
  const params = new URLSearchParams({
    sourceId,
    chapterUrl,
    bookUrl,
    chapterIndex: String(chapterIndex),
    url: upstreamUrl,
  })
  return `/api/books/images/illustration?${params.toString()}`
}

function contentLines(
  raw: string,
  sourceId: string,
  chapterUrl: string,
  bookUrl: string,
  chapterIndex: number,
): ContentLine[] {
  const result: ContentLine[] = []
  const addText = (value: string) => {
    const text = decodeHtmlText(value.replace(/<[^>]+>/g, '')).replace(/\u00a0/g, ' ').trim()
    if (text) result.push({ type: 'text', value: text })
  }
  const chapterBase = /^https?:\/\//i.test(chapterUrl)
    ? chapterUrl
    : (typeof location === 'undefined' ? '' : location.href)
  const normalized = raw
    .replace(/\r\n?/g, '\n')
    .replace(/<script\b[\s\S]*?<\/script>/gi, '')
    .replace(/<style\b[\s\S]*?<\/style>/gi, '')
    .replace(/<br\s*\/?>/gi, '\n')
    .replace(new RegExp(`</?(?:${BLOCK_TAGS})(?:\\s[^>]*)?>`, 'gi'), '\n')
  for (const line of normalized.split('\n')) {
    const trimmed = line.trim()
    if (!trimmed) continue
    let cursor = 0
    for (const match of trimmed.matchAll(/<img\b[^>]*>/gi)) {
      const start = match.index ?? 0
      addText(trimmed.slice(cursor, start))
      const tag = match[0]
      const source = imageAttribute(tag, 'src')
      const alt = imageAttribute(tag, 'alt') || '插图'
      let upstream: string | null = null
      try {
        upstream = sanitizeImageUrl(chapterBase ? new URL(source, chapterBase).href : source)
      } catch {
        upstream = null
      }
      if (upstream) {
        result.push({
          type: 'image',
          src: illustrationProxyUrl(upstream, sourceId, chapterUrl, bookUrl, chapterIndex),
          alt,
        })
      } else {
        addText(alt)
      }
      cursor = start + tag.length
    }
    addText(trimmed.slice(cursor))
  }
  return result
}

export function TextReaderScreen({ openBook, startIndex, onClose, onBookChange, onThemeChange, source, theme }: Props) {
  const { t } = useTranslation()
  const initial = Math.min(Math.max(startIndex, 0), Math.max(openBook.chapters.length - 1, 0))
  const [index, setIndex] = useState(initial)
  const [content, setContent] = useState('')
  const [title, setTitle] = useState(openBook.chapters[initial]?.title || openBook.details.name)
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const [tocOpen, setTocOpen] = useState(false)
  const [loginOpen, setLoginOpen] = useState(false)
  const scrollRef = useRef<HTMLElement>(null)
  const refreshedChapter = useRef<{ url: string; content: NonNullable<SourceLoginBookRefresh['content']> } | null>(null)
  const scrollSaveTimer = useRef<number | null>(null)
  const restorePosition = useRef<number | null>(
    openBook.progress?.chapterIndex === initial
      ? Math.min(Math.max(openBook.progress.scrollPosition, 0), 1)
      : 0,
  )
  const chapter = openBook.chapters[index]
  const canLogin = !isLocalBook({ sourceId: openBook.details.sourceId, bookUrl: openBook.bookUrl }) && source?.hasLogin !== false
  const context = useMemo<BookRequestContext>(() => ({
    name: openBook.details.name,
    author: openBook.details.author,
    tocUrl: openBook.details.tocUrl,
    bookKind: openBook.bookKind || openBook.details.bookKind,
    variables: openBook.details.variables,
  }), [openBook])

  useEffect(() => {
    if (!chapter) return
    if (chapter.isVolume) {
      setContent('')
      setTitle(chapter.title)
      setError('')
      setLoading(false)
      return
    }
    const kind = openBook.bookKind || openBook.details.bookKind
    if (kind === 'comic' || kind === 'audio') {
      setContent('')
      setTitle(chapter.title)
      setError('当前前端只支持文字书正文；漫画与有声内容保留在后端 API。')
      setLoading(false)
      return
    }
    const fresh = refreshedChapter.current
    refreshedChapter.current = null
    if (fresh?.url === chapter.url) {
      setContent(fresh.content.content)
      setTitle(fresh.content.title || chapter.title)
      setError('')
      setLoading(false)
      return
    }
    const controller = new AbortController()
    setLoading(true)
    setError('')
    setContent('')
    setTitle(chapter.title)
    scrollRef.current?.scrollTo({ top: 0 })
    void api.content(openBook.details.sourceId, chapter.url, openBook.bookUrl, controller.signal, context)
      .then(result => {
        if (controller.signal.aborted) return
        setContent(result.content)
        if (result.title) setTitle(result.title)
      })
      .catch(err => {
        if (!controller.signal.aborted) setError(err instanceof Error ? err.message : '正文加载失败')
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false)
      })
    return () => controller.abort()
  }, [chapter, context, openBook.bookUrl, openBook.bookKind, openBook.details.sourceId])

  const scrollPosition = () => {
    const element = scrollRef.current
    const maxScroll = element ? Math.max(0, element.scrollHeight - element.clientHeight) : 0
    return maxScroll > 0 ? Math.min(1, Math.max(0, (element?.scrollTop ?? 0) / maxScroll)) : 0
  }

  const persistPosition = (targetIndex = index, targetChapter = chapter, targetTitle = title) => {
    if (!targetChapter || targetChapter.isVolume) return
    void api.saveProgress(
      openBook.details.sourceId,
      openBook.bookUrl,
      targetChapter.url,
      targetIndex,
      scrollPosition(),
      targetTitle || targetChapter.title,
      undefined,
      openBook.bookKind || openBook.details.bookKind,
    )
  }

  useLayoutEffect(() => {
    if (loading || !content || !scrollRef.current) return
    const element = scrollRef.current
    const ratio = restorePosition.current ?? 0
    restorePosition.current = null
    element.scrollTo({ top: Math.max(0, element.scrollHeight - element.clientHeight) * ratio })
  }, [content, index, loading])

  useEffect(() => () => {
    if (scrollSaveTimer.current !== null) window.clearTimeout(scrollSaveTimer.current)
  }, [])

  const closeReader = () => {
    persistPosition()
    onClose()
  }

  useEffect(() => {
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key !== 'Escape' || loginOpen || tocOpen || event.defaultPrevented) return
      if (event.target instanceof Element && event.target.closest('mdui-dialog, [role="dialog"]')) return
      closeReader()
    }
    window.addEventListener('keydown', handleKeyDown, true)
    return () => window.removeEventListener('keydown', handleKeyDown, true)
  }, [onClose, tocOpen, loginOpen, index, title, chapter])

  const applyLoginRefresh = (refresh: SourceLoginBookRefresh, request: SourceLoginContext) => {
    if (!refresh.content && !refresh.details && !refresh.chapters && !refresh.variables) return
    const book = applySourceLoginBookRefresh(openBook, refresh)
    const matchingIndex = book.chapters.findIndex(item => item.url === chapter?.url)
    const nextIndex = matchingIndex >= 0 ? matchingIndex : Math.min(index, Math.max(0, book.chapters.length - 1))
    const nextChapter = book.chapters[nextIndex]
    const position = matchingIndex >= 0 ? (restorePosition.current ?? scrollPosition()) : 0
    restorePosition.current = position
    if (nextChapter) {
      const fresh = request.chapter?.url === nextChapter.url ? refresh.content : undefined
      const retained = matchingIndex >= 0 && content ? { title, content } : undefined
      const chapterContent = fresh ?? retained
      if (chapterContent) refreshedChapter.current = { url: nextChapter.url, content: chapterContent }
    }
    if (scrollSaveTimer.current !== null) {
      window.clearTimeout(scrollSaveTimer.current)
      scrollSaveTimer.current = null
    }
    setIndex(nextIndex)
    onBookChange(nextChapter ? {
      ...book,
      progress: {
        ...book.progress,
        sourceId: book.details.sourceId,
        bookUrl: book.bookUrl,
        chapterUrl: nextChapter.url,
        chapterIndex: nextIndex,
        scrollPosition: position,
        updatedAt: Date.now(),
      },
    } : book, nextIndex)
  }

  const selectChapter = (next: number) => {
    if (next === index) { setTocOpen(false); return }
    persistPosition()
    restorePosition.current = openBook.progress?.chapterIndex === next
      ? Math.min(Math.max(openBook.progress.scrollPosition, 0), 1)
      : 0
    setContent('')
    setError('')
    setLoading(true)
    setIndex(next)
  }

  const move = (delta: number) => {
    let next = index + delta
    while (next >= 0 && next < openBook.chapters.length && openBook.chapters[next].isVolume) next += delta
    if (next >= 0 && next < openBook.chapters.length) selectChapter(next)
  }

  const handleScroll = () => {
    if (scrollSaveTimer.current !== null) return
    scrollSaveTimer.current = window.setTimeout(() => {
      scrollSaveTimer.current = null
      persistPosition()
    }, 700)
  }

  useEffect(() => {
    if (loading || !content || !chapter || chapter.isVolume) return
    persistPosition(index, chapter, title)
  }, [content, index, loading, title])

  const lines = contentLines(content, openBook.details.sourceId, chapter?.url || '', openBook.bookUrl, index)
  const progressPct = openBook.chapters.length > 0 ? Math.round(((index + 1) / openBook.chapters.length) * 100) : 0

  return (
    <main
      className={`legado-reader-shell theme-${theme}`}
      ref={scrollRef}
      onScroll={handleScroll}
      style={{ height: '100dvh', overflowY: 'auto' }}
    >
      <header className="legado-reader-header">
        <div className="m3-between" style={{ maxWidth: 960, margin: '0 auto' }}>
          <M3IconButton onClick={closeReader} title="返回" aria-label="返回">
            <Icon name="arrowLeft" size={19} />
          </M3IconButton>
          <div className="m3-stack" style={{ flex: 1, alignItems: 'center', gap: 1 }}>
            <span className="m3-title-sm m3-truncate" style={{ maxWidth: '100%' }}>{openBook.details.name}</span>
            <span className="m3-body-xs m3-muted m3-truncate" style={{ maxWidth: '100%' }}>{title}</span>
          </div>
          <div className="m3-row" style={{ gap: 2 }}>
            {onThemeChange && (
              <M3DropdownMenu
                trigger={
                  <M3IconButton title="主题" aria-label="切换主题">
                    <Icon name="sliders" size={18} />
                  </M3IconButton>
                }
                items={APP_THEMES.map(item => ({
                  key: item.id,
                  label: `${t(item.key, item.name)}${theme === item.id ? ' ✓' : ''}`,
                  icon: <Icon name={item.icon} size={16} />,
                  onClick: () => onThemeChange(item.id),
                }))}
              />
            )}
            {canLogin && (
              <M3IconButton onClick={() => setLoginOpen(true)} title="登录" aria-label="登录">
                <Icon name="key" size={18} />
              </M3IconButton>
            )}
            <M3IconButton onClick={() => setTocOpen(true)} title="目录" aria-label="目录">
              <Icon name="list" size={19} />
            </M3IconButton>
          </div>
        </div>
      </header>

      <M3Drawer open={tocOpen} onClose={() => setTocOpen(false)} placement="right">
        <div className="m3-stack" style={{ height: '100%', padding: 14, gap: 10 }}>
          <div className="m3-between" style={{ paddingBottom: 8, borderBottom: '1px solid var(--line)' }}>
            <div className="m3-row" style={{ gap: 8 }}>
              <span className="m3-title-md">章节目录</span>
              <M3Tag tone="primary" size="xs">{openBook.chapters.length} 章</M3Tag>
            </div>
            <M3IconButton size="sm" onClick={() => setTocOpen(false)} title="关闭">
              <Icon name="close" size={18} />
            </M3IconButton>
          </div>
          <div style={{ flex: 1, overflowY: 'auto' }}>
            <mdui-list>
              {openBook.chapters.map((item, itemIndex) => (
                <mdui-list-item
                  key={`${item.index}:${item.url}`}
                  rounded
                  active={itemIndex === index || undefined}
                  headline={item.title}
                  headline-line={1}
                  onClick={() => {
                    selectChapter(itemIndex)
                    setTocOpen(false)
                  }}
                >
                  {item.isVolume && (
                    <span slot="end-icon">
                      <M3Tag tone="neutral" variant="outlined" size="xs">卷</M3Tag>
                    </span>
                  )}
                </mdui-list-item>
              ))}
            </mdui-list>
          </div>
        </div>
      </M3Drawer>

      {loginOpen && (
        <SourceLoginModal
          sourceId={openBook.details.sourceId}
          sourceName={source?.name}
          context={sourceLoginContext(openBook, chapter)}
          onBookRefresh={applyLoginRefresh}
          onClose={() => setLoginOpen(false)}
          onToast={toast.show}
        />
      )}

      <article className="legado-reader-article">
        <h1>{title}</h1>
        {loading && (
          <div className="m3-row" style={{ justifyContent: 'center', padding: '32px 0' }}>
            <M3Spinner size={22} />
            <span className="m3-body-sm m3-muted">正在获取正文…</span>
          </div>
        )}
        {error && (
          <M3Alert tone="error" icon={<Icon name="alert" size={18} />}>
            {error}
          </M3Alert>
        )}
        {!loading && !error && chapter?.isVolume && (
          <div className="m3-body-sm m3-muted" style={{ textAlign: 'center', padding: '32px 0' }}>
            这是卷标题
          </div>
        )}
        {!loading && !error && lines.map((line, lineIndex) =>
          line.type === 'image'
            ? <img key={lineIndex} className="text-reader-image" src={line.src} alt={line.alt} referrerPolicy="no-referrer" loading="lazy" />
            : <p key={lineIndex}>{line.value}</p>,
        )}
      </article>

      <footer
        style={{
          backgroundColor: 'var(--surface)',
          borderTop: '1px solid var(--line)',
          paddingBottom: 'max(14px, var(--safe-bottom))',
        }}
      >
        <M3Progress value={progressPct} />
        <div className="m3-between" style={{ maxWidth: 740, margin: '0 auto', padding: '12px 16px 0' }}>
          <M3Button
            size="sm"
            variant="outlined"
            tone="neutral"
            icon={<Icon name="arrowLeft" size={15} />}
            onClick={() => move(-1)}
            disabled={index <= 0}
          >
            上一章
          </M3Button>
          <span className="m3-body-xs m3-muted" style={{ fontVariantNumeric: 'tabular-nums' }}>
            {index + 1} / {openBook.chapters.length} ({progressPct}%)
          </span>
          <M3Button
            size="sm"
            variant="filled"
            endIcon={<Icon name="arrowRight" size={15} />}
            onClick={() => move(1)}
            disabled={index >= openBook.chapters.length - 1}
          >
            下一章
          </M3Button>
        </div>
      </footer>
    </main>
  )
}
