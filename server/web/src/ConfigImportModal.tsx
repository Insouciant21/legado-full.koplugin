import { useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import {
  api,
  type BackupImportSummary,
  type ExternalWebDavBackup,
  type ExternalWebDavConfig,
} from './api'
import { confirmDialog } from './ConfirmDialog'
import { Icon } from './icons'
import {
  M3Alert,
  M3Button,
  M3Card,
  M3Dialog,
  M3Tabs,
  M3Tag,
  M3TextField,
} from './ui/m3'

type Props = {
  theme: string
  onClose: () => void
  onImported: (summary: BackupImportSummary) => void
}

type Mode = 'file' | 'webdav'

const CONNECTION_STORAGE_KEY = 'legado-config-import-connection-v1'
const MAX_ZIP_BYTES = 256 * 1024 * 1024

function defaultConnection(): ExternalWebDavConfig {
  const fallback: ExternalWebDavConfig = {
    url: 'https://dav.jianguoyun.com/dav/',
    username: '',
    password: '',
    directory: 'legado',
  }
  try {
    const saved = JSON.parse(localStorage.getItem(CONNECTION_STORAGE_KEY) ?? 'null') as Partial<ExternalWebDavConfig> | null
    if (!saved) return fallback
    return {
      url: typeof saved.url === 'string' ? saved.url : fallback.url,
      username: typeof saved.username === 'string' ? saved.username : '',
      password: '',
      directory: typeof saved.directory === 'string' ? saved.directory : fallback.directory,
    }
  } catch {
    return fallback
  }
}

function errorMessage(error: unknown, fallback: string): string {
  return error instanceof Error && error.message ? error.message : fallback
}

function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

function formatDate(value: number): string {
  if (!value) return ''
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? '' : date.toLocaleString('zh-CN')
}

export function ConfigImportModal({ onClose, onImported }: Props) {
  const { t } = useTranslation()
  const [mode, setMode] = useState<Mode>('file')
  const [selectedFile, setSelectedFile] = useState<File | null>(null)
  const [connection, setConnection] = useState<ExternalWebDavConfig>(defaultConnection)
  const [files, setFiles] = useState<ExternalWebDavBackup[]>([])
  const [rootUrl, setRootUrl] = useState('')
  const [busy, setBusy] = useState('')
  const [error, setError] = useState('')
  const [summary, setSummary] = useState<BackupImportSummary | null>(null)
  const fileInputRef = useRef<HTMLInputElement>(null)

  const updateConnection = (patch: Partial<ExternalWebDavConfig>) => {
    setConnection(previous => {
      const next = { ...previous, ...patch }
      try {
        localStorage.setItem(CONNECTION_STORAGE_KEY, JSON.stringify({
          url: next.url,
          username: next.username,
          directory: next.directory,
        }))
      } catch {
        // ignore
      }
      return next
    })
  }

  const finishImport = (result: BackupImportSummary) => {
    setSummary(result)
    setError('')
    onImported(result)
  }

  const importFile = async () => {
    if (!selectedFile) {
      setError('请先选择备份 ZIP')
      return
    }
    if (selectedFile.size > MAX_ZIP_BYTES) {
      setError('备份 ZIP 超过 256 MiB')
      return
    }
    const confirmed = await confirmDialog({
      title: '导入 Android 配置',
      message: `导入“${selectedFile.name}”中的 Android 配置吗？现有数据会按合并规则更新。`,
      confirmLabel: '开始导入',
    })
    if (!confirmed) return
    setBusy('file')
    setSummary(null)
    setError('')
    try {
      finishImport(await api.importBackupFile(selectedFile))
    } catch (importError) {
      setError(errorMessage(importError, '备份导入失败'))
    } finally {
      setBusy('')
    }
  }

  const loadRemoteFiles = async () => {
    if (!connection.url.trim()) {
      setError('请填写 WebDAV 地址')
      return
    }
    setBusy('list')
    setError('')
    setSummary(null)
    try {
      const result = await api.listExternalWebDavBackups(connection)
      setFiles(result.files)
      setRootUrl(result.rootUrl)
    } catch (listError) {
      setFiles([])
      setRootUrl('')
      setError(errorMessage(listError, '读取 WebDAV 失败'))
    } finally {
      setBusy('')
    }
  }

  const importRemoteFile = async (file: ExternalWebDavBackup) => {
    const confirmed = await confirmDialog({
      title: '从 WebDAV 导入配置',
      message: `从 WebDAV 导入“${file.name}”吗？现有数据会按合并规则更新。`,
      confirmLabel: '开始导入',
    })
    if (!confirmed) return
    setBusy(file.href)
    setSummary(null)
    setError('')
    try {
      finishImport(await api.importExternalWebDavBackup(connection, file.href))
    } catch (importError) {
      setError(errorMessage(importError, '备份导入失败'))
    } finally {
      setBusy('')
    }
  }

  return (
    <M3Dialog
      open
      onClose={onClose}
      size="lg"
      headline={t('header.webdavTitle', 'Android 备份导入')}
      actions={
        <M3Button variant="outlined" tone="neutral" onClick={onClose}>
          关闭
        </M3Button>
      }
    >
      <div className="m3-stack m3-gap-3-5">
        <M3Tabs
          value={mode}
          onChange={value => {
            setMode((value as Mode) || 'file')
            setError('')
            setSummary(null)
          }}
          tabs={[
            { value: 'file', label: '本地 ZIP', icon: <Icon name="importFile" size={15} /> },
            { value: 'webdav', label: '外部 WebDAV', icon: <Icon name="cloudDownload" size={15} /> },
          ]}
        />

        {mode === 'file' ? (
          <div className="m3-stack">
            <input
              ref={fileInputRef}
              type="file"
              accept=".zip,application/zip,application/x-zip-compressed"
              style={{ display: 'none' }}
              onChange={e => {
                const file = e.target.files?.[0] ?? null
                setSelectedFile(file)
                setError('')
                setSummary(null)
              }}
            />
            <div className="m3-surface-box m3-between m3-wrap">
              <div className="m3-row m3-flex-1 m3-gap-2-5">
                <Icon name="file" size={20} />
                <div className="m3-stack m3-gap-0-5">
                  <span className="m3-title-sm m3-truncate">
                    {selectedFile?.name ?? '选择 Android 备份 ZIP'}
                  </span>
                  {selectedFile && <span className="m3-body-xs m3-muted">{formatBytes(selectedFile.size)}</span>}
                </div>
              </div>
              <M3Button
                size="sm"
                variant="outlined"
                tone="neutral"
                disabled={Boolean(busy)}
                icon={<Icon name="upload" size={15} />}
                onClick={() => fileInputRef.current?.click()}
              >
                选择文件
              </M3Button>
            </div>

            <M3Button
              fullWidth
              variant="filled"
              loading={busy === 'file'}
              disabled={!selectedFile || Boolean(busy)}
              icon={<Icon name="importFile" size={16} />}
              onClick={() => void importFile()}
            >
              {busy === 'file' ? '导入中…' : '开始导入'}
            </M3Button>
          </div>
        ) : (
          <div className="m3-stack">
            <M3TextField
              label="WebDAV 地址"
              type="url"
              value={connection.url}
              placeholder="https://dav.jianguoyun.com/dav/"
              onChange={url => updateConnection({ url })}
            />
            <div className="m3-grid-2">
              <M3TextField
                label="用户名"
                autoComplete="username"
                value={connection.username}
                onChange={username => updateConnection({ username })}
              />
              <M3TextField
                label="密码"
                type="password"
                togglePassword
                autoComplete="current-password"
                value={connection.password}
                onChange={password => updateConnection({ password })}
              />
            </div>
            <M3TextField
              label="子目录"
              value={connection.directory}
              placeholder="legado"
              onChange={directory => updateConnection({ directory })}
            />

            <M3Button
              fullWidth
              variant="filled"
              loading={busy === 'list'}
              disabled={Boolean(busy)}
              icon={<Icon name="refresh" size={15} />}
              onClick={() => void loadRemoteFiles()}
            >
              {busy === 'list' ? '读取中…' : '读取备份列表'}
            </M3Button>

            {rootUrl && (
              <div className="m3-row m3-gap-1-5">
                <span className="m3-body-xs m3-muted">目录：</span>
                <span className="m3-body-xs m3-mono m3-truncate">{rootUrl}</span>
              </div>
            )}

            {(files.length > 0 || rootUrl) && (
              <div className="m3-stack" style={{ gap: 8, maxHeight: 220, overflowY: 'auto' }}>
                {files.map(file => (
                  <M3Card key={file.href} variant="outlined" style={{ padding: '10px 12px' }}>
                    <div className="m3-between">
                      <div className="m3-stack m3-flex-1 m3-gap-0-5">
                        <span className="m3-title-sm m3-truncate">{file.name}</span>
                        <span className="m3-body-xs m3-muted">
                          {formatBytes(file.size)}{file.modifiedAt ? ` · ${formatDate(file.modifiedAt)}` : ''}
                        </span>
                      </div>
                      <M3Button
                        size="xs"
                        variant="tonal"
                        loading={busy === file.href}
                        disabled={Boolean(busy)}
                        icon={<Icon name="importFile" size={14} />}
                        onClick={() => void importRemoteFile(file)}
                      >
                        {busy === file.href ? '导入中…' : '导入'}
                      </M3Button>
                    </div>
                  </M3Card>
                ))}
                {rootUrl && files.length === 0 && (
                  <div className="m3-body-sm m3-muted" style={{ textAlign: 'center', padding: '16px 0' }}>
                    该目录下没有 backup 开头的 ZIP 备份
                  </div>
                )}
              </div>
            )}
          </div>
        )}

        {error && (
          <M3Alert tone="error" icon={<Icon name="alert" size={18} />}>
            {error}
          </M3Alert>
        )}

        {summary && (
          <M3Alert tone="success" icon={<Icon name="checkCircle" size={18} />} title="导入完成">
            <div className="m3-row-wrap" style={{ marginTop: 6, gap: 6 }}>
              <M3Tag tone="primary">书源 {summary.sources + summary.sourcesUpdated}</M3Tag>
              {((summary.rssSources ?? 0) + (summary.rssSourcesUpdated ?? 0) > 0) && (
                <M3Tag tone="primary">订阅源 {(summary.rssSources ?? 0) + (summary.rssSourcesUpdated ?? 0)}</M3Tag>
              )}
              {(summary.rssStars ?? 0) > 0 && <M3Tag tone="success">订阅收藏 {summary.rssStars}</M3Tag>}
              <M3Tag tone="neutral">替换规则 {summary.rules + summary.rulesUpdated}</M3Tag>
              <M3Tag tone="success">书籍 {summary.books + summary.booksUpdated}</M3Tag>
              <M3Tag tone="neutral">进度 {summary.progress}</M3Tag>
              <M3Tag tone="neutral">书签 {summary.bookmarks}</M3Tag>
              {summary.skippedLocal > 0 && <M3Tag tone="warning">跳过本地 {summary.skippedLocal}</M3Tag>}
            </div>
          </M3Alert>
        )}
      </div>
    </M3Dialog>
  )
}
