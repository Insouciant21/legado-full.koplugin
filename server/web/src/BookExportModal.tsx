import { useEffect, useState } from 'react'
import { api, BookshelfExportRequest, BookshelfExportStatus, BookshelfItem } from './api'
import { Icon } from './icons'
import {
  M3Alert,
  M3Button,
  M3Checkbox,
  M3Dialog,
  M3Progress,
  M3Segmented,
  M3Select,
  M3Tag,
  M3TextField,
} from './ui/m3'

type Props = {
  item: BookshelfItem
  onClose: () => void
}

export function BookExportModal({ item, onClose }: Props) {
  const [format, setFormat] = useState<'txt' | 'epub'>('epub')
  const [parallel, setParallel] = useState(false)
  const [useReplace, setUseReplace] = useState(true)
  const [includeChapterTitle, setIncludeChapterTitle] = useState(true)
  const [epubScope, setEpubScope] = useState('')
  const [epubSize, setEpubSize] = useState('1')
  const [charset, setCharset] = useState('UTF-8')
  const [job, setJob] = useState<BookshelfExportStatus | null>(null)
  const [starting, setStarting] = useState(false)
  const [error, setError] = useState('')

  useEffect(() => {
    if (!job || job.status === 'ready' || job.status === 'failed') return
    const controller = new AbortController()
    const timer = window.setTimeout(() => {
      void api.bookshelfExportStatus(job.jobId, controller.signal)
        .then(setJob)
        .catch(err => {
          if (!controller.signal.aborted) {
            const message = err instanceof Error ? err.message : '查询导出进度失败'
            setError(message)
            setJob(current => current ? { ...current, status: 'failed', message } : current)
          }
        })
    }, 800)
    return () => {
      window.clearTimeout(timer)
      controller.abort()
    }
  }, [job])

  const start = async () => {
    if (starting) return
    setStarting(true)
    setError('')
    setJob(null)
    const parsedSize = Math.max(1, Number(epubSize) || 1)
    const request: BookshelfExportRequest = {
      sourceId: item.sourceId,
      bookUrl: item.bookUrl,
      format,
      parallel,
      useReplace,
      includeChapterTitle,
      epubSize: parsedSize,
      charset,
      ...(format === 'epub' && epubScope.trim() ? { epubScope: epubScope.trim() } : {}),
    }
    try {
      setJob(await api.startBookshelfExport(request))
    } catch (err) {
      setError(err instanceof Error ? err.message : '启动导出失败')
    } finally {
      setStarting(false)
    }
  }

  const progress = job && job.selectedChapters > 0
    ? Math.min(100, Math.round(job.processedChapters / job.selectedChapters * 100))
    : 0
  const exporting = Boolean(job && !['ready', 'failed'].includes(job.status))

  return (
    <M3Dialog
      open
      onClose={onClose}
      size="lg"
      headline={`导出 · ${item.name}`}
      actions={
        <>
          <M3Button variant="outlined" tone="neutral" onClick={onClose}>
            关闭
          </M3Button>
          <M3Button
            variant="filled"
            loading={starting || exporting}
            icon={<Icon name="download" size={16} />}
            onClick={() => void start()}
            disabled={starting || exporting}
          >
            {starting ? '正在创建任务…' : exporting ? '正在导出…' : '开始导出'}
          </M3Button>
        </>
      }
    >
      <div className="m3-stack" style={{ gap: 14 }}>
        <M3Segmented
          fullWidth
          value={format}
          onChange={next => {
            if (exporting) return
            setFormat(next)
          }}
          options={[
            { value: 'epub', label: 'EPUB' },
            { value: 'txt', label: 'TXT' },
          ]}
        />

        {format === 'txt' ? (
          <div className="m3-grid-2">
            <M3Select
              label="文件编码"
              value={charset}
              onChange={v => setCharset(v || 'UTF-8')}
              options={[
                { value: 'UTF-8', label: 'UTF-8' },
                { value: 'GB18030', label: 'GB18030' },
                { value: 'GBK', label: 'GBK' },
                { value: 'UTF-16LE', label: 'UTF-16LE' },
              ]}
            />
            <div className="m3-row" style={{ alignItems: 'center' }}>
              <M3Checkbox
                label="包含章节标题"
                checked={includeChapterTitle}
                onChange={setIncludeChapterTitle}
              />
            </div>
          </div>
        ) : (
          <div className="m3-grid-2">
            <M3TextField
              label="章节范围"
              value={epubScope}
              onChange={setEpubScope}
              placeholder="1-20,25,30-40（留空全本）"
            />
            <M3TextField
              type="number"
              label="单文件章节数"
              min={1}
              value={epubSize}
              onChange={setEpubSize}
            />
          </div>
        )}

        <div className="m3-row-wrap" style={{ gap: 16 }}>
          <M3Checkbox label="并发下载" checked={parallel} onChange={setParallel} />
          <M3Checkbox label="净化规则" checked={useReplace} onChange={setUseReplace} />
        </div>

        {error && (
          <M3Alert tone="error" icon={<Icon name="alert" size={18} />}>
            {error}
          </M3Alert>
        )}

        {job && (
          <div className="m3-surface-box m3-stack" style={{ gap: 10 }}>
            <div className="m3-between">
              <span className="m3-title-sm">{job.message}</span>
              <M3Tag tone={job.status === 'failed' ? 'error' : job.status === 'ready' ? 'success' : 'primary'}>
                {job.processedChapters}/{job.selectedChapters || '?'} 章
              </M3Tag>
            </div>
            <M3Progress value={progress} indeterminate={exporting && progress === 0} />
            <span className="m3-body-xs m3-muted">
              单书章节并发 {job.chapterConcurrency} · 多书串行 {job.bookConcurrency}
              {job.failedChapters > 0 ? ` · 失败 ${job.failedChapters} 章` : ''}
              {job.imageFailures > 0 ? ` · 图片失败 ${job.imageFailures} 张` : ''}
            </span>
            {job.files.length > 0 && (
              <div className="m3-row-wrap">
                {job.files.map(file => (
                  <M3Button
                    key={file.fileId}
                    size="xs"
                    variant="tonal"
                    href={file.downloadUrl}
                    icon={<Icon name="download" size={14} />}
                  >
                    {file.fileName}
                  </M3Button>
                ))}
              </div>
            )}
          </div>
        )}
      </div>
    </M3Dialog>
  )
}
