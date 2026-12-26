import { FormEvent, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import {
  api,
  BookDetails,
  BookGroup,
  BookshelfItem,
  SearchResult,
  SearchStreamEvent,
  SourceSummary,
  streamSearch,
} from '../../api'
import { confirmDialog } from '../../ConfirmDialog'
import { BookCover } from '../../BookCover'
import { CacheConcurrencyDialog } from '../../CacheConcurrencyDialog'
import { Icon } from '../../icons'
import { parseBookVariables, readCustomVariable } from '../../lib/bookVariables'
import {
  canToggleDeliveryMode,
  defaultDeliveryMode,
  formatFileSize,
  isFixedLayoutExt,
  isLocalBook,
  type LocalDeliveryMode,
  normalizeLocalExt,
} from '../../localBook'
import { ReaderTheme } from '../../readerSettings'
import { cleanAuthor, cleanTitle } from '../../searchFilters'
import { ClearCacheScope } from '../../shelfClearCache'
import { sanitizeImageUrl } from '../../sourceImport'
import { SourceLoginModal } from '../../SourceLoginModal'
import { toast } from '../../Toast'
import {
  M3Alert,
  M3Button,
  M3Card,
  M3Dialog,
  M3Divider,
  M3IconButton,
  M3List,
  M3ListItem,
  M3Progress,
  M3SegmentedList,
  M3Select,
  M3Spinner,
  M3Tag,
  M3TextField,
} from '../../ui/m3'

export function BookInfoEditModal({
  item,
  groups,
  onSaved,
  onClose,
}: {
  item: BookshelfItem
  groups: BookGroup[]
  onSaved: (updated: BookshelfItem) => void
  onClose: () => void
}) {
  const { t } = useTranslation()
  const [name, setName] = useState(item.name)
  const [author, setAuthor] = useState(item.author || '')
  const [groupName, setGroupName] = useState<string | undefined>(item.groupName)
  const [coverUrl, setCoverUrl] = useState<string | null>(null)
  const [uploadedCoverKey, setUploadedCoverKey] = useState<string | null>(null)
  const [uploadingCover, setUploadingCover] = useState(false)
  const [alternateSources, setAlternateSources] = useState<SearchResult[]>(item.alternateSources || [])
  const [customVariable, setCustomVariable] = useState(() => readCustomVariable(item.variable))
  const localItem = isLocalBook(item)
  const localExt = normalizeLocalExt(item.localFileExt)
  const canSwitchDelivery = localItem && (localExt === null || canToggleDeliveryMode(localExt))
  const initialDeliveryMode: LocalDeliveryMode = item.localDeliveryMode === 'parsed_epub'
    ? 'parsed_epub'
    : item.localDeliveryMode === 'raw_file'
      ? 'raw_file'
      : localExt === null
        ? 'raw_file'
        : defaultDeliveryMode(localExt)
  const [localDeliveryMode, setLocalDeliveryMode] = useState<LocalDeliveryMode>(initialDeliveryMode)
  const [deliveryModeDirty, setDeliveryModeDirty] = useState(false)
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  const fileInputRef = useRef<HTMLInputElement | null>(null)

  const [searchOpen, setSearchOpen] = useState(false)
  const [searchKeyword, setSearchKeyword] = useState(item.name)
  const [searching, setSearching] = useState(false)
  const [searchResults, setSearchResults] = useState<SearchResult[]>([])
  const [searchProgress, setSearchProgress] = useState<SearchStreamEvent | null>(null)
  const [searchError, setSearchError] = useState('')
  const searchSocketRef = useRef<WebSocket | null>(null)

  const stopSearch = useCallback(() => {
    if (searchSocketRef.current) {
      searchSocketRef.current.close()
      searchSocketRef.current = null
    }
    setSearching(false)
  }, [])

  useEffect(() => {
    return () => {
      if (searchSocketRef.current) {
        searchSocketRef.current.close()
        searchSocketRef.current = null
      }
    }
  }, [])

  const handleStartSearch = useCallback((overrideKeyword?: string) => {
    const kw = (overrideKeyword ?? searchKeyword).trim()
    if (!kw) {
      setSearchError(t('library.inputKeyword', '请输入搜索关键词'))
      return
    }

    stopSearch()
    setSearching(true)
    setSearchError('')
    setSearchResults([])
    setSearchProgress(null)

    const socket = streamSearch(
      kw,
      undefined,
      event => {
        if (event.type === 'start' || event.type === 'progress' || event.type === 'done') {
          setSearchProgress(event)
        }
        if (event.type === 'results' && event.results.length > 0) {
          setSearchResults(prev => {
            const existingKeys = new Set(prev.map(r => `${r.sourceId}\u0000${r.bookUrl}`))
            const fresh = event.results.filter(r => !existingKeys.has(`${r.sourceId}\u0000${r.bookUrl}`))
            return fresh.length > 0 ? [...prev, ...fresh] : prev
          })
        }
        if (event.type === 'done') setSearching(false)
      },
      err => {
        setSearchError(err)
        setSearching(false)
      },
      () => setSearching(false),
    )
    searchSocketRef.current = socket
  }, [searchKeyword, stopSearch, t])

  const handleApplyCandidate = useCallback((candidate: SearchResult) => {
    if (candidate.author) setAuthor(candidate.author)
    if (candidate.coverUrl) {
      setUploadedCoverKey(null)
      setCoverUrl(candidate.coverUrl)
    }
    setAlternateSources(prev => {
      const existing = new Set(prev.map(s => `${s.sourceId}\u0000${s.bookUrl}`))
      const toAdd: SearchResult[] = []
      const candKey = `${candidate.sourceId}\u0000${candidate.bookUrl}`
      if (!existing.has(candKey)) {
        toAdd.push(candidate)
        existing.add(candKey)
      }
      for (const r of searchResults) {
        const k = `${r.sourceId}\u0000${r.bookUrl}`
        if (!existing.has(k)) {
          toAdd.push(r)
          existing.add(k)
        }
      }
      return [...toAdd, ...prev]
    })
    toast.success(t('shelf.appliedCandidateInfo', '已应用来自【{{source}}】的书籍信息', { source: candidate.sourceId }))
  }, [searchResults, t])

  const candidateCovers = useMemo(() => {
    const map = new Map<string, { sourceId: string; coverUrl: string }>()
    for (const alt of alternateSources) {
      const url = sanitizeImageUrl(alt.coverUrl)
      if (url && !map.has(url)) map.set(url, { sourceId: alt.sourceId, coverUrl: url })
    }
    return Array.from(map.values())
  }, [alternateSources])

  const previewSrc = useMemo(() => {
    if (uploadedCoverKey) return api.cover(uploadedCoverKey)
    if (coverUrl === '') return null
    if (coverUrl) return sanitizeImageUrl(coverUrl)
    if (item.coverKey) return api.cover(item.coverKey)
    return null
  }, [uploadedCoverKey, coverUrl, item.coverKey])

  const handleUploadCover = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0]
    if (!file) return
    const validExtensions = /\.(jpe?g|png|webp|gif|bmp)$/i
    if ((!file.type.startsWith('image/') && !validExtensions.test(file.name)) || file.size > 5 * 1024 * 1024) {
      toast.error(t('shelf.coverFileLimitHint', '支持 JPG、PNG、WebP、GIF、BMP 格式，最大 5MB'))
      if (fileInputRef.current) fileInputRef.current.value = ''
      return
    }
    setUploadingCover(true)
    try {
      const res = await api.uploadCover(file)
      setUploadedCoverKey(res.coverKey)
      setCoverUrl(null)
      toast.success(t('shelf.coverUploadSuccess', '封面上传成功'))
    } catch (err) {
      toast.error(err instanceof Error ? err.message : t('shelf.uploadCoverFailed', '上传封面失败'))
    } finally {
      setUploadingCover(false)
      if (fileInputRef.current) fileInputRef.current.value = ''
    }
  }

  const handleSave = async (e: FormEvent) => {
    e.preventDefault()
    const trimmedName = name.trim()
    if (!trimmedName) {
      setError(t('shelf.bookTitleEmptyError', '书名不能为空'))
      return
    }
    setSaving(true)
    setError('')
    try {
      const externalCover = coverUrl && !coverUrl.startsWith('/api/covers/') ? coverUrl : undefined
      const coverUrlField = uploadedCoverKey ? undefined : coverUrl === null ? undefined : coverUrl === '' ? '' : externalCover
      const coverKeyField = uploadedCoverKey || (coverUrl === '' ? '' : undefined)
      const updated = await api.updateBookshelfInfo({
        sourceId: item.sourceId,
        bookUrl: item.bookUrl,
        name: trimmedName,
        author: author.trim() || undefined,
        coverUrl: coverUrlField,
        coverKey: coverKeyField,
        groupName: groupName || undefined,
        alternateSources,
        customVariable,
        ...(canSwitchDelivery && deliveryModeDirty ? { localDeliveryMode } : null),
      })
      toast.success(t('shelf.bookInfoUpdated', '《{{name}}》信息已更新', { name: updated.name }))
      onSaved(updated)
      onClose()
    } catch (err) {
      setError(err instanceof Error ? err.message : t('shelf.bookInfoUpdateFailed', '更新书籍信息失败'))
    } finally {
      setSaving(false)
    }
  }

  return (
    <M3Dialog
      open
      onClose={onClose}
      size="lg"
      zIndex={2650}
      headline={
        <div className="m3-between">
          <span>{t('shelf.editBookInfo', '编辑书籍信息')}</span>
          <M3IconButton size="sm" onClick={onClose} aria-label={t('common.close', '关闭')}>
            <Icon name="close" size={18} />
          </M3IconButton>
        </div>
      }
      actions={
        <>
          <M3Button variant="outlined" tone="neutral" onClick={onClose} disabled={saving}>
            {t('common.cancel', '取消')}
          </M3Button>
          <M3Button variant="filled" loading={saving} onClick={e => void handleSave(e as unknown as FormEvent)}>
            {saving ? t('common.saving', '保存中…') : t('common.saveChanges', '保存修改')}
          </M3Button>
        </>
      }
    >
      <form onSubmit={handleSave} className="m3-stack m3-gap-4">
        {/* Online Search Completion */}
        <div className="m3-surface-box m3-stack m3-gap-2-5">
          <div className="m3-between m3-wrap">
            <M3Button
              size="xs"
              variant={searchOpen ? 'tonal' : 'outlined'}
              tone={searchOpen ? 'primary' : 'neutral'}
              icon={<Icon name="search" size={14} />}
              onClick={() => {
                const next = !searchOpen
                setSearchOpen(next)
                if (next && searchResults.length === 0 && !searching) handleStartSearch(searchKeyword || name)
              }}
            >
              {searchOpen ? t('shelf.collapseMetaSearch', '收起联网补全') : t('shelf.expandMetaSearch', '联网补全封面与作者')}
            </M3Button>
            {searchOpen && searching && (
              <div className="m3-row m3-gap-1-5">
                <M3Spinner size={14} />
                <span className="m3-body-xs m3-muted">{t('shelf.searchingSources', '检索中…')}</span>
              </div>
            )}
          </div>

          {searchOpen && (
            <div className="m3-stack m3-gap-2-5">
              <div className="m3-row">
                <M3TextField
                  style={{ flex: 1 }}
                  icon={<Icon name="search" size={15} />}
                  placeholder={t('shelf.metaSearchPlaceholder', '输入书名搜索书源')}
                  value={searchKeyword}
                  onChange={setSearchKeyword}
                  onKeyDown={e => {
                    if (e.key === 'Enter') {
                      e.preventDefault()
                      handleStartSearch()
                    }
                  }}
                />
                {searching ? (
                  <M3Button size="sm" variant="tonal" tone="danger" onClick={stopSearch}>
                    {t('common.pause', '停止')}
                  </M3Button>
                ) : (
                  <M3Button size="sm" variant="filled" icon={<Icon name="search" size={14} />} onClick={() => handleStartSearch()}>
                    {t('common.search', '搜索')}
                  </M3Button>
                )}
              </div>

              {searchProgress && (
                <div className="m3-stack m3-gap-1-5">
                  <div className="m3-between">
                    <span className="m3-body-xs m3-muted">
                      {searchProgress.completedSources}/{searchProgress.totalSources} 书源
                      {searchProgress.matchedSources > 0 ? ` · 命中 ${searchProgress.matchedSources}` : ''}
                    </span>
                    <M3Tag tone="primary" size="xs">{searchResults.length} 条</M3Tag>
                  </div>
                  <M3Progress
                    value={searchProgress.totalSources > 0 ? (searchProgress.completedSources / searchProgress.totalSources) * 100 : 0}
                  />
                </div>
              )}

              {searchError && <M3Alert tone="error">{searchError}</M3Alert>}

              {searchResults.length > 0 && (
                <div className="m3-stack" style={{ gap: 6, maxHeight: 220, overflowY: 'auto' }}>
                  {searchResults.map((cand, idx) => {
                    const candCover = sanitizeImageUrl(cand.coverUrl)
                    const isChosen = coverUrl === cand.coverUrl && author === cand.author
                    return (
                      <M3Card
                        key={`${cand.sourceId}_${cand.bookUrl}_${idx}`}
                        variant="outlined"
                        style={{
                          padding: 8,
                          borderColor: isChosen ? 'var(--mtrl-sys-color-primary)' : undefined,
                        }}
                      >
                        <div className="m3-row" style={{ alignItems: 'center', gap: 10 }}>
                          <div style={{ width: 38 }} className="legado-cover-frame">
                            <BookCover coverUrl={candCover ?? undefined} name={cand.name} />
                          </div>
                          <div className="m3-stack m3-flex-1 m3-gap-0-5">
                            <div className="m3-row m3-gap-1-5">
                              <span className="m3-body-xs m3-truncate m3-strong">{cand.name}</span>
                              <M3Tag tone="neutral" size="xs">{cand.sourceId}</M3Tag>
                            </div>
                            <span className="m3-body-xs m3-muted m3-truncate">
                              {cand.author || t('common.unknownAuthor', '未知作者')}
                            </span>
                          </div>
                          <M3Button
                            size="xs"
                            variant={isChosen ? 'filled' : 'tonal'}
                            icon={<Icon name={isChosen ? 'check' : 'plus'} size={12} />}
                            onClick={() => handleApplyCandidate(cand)}
                          >
                            {isChosen ? t('shelf.appliedCandidate', '已选用') : t('shelf.applyCandidate', '选用')}
                          </M3Button>
                        </div>
                      </M3Card>
                    )
                  })}
                </div>
              )}
            </div>
          )}
        </div>

        {/* Cover & Upload */}
        <div className="m3-row-wrap" style={{ alignItems: 'flex-start', gap: 16 }}>
          <div className="m3-stack" style={{ alignItems: 'center', width: 104, gap: 6 }}>
            <div style={{ width: 96 }} className="legado-cover-frame">
              {previewSrc && sanitizeImageUrl(previewSrc) ? (
                <img src={sanitizeImageUrl(previewSrc)!} alt={t('shelf.coverPreview', '封面预览')} referrerPolicy="no-referrer" />
              ) : (
                <div className="legado-cover-fallback">
                  <span>{name.trim().slice(0, 1) || '书'}</span>
                </div>
              )}
            </div>
            {(uploadedCoverKey || (coverUrl !== '' && (item.coverKey || coverUrl))) && (
              <M3Button
                size="xs"
                variant="text"
                tone="danger"
                onClick={() => {
                  setUploadedCoverKey(null)
                  setCoverUrl('')
                }}
              >
                {t('shelf.clearCover', '清除封面')}
              </M3Button>
            )}
            {(uploadedCoverKey !== null || coverUrl === '') && (
              <M3Button
                size="xs"
                variant="text"
                onClick={() => {
                  setUploadedCoverKey(null)
                  setCoverUrl(null)
                }}
              >
                {t('shelf.restoreCover', '恢复原封面')}
              </M3Button>
            )}
          </div>

          <div className="m3-stack" style={{ flex: 1, minWidth: 220, gap: 10 }}>
            <div>
              <input
                type="file"
                ref={fileInputRef}
                style={{ display: 'none' }}
                accept="image/jpeg,image/png,image/webp,image/gif,image/bmp,.jpg,.jpeg,.png,.webp,.gif,.bmp"
                onChange={handleUploadCover}
              />
              <M3Button
                size="sm"
                variant="outlined"
                tone="neutral"
                loading={uploadingCover}
                icon={<Icon name="upload" size={14} />}
                onClick={() => fileInputRef.current?.click()}
              >
                {uploadingCover ? t('shelf.uploadingCover', '上传中…') : t('shelf.uploadCover', '上传封面')}
              </M3Button>
            </div>

            <M3TextField
              label={t('shelf.coverUrl', '封面 URL')}
              icon={<Icon name="image" size={15} />}
              placeholder="https://example.com/cover.jpg"
              value={coverUrl === null ? '' : coverUrl}
              onChange={val => {
                setUploadedCoverKey(null)
                setCoverUrl(val)
              }}
            />

            {candidateCovers.length > 0 && (
              <div className="m3-stack m3-gap-1-5">
                <span className="m3-body-xs m3-muted m3-strong">
                  备选封面 ({candidateCovers.length})
                </span>
                <div className="m3-row-wrap">
                  {candidateCovers.map(c => {
                    const isSelected = !uploadedCoverKey && coverUrl === c.coverUrl
                    return (
                      <M3Card
                        key={c.coverUrl}
                        variant="outlined"
                        clickable
                        onClick={() => {
                          setUploadedCoverKey(null)
                          setCoverUrl(c.coverUrl)
                        }}
                        style={{
                          width: 64,
                          padding: 4,
                          borderColor: isSelected ? 'var(--mtrl-sys-color-primary)' : undefined,
                        }}
                      >
                        <div className="legado-cover-frame" style={{ width: '100%' }}>
                          <BookCover coverUrl={c.coverUrl} name={c.sourceId} />
                        </div>
                        <div className="m3-body-xs m3-muted m3-truncate" style={{ fontSize: 10, textAlign: 'center', marginTop: 2 }}>
                          {c.sourceId}
                        </div>
                      </M3Card>
                    )
                  })}
                </div>
              </div>
            )}
          </div>
        </div>

        <M3Divider />

        <div className="m3-grid-2">
          <M3TextField
            label={t('shelf.bookTitle', '书名')}
            required
            value={name}
            onChange={setName}
            placeholder={t('shelf.bookTitleRequired', '请输入书名')}
          />
          <M3TextField
            label={t('shelf.author', '作者')}
            value={author}
            onChange={setAuthor}
            placeholder={t('shelf.authorOptional', '作者（可选）')}
          />
          <M3Select
            label={t('shelf.group', '所属分组')}
            value={groupName || ''}
            onChange={val => setGroupName(val || undefined)}
            options={[
              { value: '', label: `(${t('search.scopeUngrouped', '未分组')})` },
              ...groups.map(g => ({ value: g.name, label: g.name })),
            ]}
          />
          <M3TextField
            label={t('shelf.bookVariable', '书籍变量')}
            value={customVariable}
            onChange={setCustomVariable}
            placeholder="custom（如音色编号）"
          />
        </div>

        {localItem && (
          <>
            <M3Divider />
            <div className="m3-stack" style={{ gap: 10 }}>
              <div className="m3-between m3-wrap" style={{ gap: 8 }}>
                <div className="m3-row m3-gap-2">
                  <span className="m3-label-md">本地源文件</span>
                  {localExt && <M3Tag tone="secondary">{localExt.toUpperCase()}</M3Tag>}
                  {item.localFileSize != null && (
                    <span className="m3-body-xs m3-muted">{formatFileSize(item.localFileSize)}</span>
                  )}
                </div>
                <M3Button
                  size="xs"
                  variant="outlined"
                  tone="neutral"
                  icon={<Icon name="download" size={14} />}
                  onClick={() => {
                    const a = document.createElement('a')
                    a.href = api.localBookFileUrl(item.bookUrl, true, item.localFileSha256)
                    a.download = `${item.name}${localExt ? `.${localExt}` : ''}`
                    a.click()
                  }}
                >
                  下载原文件
                </M3Button>
              </div>
              {canSwitchDelivery ? (
                <M3Select
                  label="Kindle 同步方式"
                  value={localDeliveryMode}
                  onChange={val => {
                    setLocalDeliveryMode(val as LocalDeliveryMode)
                    setDeliveryModeDirty(true)
                  }}
                  options={[
                    { value: 'raw_file', label: '原文件直传（默认，保留原排版与插图）' },
                    { value: 'parsed_epub', label: '重新打包为纯文本 EPUB（可选）' },
                  ]}
                />
              ) : (
                <div className="m3-body-xs m3-muted">
                  {isFixedLayoutExt(localExt)
                    ? 'Kindle 同步方式：原文件直传（固定版式/漫画保持原文件下发至 KOReader）'
                    : 'Kindle 同步方式：自动打包为精简 EPUB 下发至 KOReader'}
                </div>
              )}
            </div>
          </>
        )}

        {error && <M3Alert tone="error">{error}</M3Alert>}
      </form>
    </M3Dialog>
  )
}

function ManageActionItem({
  icon,
  title,
  description,
  danger,
  busy,
  disabled,
  onClick,
}: {
  icon: React.ComponentProps<typeof Icon>['name']
  title: string
  description?: string
  danger?: boolean
  busy?: boolean
  disabled?: boolean
  onClick: () => void
}) {
  return (
    <M3ListItem
      rounded
      clickable={!disabled && !busy}
      description={description}
      style={{
        ...(danger ? { color: 'var(--mtrl-sys-color-error)' } : null),
        ...(disabled || busy ? { opacity: 0.55, pointerEvents: 'none' as const } : null),
      }}
      onClick={() => { if (!disabled && !busy) onClick() }}
      icon={
        <span style={{ color: danger ? 'var(--mtrl-sys-color-error)' : 'var(--mtrl-sys-color-primary)', display: 'inline-flex' }}>
          <Icon name={icon} size={18} />
        </span>
      }
      endIcon={busy ? <M3Spinner size={16} /> : <Icon name="chevronRight" size={16} />}
    >
      {title}
    </M3ListItem>
  )
}

export function BookManageModal({
  item,
  groups,
  onClose,
  onOpenDetail,
  onExport,
  onSwitchSource,
  onCache,
  onCancelCache,
  onSetCanUpdate,
  updateSettingBusy,
  onToggleCompleted,
  onUpdateInfo,
  onClearCache,
  removeBusy,
  onRemove,
}: {
  item: BookshelfItem
  groups: BookGroup[]
  onClose: () => void
  onOpenDetail: () => void
  onExport: () => void
  onSwitchSource: () => void
  onCache: (chapterConcurrency?: number) => Promise<boolean>
  onCancelCache: () => void
  onSetCanUpdate: (canUpdate: boolean) => Promise<void>
  updateSettingBusy: boolean
  onToggleCompleted: () => void
  onUpdateInfo: (updated: BookshelfItem) => void
  onClearCache: () => void
  removeBusy?: boolean
  onRemove: () => Promise<boolean>
}) {
  const { t } = useTranslation()
  const [editingInfo, setEditingInfo] = useState(false)
  const [recleaning, setRecleaning] = useState(false)
  const [reparsing, setReparsing] = useState(false)
  const [cacheConcurrencyOpen, setCacheConcurrencyOpen] = useState(false)
  const [cacheStarting, setCacheStarting] = useState(false)
  const [ignoringEmptyChapter, setIgnoringEmptyChapter] = useState(false)
  const isQueued = item.cacheState === 'pending'
  const isCaching = item.cacheState === 'caching'
  const isReady = item.cacheState === 'ready'
  const isFailed = item.cacheState === 'failed'
  const hasEmptyContentFailure = isFailed && Boolean(item.cacheError?.includes('正文规则未提取到内容'))
  const percent = Math.min(100, Math.round((item.cachedChapters / Math.max(1, item.totalChapters || 1)) * 100))

  if (editingInfo) {
    return (
      <BookInfoEditModal
        item={item}
        groups={groups}
        onSaved={updated => {
          onUpdateInfo(updated)
          setEditingInfo(false)
        }}
        onClose={() => setEditingInfo(false)}
      />
    )
  }

  const statusText = item.isReadFinished
    ? t('shelf.statusRead', '已读')
    : item.isReading
      ? `读至第 ${(item.chapterIndex ?? 0) + 1} 章`
      : item.isUnread
        ? t('shelf.statusUnread', '未读')
        : item.completed
          ? t('shelf.completed', '已读完')
          : item.chapterIndex === undefined
            ? t('shelf.justAdded', '刚加入书架')
            : `读至第 ${item.chapterIndex + 1} 章`

  return (
    <>
      <M3Dialog
        open
        onClose={onClose}
        size="md"
        zIndex={2500}
        closeOnEsc={!editingInfo && !cacheConcurrencyOpen}
        closeOnOverlayClick={!editingInfo && !cacheConcurrencyOpen}
        headline={
          <div className="m3-between" style={{ alignItems: 'flex-start' }}>
            <div className="m3-row" style={{ alignItems: 'flex-start', gap: 12, flex: 1 }}>
              <div style={{ width: 52 }} className="legado-cover-frame">
                <BookCover coverKey={item.coverKey} coverUrl={item.coverUrl} name={item.name} />
              </div>
              <div className="m3-stack m3-flex-1 m3-gap-1">
                <span className="m3-title-md m3-truncate">{item.name}</span>
                <span className="m3-body-xs m3-muted m3-truncate">
                  {item.author || t('common.unknownAuthor', '未知作者')}
                </span>
                <M3Tag tone="primary" size="xs" style={{ alignSelf: 'flex-start' }}>{statusText}</M3Tag>
              </div>
            </div>
            <M3IconButton size="sm" onClick={onClose} aria-label={t('common.close', '关闭')}>
              <Icon name="close" size={18} />
            </M3IconButton>
          </div>
        }
      >
        <div className="m3-stack m3-gap-2-5">
          {item.updateError && (
            <M3Alert tone="error" icon={<Icon name="alert" size={16} />}>
              {t('shelf.lastRefreshFailed', '上次目录刷新失败，已保留原目录')}
            </M3Alert>
          )}

          <div className="m3-surface-box m3-between">
            <div className="m3-row m3-gap-2-5">
              <Icon name="bookmark" size={18} />
              <span className="m3-body-sm m3-medium">{t('shelf.group', '所属分组')}</span>
            </div>
            <M3Select
              aria-label={t('shelf.modifyGroup', '修改所属分组')}
              value={item.groupName || ''}
              style={{ width: 150 }}
              onChange={async val => {
                const newGroup = val || null
                try {
                  const updated = await api.updateBookGroup(item.sourceId, item.bookUrl, newGroup)
                  onUpdateInfo(updated)
                  toast.success(newGroup ? t('shelf.movedToGroup', '已移入「{{group}}」分组', { group: newGroup }) : t('shelf.movedToUngrouped', '已移入「未分组」'))
                } catch (err) {
                  toast.error(err instanceof Error ? err.message : t('shelf.updateGroupFailed', '更新分组失败'))
                }
              }}
              options={[
                { value: '', label: t('search.scopeUngrouped', '未分组') },
                ...groups.map(g => ({ value: g.name, label: g.name })),
              ]}
            />
          </div>

          {!isLocalBook(item) && (isCaching || isQueued) && (
            <div className="m3-surface-box m3-stack m3-gap-2">
              <div className="m3-between">
                <div className="m3-stack m3-gap-0-5">
                  <span className="m3-title-sm">
                    {isQueued ? t('shelf.cachePending', '缓存排队中') : t('shelf.cachingAll', '离线缓存中')}
                  </span>
                  <span className="m3-body-xs m3-muted">
                    {percent}% · {item.cachedChapters}/{item.totalChapters || '?'} 章
                  </span>
                </div>
                <M3Button size="xs" variant="tonal" tone="danger" onClick={onCancelCache}>
                  {t('shelf.cancelCacheLink', '取消')}
                </M3Button>
              </div>
              <M3Progress value={percent} />
            </div>
          )}

          <M3List>
            {!isLocalBook(item) && (
              <ManageActionItem
                icon={item.canUpdate === false ? 'refresh' : 'stop'}
                title={item.canUpdate === false ? t('shelf.resumeUpdates', '恢复目录更新') : t('shelf.pauseUpdates', '停止目录更新')}
                busy={updateSettingBusy}
                onClick={() => void onSetCanUpdate(!item.canUpdate)}
              />
            )}
            <ManageActionItem icon="file" title={t('shelf.viewDetails', '书籍详情')} onClick={() => { onClose(); onOpenDetail() }} />
            <ManageActionItem icon="edit" title={t('shelf.editBookInfo', '编辑信息')} onClick={() => setEditingInfo(true)} />
            <ManageActionItem icon="download" title="导出书籍" onClick={onExport} />
            {!isLocalBook(item) && (
              <ManageActionItem
                icon="sliders"
                title={t('source.switchSourceTitle', '切换书源')}
                description={item.alternateSources?.length ? `${item.alternateSources.length} 个备选源` : undefined}
                onClick={() => { onClose(); onSwitchSource() }}
              />
            )}
            {!isLocalBook(item) && !isCaching && !isQueued && (
              <ManageActionItem
                icon="cloudDownload"
                title={isReady ? t('shelf.recacheOrVerify', '重新缓存 / 校验') : isFailed ? t('shelf.retryCache', '重试缓存') : t('shelf.cacheAllTitle', '离线缓存')}
                description={isReady ? `已缓存 ${item.cachedChapters} 章` : isFailed ? (item.cacheError || '缓存中断') : undefined}
                onClick={() => {
                  if ((item.bookKind ?? 'novel') === 'novel') setCacheConcurrencyOpen(true)
                  else void onCache()
                }}
              />
            )}
            {!isLocalBook(item) && hasEmptyContentFailure && (
              <ManageActionItem
                icon="volume2"
                title={ignoringEmptyChapter ? t('shelf.ignoreEmptyChapterBusy', '处理中…') : t('shelf.ignoreEmptyChapter', '将失败空章标为空卷')}
                busy={ignoringEmptyChapter}
                onClick={async () => {
                  const confirmed = await confirmDialog({
                    title: t('shelf.ignoreEmptyChapter', '将失败空章标为空卷'),
                    message: t('shelf.ignoreEmptyChapterConfirm', '确认将该失败空章标记为空卷标题并重新校验全书？'),
                    confirmLabel: '确认标记',
                  })
                  if (!confirmed) return
                  setIgnoringEmptyChapter(true)
                  try {
                    const result = await api.ignoreFailedEmptyChapter(item.sourceId, item.bookUrl)
                    toast.success(t('shelf.ignoreEmptyChapterSuccess', '已将「{{title}}」标记为空卷，正在重新校验全书缓存', { title: result.title }))
                    onUpdateInfo({ ...item, cacheState: 'caching', cacheError: undefined })
                    onClose()
                  } catch (err) {
                    toast.error(err instanceof Error ? err.message : t('shelf.ignoreEmptyChapterFailed', '标记空卷失败'))
                  } finally {
                    setIgnoringEmptyChapter(false)
                  }
                }}
              />
            )}
            <ManageActionItem
              icon="sliders"
              title={recleaning ? t('shelf.recleaningDesc', '清洗中…') : t('shelf.recleanRules', '重洗净化规则')}
              busy={recleaning}
              onClick={async () => {
                setRecleaning(true)
                try {
                  const res = await api.recleanBookCache(item.sourceId, item.bookUrl)
                  if (res.recleanedChapters > 0) {
                    toast.success(t('shelf.recleanSuccess', '《{{name}}》重新清洗完成，共处理 {{count}} 章', { name: item.name, count: res.recleanedChapters }))
                  } else {
                    toast.info(t('shelf.recleanNoChapters', '《{{name}}》暂无已缓存章节', { name: item.name }))
                  }
                } catch (err) {
                  toast.error(err instanceof Error ? err.message : t('shelf.recleanFailed', '重新清洗失败'))
                } finally {
                  setRecleaning(false)
                }
              }}
            />
            {isLocalBook(item) && (
              <ManageActionItem
                icon="refresh"
                title={reparsing ? t('shelf.reparsingDesc', '解析中…') : t('shelf.reparseLocalRules', '重新解析本地文件')}
                busy={reparsing}
                onClick={async () => {
                  setReparsing(true)
                  try {
                    const res = await api.reparseLocalBooks({ sourceId: item.sourceId, bookUrl: item.bookUrl })
                    if (res.reparsed > 0) {
                      toast.success(t('shelf.reparseLocalSuccess', '《{{name}}》已重新解析，共 {{count}} 章', { name: item.name, count: res.chapters }))
                      onUpdateInfo(item)
                    } else {
                      toast.info(res.items[0]?.error ?? t('shelf.reparseLocalSkipped', '《{{name}}》无需重新解析', { name: item.name }))
                    }
                  } catch (err) {
                    toast.error(err instanceof Error ? err.message : t('shelf.reparseLocalFailed', '重新解析失败'))
                  } finally {
                    setReparsing(false)
                  }
                }}
              />
            )}
            <ManageActionItem
              icon="check"
              title={item.completed ? t('shelf.markAsReading', '标为在读') : t('shelf.markAsCompleted', '标为已读')}
              onClick={() => { onClose(); onToggleCompleted() }}
            />
            <M3Divider />
            {!isLocalBook(item) && (
              <ManageActionItem icon="trash" danger title={t('shelf.clearCache', '清除缓存')} onClick={onClearCache} />
            )}
            <ManageActionItem
              icon="close"
              danger
              busy={removeBusy}
              title={t('shelf.removeFromShelf', '移出书架')}
              onClick={async () => {
                const removed = await onRemove()
                if (removed) onClose()
              }}
            />
          </M3List>
        </div>
      </M3Dialog>

      {cacheConcurrencyOpen && (
        <CacheConcurrencyDialog
          bookName={item.name}
          busy={cacheStarting}
          onCancel={() => setCacheConcurrencyOpen(false)}
          onConfirm={chapterConcurrency => {
            setCacheStarting(true)
            void onCache(chapterConcurrency)
              .then(success => { if (success) setCacheConcurrencyOpen(false) })
              .finally(() => setCacheStarting(false))
          }}
        />
      )}
    </>
  )
}

export function ClearCacheScopeModal({
  item,
  busy,
  busyScope,
  onPick,
  onClose,
}: {
  item: BookshelfItem
  theme: ReaderTheme
  busy: boolean
  busyScope?: ClearCacheScope | null
  onPick: (scope: ClearCacheScope) => void
  onClose: () => void
}) {
  const { t } = useTranslation()
  return (
    <M3Dialog
      open
      onClose={busy ? () => undefined : onClose}
      size="sm"
      zIndex={2600}
      closeOnEsc={!busy}
      closeOnOverlayClick={!busy}
      headline={`${t('shelf.clearCacheTitle', '清除缓存')} · ${item.name}`}
      actions={
        <M3Button variant="text" tone="neutral" disabled={busy} onClick={onClose}>
          {t('common.cancel', '取消')}
        </M3Button>
      }
    >
      <M3SegmentedList
        danger
        tone="surface-container"
        disabled={busy}
        value={busyScope ?? ''}
        aria-label={t('shelf.clearCacheTitle', '清除缓存')}
        onActivate={value => {
          if (value === 'server' || value === 'browser' || value === 'both') {
            onPick(value)
          }
        }}
        items={[
          {
            value: 'server',
            headline: t('shelf.clearCacheServer', '清除服务器缓存'),
            leadingIcon: <Icon name="cloudDownload" size={18} />,
            trailingText: busyScope === 'server' ? t('common.processing', '处理中…') : undefined,
            trailingIcon: busyScope === 'server' ? undefined : <Icon name="chevronRight" size={16} />,
          },
          {
            value: 'browser',
            headline: t('shelf.clearCacheBrowser', '清除浏览器缓存'),
            leadingIcon: <Icon name="download" size={18} />,
            trailingText: busyScope === 'browser' ? t('common.processing', '处理中…') : undefined,
            trailingIcon: busyScope === 'browser' ? undefined : <Icon name="chevronRight" size={16} />,
          },
          {
            value: 'both',
            headline: t('shelf.clearCacheBoth', '全部清除'),
            leadingIcon: <Icon name="trash" size={18} />,
            trailingText: busyScope === 'both' ? t('common.processing', '处理中…') : undefined,
            trailingIcon: busyScope === 'both' ? undefined : <Icon name="chevronRight" size={16} />,
          },
        ]}
      />
    </M3Dialog>
  )
}

export function GroupManageModal({
  groups,
  onClose,
  onGroupsChanged,
}: {
  groups: BookGroup[]
  onClose: () => void
  onGroupsChanged: () => Promise<void>
}) {
  const { t } = useTranslation()
  const [newGroupName, setNewGroupName] = useState('')
  const [adding, setAdding] = useState(false)
  const [editingId, setEditingId] = useState<number | null>(null)
  const [editingName, setEditingName] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')

  const handleAddGroup = async (e: FormEvent) => {
    e.preventDefault()
    const trimmed = newGroupName.trim()
    if (!trimmed) return
    setAdding(true)
    setError('')
    try {
      await api.createBookGroup(trimmed)
      setNewGroupName('')
      await onGroupsChanged()
      toast.success(t('shelf.groupCreated', '分组「{{name}}」创建成功', { name: trimmed }))
    } catch (err) {
      setError(err instanceof Error ? err.message : t('shelf.createGroupFailed', '创建分组失败'))
    } finally {
      setAdding(false)
    }
  }

  const handleRename = async (group: BookGroup) => {
    const trimmed = editingName.trim()
    if (!trimmed || trimmed === group.name) {
      setEditingId(null)
      return
    }
    setBusy(true)
    setError('')
    try {
      await api.renameBookGroup(group.name, trimmed)
      setEditingId(null)
      await onGroupsChanged()
      toast.success(t('shelf.groupRenamed', '分组已重命名为「{{name}}」', { name: trimmed }))
    } catch (err) {
      setError(err instanceof Error ? err.message : t('shelf.renameGroupFailed', '重命名失败'))
    } finally {
      setBusy(false)
    }
  }

  const handleDelete = async (group: BookGroup) => {
    const confirmMsg = group.bookCount > 0
      ? t('shelf.deleteGroupConfirmWithCount', '确定删除分组「{{name}}」吗？组内 {{count}} 本书籍将自动归入“未分组”，书籍不会被删除。', { name: group.name, count: group.bookCount })
      : t('shelf.deleteGroupConfirm', '确定删除分组「{{name}}」吗？', { name: group.name })
    const confirmed = await confirmDialog({
      title: '删除分组',
      message: confirmMsg,
      confirmLabel: '删除',
      tone: 'danger',
    })
    if (!confirmed) return
    setBusy(true)
    setError('')
    try {
      await api.deleteBookGroup(group.name)
      await onGroupsChanged()
      toast.info(t('shelf.groupDeleted', '已删除分组「{{name}}」', { name: group.name }))
    } catch (err) {
      setError(err instanceof Error ? err.message : t('shelf.deleteGroupFailed', '删除失败'))
    } finally {
      setBusy(false)
    }
  }

  const handleMove = async (index: number, direction: 'up' | 'down') => {
    const targetIndex = direction === 'up' ? index - 1 : index + 1
    if (targetIndex < 0 || targetIndex >= groups.length) return
    const reordered = [...groups]
    const temp = reordered[index]
    reordered[index] = reordered[targetIndex]
    reordered[targetIndex] = temp
    setBusy(true)
    try {
      await api.reorderBookGroups(reordered.map(g => g.name))
      await onGroupsChanged()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : t('shelf.reorderGroupFailed', '调整排序失败'))
    } finally {
      setBusy(false)
    }
  }

  return (
    <M3Dialog
      open
      onClose={onClose}
      size="md"
      zIndex={2600}
      headline={t('shelf.groupManageTitle', '书架分组')}
      actions={
        <M3Button variant="filled" onClick={onClose}>
          {t('common.ok', '完成')}
        </M3Button>
      }
    >
      <div className="m3-stack">
        <form onSubmit={handleAddGroup} className="m3-row">
          <M3TextField
            style={{ flex: 1 }}
            value={newGroupName}
            onChange={setNewGroupName}
            placeholder={t('shelf.groupNamePlaceholder', '输入新分组名称')}
            disabled={adding || busy}
          />
          <M3Button type="submit" variant="filled" loading={adding} disabled={!newGroupName.trim() || busy}>
            {t('shelf.createGroup', '新建')}
          </M3Button>
        </form>

        {error && <M3Alert tone="error">{error}</M3Alert>}

        <div className="m3-stack" style={{ gap: 8, maxHeight: 320, overflowY: 'auto' }}>
          {groups.length === 0 ? (
            <div className="m3-body-sm m3-muted" style={{ textAlign: 'center', padding: '24px 0' }}>
              {t('shelf.groupEmptyTip', '暂无分组')}
            </div>
          ) : (
            groups.map((group, idx) => (
              <M3Card key={group.id} variant="outlined" style={{ padding: '8px 12px' }}>
                {editingId === group.id ? (
                  <div className="m3-row">
                    <M3TextField
                      style={{ flex: 1 }}
                      value={editingName}
                      onChange={setEditingName}
                      autoFocus
                      onKeyDown={e => {
                        if (e.key === 'Enter') void handleRename(group)
                        if (e.key === 'Escape') setEditingId(null)
                      }}
                    />
                    <M3IconButton size="sm" tone="primary" disabled={busy} onClick={() => void handleRename(group)} title={t('common.save', '保存')}>
                      <Icon name="check" size={16} />
                    </M3IconButton>
                    <M3IconButton size="sm" onClick={() => setEditingId(null)} title={t('common.cancel', '取消')}>
                      <Icon name="close" size={16} />
                    </M3IconButton>
                  </div>
                ) : (
                  <div className="m3-between">
                    <div className="m3-row">
                      <span className="m3-title-sm m3-truncate">{group.name}</span>
                      <M3Tag tone="neutral" size="xs">{group.bookCount} 本</M3Tag>
                    </div>
                    <div className="m3-row m3-gap-0-5">
                      <M3IconButton size="sm" disabled={idx === 0 || busy} onClick={() => void handleMove(idx, 'up')} title="上移">
                        <Icon name="arrowUp" size={15} />
                      </M3IconButton>
                      <M3IconButton size="sm" disabled={idx === groups.length - 1 || busy} onClick={() => void handleMove(idx, 'down')} title="下移">
                        <Icon name="arrowDown" size={15} />
                      </M3IconButton>
                      <M3IconButton size="sm" onClick={() => { setEditingId(group.id); setEditingName(group.name) }} title="重命名">
                        <Icon name="edit" size={15} />
                      </M3IconButton>
                      <M3IconButton size="sm" tone="danger" onClick={() => void handleDelete(group)} title="删除分组">
                        <Icon name="trash" size={15} />
                      </M3IconButton>
                    </div>
                  </div>
                )}
              </M3Card>
            ))
          )}
        </div>
      </div>
    </M3Dialog>
  )
}

export function BatchMoveGroupModal({
  groups,
  selectedCount,
  onClose,
  onSelectGroup,
}: {
  groups: BookGroup[]
  selectedCount: number
  onClose: () => void
  onSelectGroup: (groupName: string | null) => Promise<void>
}) {
  const { t } = useTranslation()
  const [busy, setBusy] = useState(false)

  const handleSelect = async (groupName: string | null) => {
    setBusy(true)
    try {
      await onSelectGroup(groupName)
      onClose()
    } finally {
      setBusy(false)
    }
  }

  return (
    <M3Dialog
      open
      onClose={onClose}
      size="sm"
      zIndex={2600}
      headline={`${t('shelf.batchMoveToGroup', '移动到分组')} (${selectedCount} 本)`}
      actions={
        <M3Button variant="text" tone="neutral" onClick={onClose}>
          {t('common.cancel', '取消')}
        </M3Button>
      }
    >
      <M3SegmentedList
        tone="surface-container"
        disabled={busy}
        aria-label={t('shelf.batchMoveToGroup', '移动到分组')}
        onActivate={value => {
          if (busy) return
          if (value === '__ungrouped__') {
            void handleSelect(null)
          } else if (value.startsWith('group:')) {
            void handleSelect(value.slice('group:'.length))
          }
        }}
        items={[
          {
            value: '__ungrouped__',
            headline: t('search.scopeUngrouped', '未分组'),
            supportingText: t('shelf.clearGroupBelonging', '清除当前分组归属'),
          },
          ...groups.map(g => ({
            value: `group:${g.name}`,
            headline: g.name,
            trailingText: `${g.bookCount} 本`,
          })),
        ]}
      />
    </M3Dialog>
  )
}

export function ShelfBookDetailModal({
  item,
  source,
  onClose,
  onRead,
  onManage,
  onShelfChanged,
}: {
  item: BookshelfItem
  source?: SourceSummary
  onClose: () => void
  onRead: () => void
  onManage: () => void
  onShelfChanged: () => void
}) {
  const { t } = useTranslation()
  const [details, setDetails] = useState<BookDetails | null>(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const [introExpanded, setIntroExpanded] = useState(false)
  const [loginOpen, setLoginOpen] = useState(false)
  const detailsRequest = useRef<AbortController | null>(null)
  const canLogin = !isLocalBook(item) && source?.hasLogin !== false

  useEffect(() => {
    const controller = new AbortController()
    detailsRequest.current = controller
    setDetails(null)
    setError('')
    setLoading(true)
    void api.details(item.sourceId, item.bookUrl, {
      name: item.name,
      author: item.author,
      tocUrl: item.tocUrl,
      bookKind: item.bookKind,
      variables: parseBookVariables(item.variable),
    }, controller.signal).then(fresh => {
      if (!controller.signal.aborted) setDetails(fresh)
    }).catch(cause => {
      if (!controller.signal.aborted) {
        setError(cause instanceof Error ? cause.message : t('shelf.detailsLoadFailed', '无法从书源更新详情'))
      }
    }).finally(() => {
      if (!controller.signal.aborted) setLoading(false)
    })
    return () => controller.abort()
  }, [item.author, item.bookKind, item.bookUrl, item.name, item.sourceId, item.tocUrl, item.variable, t])

  const name = cleanTitle(details?.name || item.name) || item.name
  const author = cleanAuthor(details?.author || item.author || '') || t('common.unknownAuthor', '未知作者')
  const resolvedKind = details?.bookKind || item.bookKind
  const kind = isLocalBook(item) || resolvedKind === 'local'
    ? t('shelf.localTag', '本地')
    : resolvedKind === 'comic'
      ? t('shelf.comicTag', '漫画')
      : resolvedKind === 'audio'
        ? t('shelf.audioTag', '听书')
        : t('shelf.novelTag', '小说')
  const latestChapter = details?.lastChapter?.trim() || item.latestChapterTitle || undefined
  const chapterIndex = item.chapterIndex == null ? null : item.chapterIndex + 1
  const status = item.isReadFinished
    ? t('shelf.statusRead', '已读')
    : item.isReading
      ? t('shelf.statusReading', '在读')
      : item.isUnread
        ? t('shelf.statusUnread', '未读')
        : item.completed
          ? t('shelf.completed', '已读完')
          : item.chapterIndex === undefined
            ? t('shelf.justAdded', '刚加入书架')
            : `读至第 ${item.chapterIndex + 1} 章`

  return (
    <>
      <M3Dialog
        open
        onClose={onClose}
        size="lg"
        zIndex={2450}
        closeOnEsc={!loginOpen}
        closeOnOverlayClick={!loginOpen}
        headline={
          <div className="m3-between">
            <span className="m3-truncate">{name}</span>
            <M3IconButton size="sm" onClick={onClose} aria-label={t('common.close', '关闭')}>
              <Icon name="close" size={18} />
            </M3IconButton>
          </div>
        }
        actions={
          <>
            {canLogin && (
              <M3Button variant="text" icon={<Icon name="key" size={15} />} onClick={() => setLoginOpen(true)}>
                {t('source.loginButton', '登录')}
              </M3Button>
            )}
            <M3Button variant="outlined" tone="neutral" icon={<Icon name="settings" size={15} />} onClick={onManage}>
              {t('shelf.bookManage', '书籍管理')}
            </M3Button>
            <M3Button variant="filled" icon={<Icon name="book" size={15} />} onClick={onRead}>
              {t('shelf.readNow', '查看正文')}
            </M3Button>
          </>
        }
      >
        <div className="m3-stack m3-gap-3-5">
          <div className="m3-row" style={{ alignItems: 'flex-start', gap: 14 }}>
            <div style={{ width: 84 }} className="legado-cover-frame">
              <BookCover coverKey={item.coverKey} coverUrl={details?.coverUrl || item.coverUrl} name={name} />
            </div>
            <div className="m3-stack m3-flex-1 m3-gap-1-5">
              <span className="m3-body-sm m3-muted">{author}</span>
              <div className="m3-row-wrap m3-gap-1-5">
                <M3Tag tone="primary">{kind}</M3Tag>
                <M3Tag tone={item.isReadFinished ? 'success' : 'neutral'}>{status}</M3Tag>
                <M3Tag tone="neutral" variant="outlined">
                  {item.catalogChapters || item.totalChapters || 0} 章
                </M3Tag>
              </div>
              {latestChapter && (
                <span className="m3-body-xs m3-muted m3-truncate" title={latestChapter}>
                  最新：{latestChapter}
                </span>
              )}
            </div>
          </div>

          {loading && (
            <div className="m3-row">
              <M3Spinner size={16} />
              <span className="m3-body-xs m3-muted">{t('shelf.loadingDetails', '正在更新书籍详情…')}</span>
            </div>
          )}
          {error && <M3Alert tone="warning">{error}</M3Alert>}

          <div
            style={{
              display: 'grid',
              gridTemplateColumns: 'repeat(auto-fill, minmax(140px, 1fr))',
              gap: 8,
            }}
          >
            <div className="m3-stat-tile">
              <span className="m3-stat-label">{t('shelf.readingProgressLabel', '阅读进度')}</span>
              <span className="m3-body-sm m3-strong">
                {chapterIndex == null ? t('shelf.notStarted', '尚未开始') : `${chapterIndex} / ${item.catalogChapters || item.totalChapters || '?'}`}
              </span>
            </div>
            <div className="m3-stat-tile">
              <span className="m3-stat-label">{t('shelf.cacheStatus', '离线缓存')}</span>
              <span className="m3-body-sm m3-strong">
                {item.cachedChapters} / {item.totalChapters || item.catalogChapters || '?'}
              </span>
            </div>
            <div className="m3-stat-tile">
              <span className="m3-stat-label">{t('shelf.group', '所属分组')}</span>
              <span className="m3-body-sm m3-truncate m3-strong">
                {item.groupName || t('search.scopeUngrouped', '未分组')}
              </span>
            </div>
            <div className="m3-stat-tile">
              <span className="m3-stat-label">{t('shelf.updateStatus', '目录更新')}</span>
              <span
                className="m3-body-sm"
                style={{ fontWeight: 600, color: item.updateError ? 'var(--mtrl-sys-color-error)' : undefined }}
              >
                {item.canUpdate === false ? '已停更' : item.updateError ? '更新失败' : '已启用'}
              </span>
            </div>
            {details?.kind && (
              <div className="m3-stat-tile">
                <span className="m3-stat-label">{t('shelf.category', '分类')}</span>
                <span className="m3-body-sm m3-truncate m3-strong">{details.kind}</span>
              </div>
            )}
            {details?.wordCount && (
              <div className="m3-stat-tile">
                <span className="m3-stat-label">{t('library.wordCount', '字数')}</span>
                <span className="m3-body-sm m3-strong">{details.wordCount}</span>
              </div>
            )}
            <div className="m3-stat-tile" style={{ gridColumn: '1 / -1' }}>
              <span className="m3-stat-label">{t('shelf.source', '书源')}</span>
              <span className="m3-body-xs m3-mono m3-truncate" title={item.sourceId}>
                {source?.name ? `${source.name} (${item.sourceId})` : item.sourceId}
              </span>
            </div>
          </div>

          <div className="m3-surface-box m3-stack m3-gap-1-5">
            <span className="m3-body-xs m3-muted m3-strong">{t('shelf.bookIntro', '书籍简介')}</span>
            {details?.intro ? (
              <>
                <div
                  className={introExpanded ? 'm3-body-sm' : 'm3-body-sm m3-clamp-2'}
                  style={{ whiteSpace: 'pre-line', WebkitLineClamp: introExpanded ? undefined : 4, lineHeight: 1.7 }}
                >
                  {details.intro}
                </div>
                {details.intro.length > 140 && (
                  <M3Button size="xs" variant="text" style={{ alignSelf: 'flex-start' }} onClick={() => setIntroExpanded(v => !v)}>
                    {introExpanded ? t('shelf.collapseIntro', '收起简介') : t('shelf.expandIntro', '展开简介')}
                  </M3Button>
                )}
              </>
            ) : !loading ? (
              <span className="m3-body-sm m3-muted">{t('shelf.noIntro', '该书源没有提供简介')}</span>
            ) : null}
          </div>
        </div>
      </M3Dialog>

      {loginOpen && (
        <SourceLoginModal
          sourceId={item.sourceId}
          sourceName={source?.name}
          context={{
            book: {
              sourceId: item.sourceId,
              bookUrl: item.bookUrl,
              name,
              author: details?.author || item.author,
              tocUrl: details?.tocUrl || item.tocUrl,
              bookKind: resolvedKind,
              variables: details?.variables ?? parseBookVariables(item.variable),
            },
          }}
          onBookRefresh={refresh => {
            if (refresh.details) {
              detailsRequest.current?.abort()
              setLoading(false)
              setError('')
            }
            setDetails(current => {
              const fresh = refresh.details ?? current
              return fresh && {
                ...fresh,
                tocUrl: refresh.tocUrl ?? fresh.tocUrl,
                lastChapter: refresh.chapters?.at(-1)?.title ?? fresh.lastChapter,
                variables: refresh.variables ?? fresh.variables,
              }
            })
            if (refresh.chapters || refresh.variables) onShelfChanged()
          }}
          onClose={() => setLoginOpen(false)}
          onToast={toast.show}
        />
      )}
    </>
  )
}
