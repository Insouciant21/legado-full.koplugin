import { useCallback, useEffect, useRef, useState } from 'react'
import { api, type RssArticleContentResponse } from '../../api'
import { Icon } from '../../icons'
import { toast } from '../../Toast'
import {
  M3Alert,
  M3Button,
  M3Dialog,
  M3IconButton,
  M3Select,
  M3Spinner,
  M3Tag,
  M3TextField,
} from '../../ui/m3'

type Props = {
  sourceId: string
  articleId?: string
  starId?: string
  titleHint?: string
  onClose: () => void
  onStarChanged?: () => void
  onMarkedRead?: (articleId: string) => void
  onPrevArticle?: () => void
  onNextArticle?: () => void
  hasPrev?: boolean
  hasNext?: boolean
}

const DEFAULT_STAR_GROUP = '默认分组'
const CUSTOM_GROUP_SENTINEL = '__custom__'

function safeExternalHttpUrl(url?: string | null): string | null {
  const trimmed = url?.trim() ?? ''
  if (!trimmed) return null
  return /^https?:\/\//i.test(trimmed) ? trimmed : null
}

export function RssReaderModal({
  sourceId,
  articleId,
  starId,
  titleHint,
  onClose,
  onStarChanged,
  onMarkedRead,
  onPrevArticle,
  onNextArticle,
  hasPrev = false,
  hasNext = false,
}: Props) {
  const isStarMode = Boolean(starId)
  const [loading, setLoading] = useState(true)
  const [busyStar, setBusyStar] = useState(false)
  const [error, setError] = useState('')
  const [content, setContent] = useState<RssArticleContentResponse | null>(null)
  const [starGroupChoice, setStarGroupChoice] = useState(DEFAULT_STAR_GROUP)
  const [customGroup, setCustomGroup] = useState('')
  const [groupOptions, setGroupOptions] = useState<string[]>([DEFAULT_STAR_GROUP])
  const reqSeqRef = useRef(0)
  const mountedRef = useRef(true)

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      reqSeqRef.current += 1
    }
  }, [])

  const loadStarGroups = useCallback(async () => {
    try {
      const groups = await api.rssStarGroups()
      if (!mountedRef.current) return
      const names = new Set<string>([DEFAULT_STAR_GROUP])
      for (const g of groups) {
        if (g.name.trim()) names.add(g.name.trim())
      }
      setGroupOptions(Array.from(names))
    } catch {
      // ignore group list failure
    }
  }, [])

  const loadContent = useCallback(async (forceRefresh = false) => {
    const seq = ++reqSeqRef.current
    setLoading(true)
    setBusyStar(false)
    setError('')
    setContent(null)
    try {
      const data = isStarMode && starId
        ? await api.rssStarContent(starId)
        : await api.rssArticleContent(sourceId, articleId ?? '', { refresh: forceRefresh, markRead: true })
      if (!mountedRef.current || seq !== reqSeqRef.current) return
      setContent(data)
      if (data.starGroup?.trim()) {
        setStarGroupChoice(data.starGroup.trim())
      }
      if (!isStarMode && articleId) {
        onMarkedRead?.(articleId)
      }
    } catch (err) {
      if (!mountedRef.current || seq !== reqSeqRef.current) return
      setError(err instanceof Error ? err.message : '加载订阅正文失败')
    } finally {
      if (mountedRef.current && seq === reqSeqRef.current) {
        setLoading(false)
      }
    }
  }, [articleId, isStarMode, onMarkedRead, sourceId, starId])

  useEffect(() => {
    void loadStarGroups()
    void loadContent(false)
  }, [loadContent, loadStarGroups])

  const resolvedGroup = starGroupChoice === CUSTOM_GROUP_SENTINEL
    ? (customGroup.trim() || DEFAULT_STAR_GROUP)
    : (starGroupChoice.trim() || DEFAULT_STAR_GROUP)

  const handleToggleStar = async () => {
    if (!content || loading) return
    const actionSeq = reqSeqRef.current
    const targetArticleId = articleId
    setBusyStar(true)
    try {
      if (content.isStarred && content.starId) {
        await api.deleteRssStar(content.starId)
        if (!mountedRef.current || actionSeq !== reqSeqRef.current) return
        setContent(prev => prev ? { ...prev, isStarred: false, starId: null } : prev)
        toast.success('已取消收藏')
        onStarChanged?.()
      } else if (!isStarMode && targetArticleId) {
        const created = await api.createRssStar({
          sourceId,
          articleId: targetArticleId,
          title: content.title,
          group: resolvedGroup,
        })
        if (!mountedRef.current || actionSeq !== reqSeqRef.current) return
        setContent(prev => prev ? {
          ...prev,
          isStarred: true,
          starId: created.id,
          starGroup: created.group,
        } : prev)
        toast.success(`已收藏到「${created.group}」`)
        void loadStarGroups()
        onStarChanged?.()
      }
    } catch (err) {
      if (!mountedRef.current || actionSeq !== reqSeqRef.current) return
      toast.error(err instanceof Error ? err.message : '收藏操作失败')
    } finally {
      if (mountedRef.current && actionSeq === reqSeqRef.current) {
        setBusyStar(false)
      }
    }
  }

  const handleUpdateStarGroup = async (nextChoice: string) => {
    setStarGroupChoice(nextChoice)
    if (nextChoice === CUSTOM_GROUP_SENTINEL) return
    if (content?.isStarred && content.starId && !loading) {
      const actionSeq = reqSeqRef.current
      try {
        const updated = await api.updateRssStar(content.starId, { group: nextChoice })
        if (!mountedRef.current || actionSeq !== reqSeqRef.current) return
        setContent(prev => prev ? { ...prev, starGroup: updated.group } : prev)
        toast.success(`已移动到「${updated.group}」`)
        onStarChanged?.()
      } catch (err) {
        if (!mountedRef.current || actionSeq !== reqSeqRef.current) return
        toast.error(err instanceof Error ? err.message : '移动分组失败')
      }
    }
  }

  const handleApplyCustomGroup = async () => {
    if (loading) return
    const trimmed = customGroup.trim()
    if (!trimmed) return
    if (!groupOptions.includes(trimmed)) {
      setGroupOptions(prev => [...prev, trimmed])
    }
    setStarGroupChoice(trimmed)
    setCustomGroup('')
    if (content?.isStarred && content.starId) {
      await handleUpdateStarGroup(trimmed)
    }
  }

  const safeLink = safeExternalHttpUrl(content?.link)
  const mediaSrc = content?.mediaProxyUrl || safeExternalHttpUrl(content?.mediaUrl) || ''

  return (
    <M3Dialog
      open
      onClose={onClose}
      size="lg"
      zIndex={2700}
      headline={
        <div className="m3-between" style={{ gap: 8, alignItems: 'flex-start' }}>
          <div className="m3-stack" style={{ gap: 4, flex: 1, minWidth: 0 }}>
            <div className="m3-title-md" style={{ wordBreak: 'break-word' }}>
              {content?.title || titleHint || '订阅正文'}
            </div>
            {(content?.origin || content?.pubDate || content?.sort) && (
              <div className="m3-row-wrap m3-body-xs m3-muted" style={{ gap: 8 }}>
                {content.sort && <M3Tag tone="neutral">{content.sort}</M3Tag>}
                {content.pubDate && <span>{content.pubDate}</span>}
                {content.origin && <span className="m3-mono m3-truncate" style={{ maxWidth: 260 }}>{content.origin}</span>}
              </div>
            )}
          </div>
          <div className="m3-row" style={{ gap: 4, flexShrink: 0 }}>
            {!isStarMode && (
              <M3IconButton
                size="sm"
                title="重新抓取正文"
                aria-label="重新抓取正文"
                disabled={loading}
                onClick={() => void loadContent(true)}
              >
                <Icon name="refresh" size={17} />
              </M3IconButton>
            )}
            <M3IconButton size="sm" aria-label="关闭" onClick={onClose}>
              <Icon name="close" size={18} />
            </M3IconButton>
          </div>
        </div>
      }
      actions={
        <div className="m3-between" style={{ width: '100%', flexWrap: 'wrap', gap: 8 }}>
          <div className="m3-row" style={{ gap: 6 }}>
            {!isStarMode && (
              <>
                <M3Button size="xs" variant="outlined" tone="neutral" disabled={!hasPrev} onClick={onPrevArticle}>
                  <Icon name="arrowLeft" size={14} /> 上一篇
                </M3Button>
                <M3Button size="xs" variant="outlined" tone="neutral" disabled={!hasNext} onClick={onNextArticle}>
                  下一篇 <Icon name="arrowRight" size={14} />
                </M3Button>
              </>
            )}
          </div>
          <div className="m3-row" style={{ gap: 8, flexWrap: 'wrap' }}>
            {safeLink && (
              <M3Button
                size="xs"
                variant="outlined"
                tone="neutral"
                icon={<Icon name="externalLink" size={14} />}
                onClick={() => window.open(safeLink, '_blank', 'noopener,noreferrer')}
              >
                打开原文
              </M3Button>
            )}
            <M3Button variant="filled" tone="neutral" onClick={onClose}>
              关闭
            </M3Button>
          </div>
        </div>
      }
    >
      <div className="m3-stack" style={{ gap: 12 }}>
        {content && (
          <div className="m3-between" style={{ flexWrap: 'wrap', gap: 8, padding: '8px 10px', borderRadius: 12, background: 'rgb(var(--mdui-color-surface-container-low))' }}>
            <div className="m3-row" style={{ gap: 8, flexWrap: 'wrap' }}>
              <M3Select
                value={groupOptions.includes(starGroupChoice) || starGroupChoice === CUSTOM_GROUP_SENTINEL ? starGroupChoice : DEFAULT_STAR_GROUP}
                onChange={v => void handleUpdateStarGroup(v)}
                options={[
                  ...groupOptions.map(name => ({ value: name, label: `分组：${name}` })),
                  { value: CUSTOM_GROUP_SENTINEL, label: '+ 新建分组…' },
                ]}
                aria-label="收藏分组"
                style={{ minWidth: 170 }}
              />
              {starGroupChoice === CUSTOM_GROUP_SENTINEL && (
                <div className="m3-row" style={{ gap: 6 }}>
                  <M3TextField
                    value={customGroup}
                    placeholder="输入分组名"
                    onChange={setCustomGroup}
                    style={{ width: 140 }}
                  />
                  <M3Button size="xs" variant="tonal" onClick={() => void handleApplyCustomGroup()}>
                    确定
                  </M3Button>
                </div>
              )}
            </div>
            <M3Button
              size="xs"
              variant={content.isStarred ? 'tonal' : 'outlined'}
              tone={content.isStarred ? 'primary' : 'neutral'}
              loading={busyStar}
              disabled={loading}
              icon={<Icon name="star" size={14} />}
              onClick={() => void handleToggleStar()}
            >
              {content.isStarred ? '已收藏（取消）' : '加入收藏'}
            </M3Button>
          </div>
        )}

        {loading ? (
          <div className="m3-empty-state" style={{ minHeight: 260 }}>
            <div className="m3-row" style={{ gap: 10 }}>
              <M3Spinner size={20} />
              <span className="m3-body-sm m3-muted">正在解析文章内容…</span>
            </div>
          </div>
        ) : error ? (
          <M3Alert tone="error" icon={<Icon name="alert" size={18} />}>
            <div className="m3-stack" style={{ gap: 8 }}>
              <span>{error}</span>
              <div>
                <M3Button size="xs" variant="tonal" onClick={() => void loadContent(true)}>
                  重试
                </M3Button>
              </div>
            </div>
          </M3Alert>
        ) : content?.degradedReason && content.renderMode !== 'external_only' ? (
          <M3Alert tone="warning" icon={<Icon name="alert" size={16} />}>
            {content.degradedReason}
          </M3Alert>
        ) : null}

        {!loading && !error && content && (
          content.renderMode === 'media_image' ? (
            <div className="m3-rss-media-wrap">
              {mediaSrc ? (
                <img src={mediaSrc} alt={content.title} className="m3-rss-media-img" referrerPolicy="no-referrer" />
              ) : (
                <M3Alert tone="info">未找到可显示的图片资源，可点击上方“打开原文”查看。</M3Alert>
              )}
            </div>
          ) : content.renderMode === 'media_video' ? (
            <div className="m3-rss-media-wrap">
              {mediaSrc ? (
                <video controls preload="metadata" src={mediaSrc} className="m3-rss-media-video" />
              ) : (
                <M3Alert tone="info">未找到可播放的视频流，可点击上方“打开原文”查看。</M3Alert>
              )}
            </div>
          ) : content.renderMode === 'external_only' ? (
            <M3Alert tone="info" title="需在外部页面查看" icon={<Icon name="externalLink" size={18} />}>
              <div className="m3-stack" style={{ gap: 10 }}>
                <span className="m3-body-sm">
                  {content.degradedReason || '该订阅条目需要执行网页脚本或仅提供外部原文链接。'}
                </span>
                {safeLink && (
                  <div>
                    <M3Button
                      size="sm"
                      variant="filled"
                      icon={<Icon name="externalLink" size={15} />}
                      onClick={() => window.open(safeLink, '_blank', 'noopener,noreferrer')}
                    >
                      在浏览器中打开原文
                    </M3Button>
                  </div>
                )}
              </div>
            </M3Alert>
          ) : (
            <iframe
              className="m3-rss-reader-frame"
              title={content.title}
              sandbox="allow-popups"
              referrerPolicy="no-referrer"
              srcDoc={content.sanitizedHtml || ''}
            />
          )
        )}
      </div>
    </M3Dialog>
  )
}
