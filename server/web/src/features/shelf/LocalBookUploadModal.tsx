import { useEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { api, type LocalBookImportItem, type LocalBookImportJobStatus } from '../../api'
import { Icon } from '../../icons'
import {
  formatFileSize,
  isSupportedLocalFile,
  LOCAL_BOOK_ACCEPT,
  LOCAL_BOOK_FORMATS_LABEL,
  type LocalDeliveryMode,
  type LocalDuplicateAction,
  normalizeLocalExt,
} from '../../localBook'
import { toast } from '../../Toast'
import {
  M3Alert,
  M3Button,
  M3Card,
  M3Dialog,
  M3Divider,
  M3IconButton,
  M3Progress,
  M3Select,
  M3Tag,
} from '../../ui/m3'

type Props = {
  open: boolean
  initialFiles?: File[]
  onClose: () => void
  onImported: () => Promise<void> | void
}

export function LocalBookUploadModal({ open, initialFiles, onClose, onImported }: Props) {
  const { t } = useTranslation()
  const [files, setFiles] = useState<File[]>([])
  const [deliveryMode, setDeliveryMode] = useState<LocalDeliveryMode>('raw_file')
  const [duplicateAction, setDuplicateAction] = useState<LocalDuplicateAction>('skip')
  const [dragOver, setDragOver] = useState(false)
  const [phase, setPhase] = useState<'idle' | 'uploading' | 'processing' | 'done'>('idle')
  const [uploadPercent, setUploadPercent] = useState(0)
  const [jobStatus, setJobStatus] = useState<LocalBookImportJobStatus | null>(null)
  const [error, setError] = useState('')
  const [replacingIndex, setReplacingIndex] = useState<number | null>(null)
  const inputRef = useRef<HTMLInputElement | null>(null)
  const pollTimerRef = useRef<number | null>(null)
  const mountedRef = useRef(true)
  const generationRef = useRef(0)
  // 不可变按提交顺序保存文件数组，与服务端 results 按下标严格一一对应，避免同名文件互相覆盖
  const uploadedFilesRef = useRef<File[]>([])

  const clearPoll = () => {
    if (pollTimerRef.current !== null) {
      window.clearTimeout(pollTimerRef.current)
      pollTimerRef.current = null
    }
  }

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      generationRef.current += 1
      clearPoll()
    }
  }, [])

  useEffect(() => {
    generationRef.current += 1
    clearPoll()
    if (!open) return
    setPhase('idle')
    setUploadPercent(0)
    setJobStatus(null)
    setError('')
    setReplacingIndex(null)
    uploadedFilesRef.current = []
    if (initialFiles && initialFiles.length > 0) {
      const supported = initialFiles.filter(f => isSupportedLocalFile(f.name))
      const rejected = initialFiles.length - supported.length
      if (rejected > 0) {
        setError(`已忽略 ${rejected} 个不支持格式的文件（仅支持 ${LOCAL_BOOK_FORMATS_LABEL}）`)
      }
      setFiles(supported)
    } else {
      setFiles([])
    }
  }, [open, initialFiles])

  const appendFiles = (incoming: FileList | File[]) => {
    const arr = Array.from(incoming)
    const supported = arr.filter(f => isSupportedLocalFile(f.name))
    const rejected = arr.length - supported.length
    if (rejected > 0) {
      toast.warning(`已跳过 ${rejected} 个不支持格式的文件（支持 ${LOCAL_BOOK_FORMATS_LABEL}）`)
    }
    if (supported.length === 0) return
    setFiles(prev => {
      const existingKeys = new Set(prev.map(f => `${f.name}:${f.size}:${f.lastModified}`))
      const next = [...prev]
      for (const f of supported) {
        const key = `${f.name}:${f.size}:${f.lastModified}`
        if (!existingKeys.has(key)) {
          existingKeys.add(key)
          next.push(f)
        }
      }
      return next
    })
    setError('')
  }

  const removeFileAt = (index: number) => {
    setFiles(prev => prev.filter((_, idx) => idx !== index))
  }

  const busy = phase === 'uploading' || phase === 'processing'

  const finishJob = async (status: LocalBookImportJobStatus, gen: number) => {
    if (!mountedRef.current || generationRef.current !== gen) return
    clearPoll()
    setJobStatus(status)
    setPhase('done')
    const added = status.imported + status.replaced
    if (added > 0) {
      toast.success(
        status.replaced > 0
          ? `导入完成：新增 ${status.imported} 本，替换 ${status.replaced} 本`
          : `成功导入 ${status.imported} 本本地书籍`,
      )
      await onImported()
    } else if (status.duplicated > 0 && status.failed === 0) {
      toast.info(`检测到 ${status.duplicated} 本重复文件，已跳过`)
    }
    if (status.failed > 0) {
      toast.error(`${status.failed} 个文件导入失败，请查看详情`)
    }
  }

  const schedulePoll = (jobId: string, gen: number) => {
    clearPoll()
    pollTimerRef.current = window.setTimeout(() => {
      if (!mountedRef.current || generationRef.current !== gen) return
      void api.getLocalBookImportJob(jobId).then(latest => {
        if (!mountedRef.current || generationRef.current !== gen) return
        setJobStatus(latest)
        if (latest.state === 'completed' || latest.state === 'failed') {
          void finishJob(latest, gen)
        } else {
          schedulePoll(jobId, gen)
        }
      }).catch(err => {
        if (!mountedRef.current || generationRef.current !== gen) return
        clearPoll()
        setPhase('idle')
        setError(err instanceof Error ? err.message : '查询导入任务状态失败')
      })
    }, 600)
  }

  const handleStartUpload = async () => {
    if (files.length === 0 || busy) return
    const gen = ++generationRef.current
    clearPoll()
    setError('')
    setPhase('uploading')
    setUploadPercent(0)
    setJobStatus(null)
    const snapshotFiles = [...files]
    uploadedFilesRef.current = snapshotFiles

    try {
      const initial = await api.startLocalBookImportJob(snapshotFiles, {
        deliveryMode,
        duplicateAction,
        onProgress: (_loaded, _total, percent) => {
          if (mountedRef.current && generationRef.current === gen) {
            setUploadPercent(percent)
          }
        },
      })
      if (!mountedRef.current || generationRef.current !== gen) return
      setUploadPercent(100)
      setJobStatus(initial)
      if (initial.state === 'completed' || initial.state === 'failed') {
        await finishJob(initial, gen)
        return
      }
      setPhase('processing')
      schedulePoll(initial.jobId, gen)
    } catch (err) {
      if (!mountedRef.current || generationRef.current !== gen) return
      setPhase('idle')
      setError(err instanceof Error ? err.message : t('shelf.importLocalBooksFailed', '导入本地书籍失败'))
    }
  }

  const handleReplaceDuplicate = async (resultIndex: number, item: LocalBookImportItem) => {
    const file = uploadedFilesRef.current[resultIndex]
    if (!file || replacingIndex !== null) return
    const gen = generationRef.current
    setReplacingIndex(resultIndex)
    try {
      const resp = await api.importLocalBooks([file], {
        deliveryMode,
        duplicateAction: 'replace',
        replaceBookUrl: item.existingBookUrl || item.bookUrl,
      })
      if (!mountedRef.current || generationRef.current !== gen) return
      const updatedItem = resp.results[0]
      if (updatedItem) {
        setJobStatus(prev => {
          if (!prev) return prev
          const nextResults = prev.results.map((r, idx) => (idx === resultIndex ? updatedItem : r))
          return {
            ...prev,
            results: nextResults,
            replaced: nextResults.filter(r => r.status === 'replaced').length,
            duplicated: nextResults.filter(r => r.status === 'duplicate').length,
            failed: nextResults.filter(r => r.status === 'failed').length,
          }
        })
        if (updatedItem.success) {
          toast.success(`已替换《${updatedItem.name || item.filename}》并保留原阅读进度`)
          await onImported()
        } else {
          toast.error(updatedItem.error || '替换失败')
        }
      }
    } catch (err) {
      if (mountedRef.current) {
        toast.error(err instanceof Error ? err.message : '替换文件失败')
      }
    } finally {
      if (mountedRef.current) setReplacingIndex(null)
    }
  }

  const totalSize = files.reduce((sum, f) => sum + f.size, 0)

  return (
    <M3Dialog
      open={open}
      onClose={() => { if (!busy) onClose() }}
      size="lg"
      zIndex={2650}
      headline={
        <div className="m3-between">
          <div className="m3-row m3-gap-2">
            <Icon name="upload" size={18} />
            <span>{t('shelf.importLocalTitle', '导入本地电子书')}</span>
          </div>
          <M3IconButton size="sm" onClick={onClose} disabled={busy} aria-label={t('common.close', '关闭')}>
            <Icon name="close" size={18} />
          </M3IconButton>
        </div>
      }
      actions={
        <>
          <M3Button variant="outlined" tone="neutral" onClick={onClose} disabled={busy}>
            {phase === 'done' ? t('common.close', '关闭') : t('common.cancel', '取消')}
          </M3Button>
          {phase !== 'done' ? (
            <M3Button
              variant="filled"
              loading={busy}
              disabled={files.length === 0 || busy}
              icon={<Icon name="upload" size={15} />}
              onClick={() => void handleStartUpload()}
            >
              {phase === 'uploading'
                ? `上传中 ${uploadPercent}%`
                : phase === 'processing'
                  ? `解析中 ${jobStatus?.processed ?? 0}/${jobStatus?.total ?? files.length}`
                  : `开始导入${files.length > 0 ? ` (${files.length})` : ''}`}
            </M3Button>
          ) : (
            <M3Button
              variant="tonal"
              onClick={() => {
                generationRef.current += 1
                clearPoll()
                setFiles([])
                uploadedFilesRef.current = []
                setJobStatus(null)
                setPhase('idle')
                setUploadPercent(0)
                setError('')
              }}
            >
              继续导入其他文件
            </M3Button>
          )}
        </>
      }
    >
      <div className="m3-stack" style={{ gap: 14 }}>
        <input
          ref={inputRef}
          type="file"
          multiple
          accept={LOCAL_BOOK_ACCEPT}
          style={{ display: 'none' }}
          onChange={e => {
            if (e.target.files && e.target.files.length > 0) {
              appendFiles(e.target.files)
              e.target.value = ''
            }
          }}
        />

        {phase !== 'done' && (
          <div
            onDragOver={e => {
              e.preventDefault()
              e.stopPropagation()
              if (!busy) setDragOver(true)
            }}
            onDragLeave={e => {
              e.stopPropagation()
              if (!e.currentTarget.contains(e.relatedTarget as Node)) setDragOver(false)
            }}
            onDrop={e => {
              e.preventDefault()
              e.stopPropagation()
              setDragOver(false)
              if (!busy && e.dataTransfer.files?.length) appendFiles(e.dataTransfer.files)
            }}
            onClick={() => { if (!busy) inputRef.current?.click() }}
            style={{
              border: `1.5px dashed ${dragOver ? 'var(--mtrl-sys-color-primary)' : 'var(--mtrl-sys-color-outline-variant)'}`,
              background: dragOver ? 'var(--mtrl-sys-color-primary-container)' : 'var(--mtrl-sys-color-surface-container-low)',
              borderRadius: 12,
              padding: '20px 16px',
              textAlign: 'center',
              cursor: busy ? 'default' : 'pointer',
              transition: 'border-color 120ms ease, background-color 120ms ease',
            }}
          >
            <div className="m3-stack" style={{ gap: 6, alignItems: 'center' }}>
              <Icon name="importFile" size={26} />
              <div className="m3-title-sm">点击选择或拖拽电子书文件到这里</div>
              <div className="m3-body-xs m3-muted">
                支持 {LOCAL_BOOK_FORMATS_LABEL}（单文件最大支持 250 MB，自动 SHA-256 去重与安全校验）
              </div>
            </div>
          </div>
        )}

        <div className="m3-grid-2">
          <M3Select
            label="Kindle 同步方式"
            value={deliveryMode}
            disabled={busy}
            onChange={val => setDeliveryMode(val as LocalDeliveryMode)}
            options={[
              { value: 'raw_file', label: '原文件直传（默认，保留原排版与插图）' },
              { value: 'parsed_epub', label: '重新打包为纯文本 EPUB（可选）' },
            ]}
          />
          <M3Select
            label="重复文件处理"
            value={duplicateAction}
            disabled={busy}
            onChange={val => setDuplicateAction(val as LocalDuplicateAction)}
            options={[
              { value: 'skip', label: '跳过重复文件（默认）' },
              { value: 'replace', label: '替换同 SHA 原文件并保留阅读进度' },
              { value: 'keep_both', label: '作为新书同时保留' },
            ]}
          />
        </div>

        <div className="m3-body-xs m3-muted">
          说明：EPUB / MOBI / AZW3 / PDF / CBZ / CBR 默认将源文件原样推送给 Kindle KOReader；TXT / UMD 自动生成精简 EPUB。PDF 与漫画归档不支持重打包。
        </div>

        {files.length > 0 && phase !== 'done' && (
          <M3Card variant="outlined" style={{ padding: 12 }}>
            <div className="m3-between" style={{ marginBottom: 8 }}>
              <span className="m3-label-md">待导入文件 ({files.length})</span>
              <span className="m3-body-xs m3-muted">合计 {formatFileSize(totalSize)}</span>
            </div>
            <div className="m3-stack" style={{ gap: 6, maxHeight: 200, overflowY: 'auto' }}>
              {files.map((file, idx) => {
                const ext = normalizeLocalExt(file.name)?.toUpperCase() || 'FILE'
                return (
                  <div key={`${file.name}:${file.size}:${idx}`} className="m3-between" style={{ gap: 8 }}>
                    <div className="m3-row m3-gap-2" style={{ minWidth: 0, flex: 1 }}>
                      <M3Tag tone="secondary">{ext}</M3Tag>
                      <span className="m3-body-sm m3-truncate">{file.name}</span>
                      <span className="m3-body-xs m3-muted" style={{ flexShrink: 0 }}>
                        {formatFileSize(file.size)}
                      </span>
                    </div>
                    <M3IconButton
                      size="sm"
                      disabled={busy}
                      onClick={() => removeFileAt(idx)}
                      aria-label="移除文件"
                    >
                      <Icon name="close" size={14} />
                    </M3IconButton>
                  </div>
                )
              })}
            </div>
          </M3Card>
        )}

        {(phase === 'uploading' || phase === 'processing') && (
          <M3Card variant="filled" style={{ padding: 12 }}>
            <div className="m3-stack" style={{ gap: 8 }}>
              <div className="m3-between">
                <span className="m3-body-sm m3-strong">
                  {phase === 'uploading'
                    ? `正在上传文件… (${uploadPercent}%)`
                    : `服务端解析入库中… (${jobStatus?.processed ?? 0}/${jobStatus?.total ?? files.length})`}
                </span>
              </div>
              <M3Progress
                value={
                  phase === 'uploading'
                    ? uploadPercent
                    : jobStatus && jobStatus.total > 0
                      ? Math.round((jobStatus.processed / jobStatus.total) * 100)
                      : undefined
                }
              />
            </div>
          </M3Card>
        )}

        {jobStatus && jobStatus.results.length > 0 && (
          <>
            <M3Divider />
            <div className="m3-stack" style={{ gap: 8 }}>
              <div className="m3-between">
                <span className="m3-label-md">导入结果</span>
                <div className="m3-row m3-gap-1-5">
                  {jobStatus.imported > 0 && <M3Tag tone="success">新增 {jobStatus.imported}</M3Tag>}
                  {jobStatus.replaced > 0 && <M3Tag tone="primary">替换 {jobStatus.replaced}</M3Tag>}
                  {jobStatus.duplicated > 0 && <M3Tag tone="warning">重复 {jobStatus.duplicated}</M3Tag>}
                  {jobStatus.failed > 0 && <M3Tag tone="error">失败 {jobStatus.failed}</M3Tag>}
                </div>
              </div>
              <div className="m3-stack" style={{ gap: 6, maxHeight: 240, overflowY: 'auto' }}>
                {jobStatus.results.map((item, idx) => {
                  const status = item.status || (item.success ? 'imported' : 'failed')
                  const tone = status === 'imported'
                    ? 'success'
                    : status === 'replaced'
                      ? 'primary'
                      : status === 'duplicate'
                        ? 'warning'
                        : 'error'
                  const label = status === 'imported'
                    ? '已导入'
                    : status === 'replaced'
                      ? '已替换'
                      : status === 'duplicate'
                        ? '重复'
                        : '失败'
                  const canReplace = status === 'duplicate' && Boolean(uploadedFilesRef.current[idx])
                  return (
                    <M3Card key={`${item.filename}:${idx}`} variant="outlined" style={{ padding: '8px 10px' }}>
                      <div className="m3-between" style={{ gap: 8 }}>
                        <div className="m3-stack" style={{ gap: 2, minWidth: 0, flex: 1 }}>
                          <div className="m3-row m3-gap-2" style={{ minWidth: 0 }}>
                            <M3Tag tone={tone}>{label}</M3Tag>
                            {item.fileExt && <M3Tag tone="neutral">{item.fileExt.toUpperCase()}</M3Tag>}
                            <span className="m3-body-sm m3-strong m3-truncate">
                              {item.name || item.filename}
                            </span>
                          </div>
                          <div className="m3-body-xs m3-muted">
                            {item.success
                              ? `${item.filename}${item.fileSize ? ` · ${formatFileSize(item.fileSize)}` : ''} · ${item.deliveryMode === 'raw_file' ? '原文件直传' : '重打包 EPUB'}`
                              : item.error || '导入失败'}
                          </div>
                        </div>
                        {canReplace && (
                          <M3Button
                            size="xs"
                            variant="tonal"
                            loading={replacingIndex === idx}
                            disabled={replacingIndex !== null}
                            onClick={() => void handleReplaceDuplicate(idx, item)}
                          >
                            替换并保留进度
                          </M3Button>
                        )}
                      </div>
                    </M3Card>
                  )
                })}
              </div>
            </div>
          </>
        )}

        {error && <M3Alert tone="error">{error}</M3Alert>}
      </div>
    </M3Dialog>
  )
}
