import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { api, SourceRecord, SourceSummary } from '../../api'
import { confirmDialog, isConfirmDialogOpen } from '../../ConfirmDialog'
import { Icon } from '../../icons'
import { toast } from '../../Toast'
import {
  M3Alert,
  M3Button,
  M3Card,
  M3Dialog,
  M3DropdownMenu,
  M3EmptyState,
  M3IconButton,
  M3Segmented,
  M3Select,
  M3Switch,
  M3Tabs,
  M3Tag,
  M3TextField,
} from '../../ui/m3'
import { SourceDebugModal } from './SourceDebugModal'
import { SourceVariableModal } from './SourceVariableModal'
import {
  countTabFilled,
  createNewSourceTemplate,
  formatSourceJson,
  hasLoginConfig,
  parseSourceObject,
  patchFieldValue,
  patchTopLevelValue,
  prettyPrintRawJson,
  readBoolFlag,
  readFieldValue,
  readSourceType,
  SOURCE_TABS,
  SOURCE_TYPE_OPTIONS,
  SourceFieldSpec,
  SourceJsonObject,
  SourceTabId,
} from './sourceSchema'

type EditorMode = 'form' | 'json'

function CodeModal({
  field,
  value,
  readonly,
  onChange,
  onClose,
}: {
  field: SourceFieldSpec | null
  value: string
  readonly?: boolean
  onChange: (next: string) => void
  onClose: () => void
}) {
  const [draft, setDraft] = useState(value)
  const [wrap, setWrap] = useState(true)

  useEffect(() => {
    setDraft(value)
  }, [value, field?.key, field?.section])

  if (!field) return null

  return (
    <M3Dialog
      open={Boolean(field)}
      onClose={onClose}
      headline={`${field.label}${field.section ? ` (${field.section}.${field.key})` : ` (${field.key})`}`}
      size="xl"
      actions={
        <>
          <M3Button size="sm" variant="text" tone="neutral" onClick={() => setWrap(v => !v)}>
            {wrap ? '关闭换行' : '自动换行'}
          </M3Button>
          <span className="m3-body-xs m3-muted m3-mono">{draft.length} 字符</span>
          <div style={{ flex: 1 }} />
          <M3Button size="sm" variant="text" tone="neutral" onClick={onClose}>
            取消
          </M3Button>
          {!readonly && (
            <M3Button
              size="sm"
              variant="filled"
              onClick={() => {
                onChange(draft)
                onClose()
              }}
            >
              应用
            </M3Button>
          )}
        </>
      }
    >
      <textarea
        className="m3-code-area m3-code-area-lg"
        value={draft}
        readOnly={readonly}
        spellCheck={false}
        style={{ whiteSpace: wrap ? 'pre-wrap' : 'pre' }}
        onChange={e => setDraft(e.target.value)}
        onKeyDown={e => {
          if (e.key === 'Tab' && !readonly) {
            e.preventDefault()
            const el = e.currentTarget
            const start = el.selectionStart
            const end = el.selectionEnd
            const next = draft.slice(0, start) + '  ' + draft.slice(end)
            setDraft(next)
            window.requestAnimationFrame(() => {
              el.selectionStart = el.selectionEnd = start + 2
            })
          }
        }}
      />
    </M3Dialog>
  )
}

export function SourceEditor({
  selected,
  isCreating,
  listCollapsed,
  onToggleListCollapsed,
  onSaved,
  onCreated,
  onDeleted,
  onOpenLogin,
  onBack,
  onDirtyChange,
}: {
  selected: SourceSummary | null
  isCreating: boolean
  listCollapsed: boolean
  onToggleListCollapsed: () => void
  onSaved: () => void
  onCreated: (created: SourceRecord) => void
  onDeleted: () => void
  onOpenLogin?: (source: SourceSummary) => void
  onBack?: () => void
  onDirtyChange?: (dirty: boolean) => void
}) {
  const { t } = useTranslation()
  const [record, setRecord] = useState<SourceRecord | null>(null)
  const [loading, setLoading] = useState(false)
  const [saving, setSaving] = useState(false)
  const [rawText, setRawText] = useState('')
  const [savedText, setSavedText] = useState('')
  const [mode, setMode] = useState<EditorMode>('form')
  const [activeTab, setActiveTab] = useState<SourceTabId>('base')
  const [advancedOpen, setAdvancedOpen] = useState<Record<string, boolean>>({})
  const [jsonWrap, setJsonWrap] = useState(true)
  const [status, setStatus] = useState<{ message: string; isError: boolean } | null>(null)
  const [expandedField, setExpandedField] = useState<SourceFieldSpec | null>(null)
  const [showDebugModal, setShowDebugModal] = useState(false)
  const [showVariableModal, setShowVariableModal] = useState(false)

  const isDirty = rawText !== savedText
  const isDirtyRef = useRef(isDirty)
  isDirtyRef.current = isDirty

  useEffect(() => {
    onDirtyChange?.(isDirty)
  }, [isDirty, onDirtyChange])

  useEffect(() => {
    if (isCreating) {
      const initial = formatSourceJson(createNewSourceTemplate())
      setRecord(null)
      setRawText(initial)
      setSavedText(initial)
      setStatus(null)
      setActiveTab('base')
      setMode('form')
      setLoading(false)
      return
    }
    if (!selected) {
      setRecord(null)
      setRawText('')
      setSavedText('')
      setStatus(null)
      setLoading(false)
      return
    }
    let cancelled = false
    setLoading(true)
    setStatus(null)
    void api.source(selected.id).then(value => {
      if (cancelled) return
      const pretty = prettyPrintRawJson(value.json) ?? value.json
      setRecord(value)
      setRawText(pretty)
      setSavedText(pretty)
      setStatus(null)
    }).catch(error => {
      if (cancelled) return
      setStatus({ message: error instanceof Error ? error.message : '加载书源失败', isError: true })
    }).finally(() => {
      if (!cancelled) setLoading(false)
    })
    return () => { cancelled = true }
  }, [selected?.id, selected?.version, selected?.enabled, isCreating])

  const parsed = useMemo(() => parseSourceObject(rawText), [rawText])
  const sourceObj = parsed.obj

  const currentName = useMemo(() => {
    const fromObj = sourceObj && typeof sourceObj.bookSourceName === 'string' ? sourceObj.bookSourceName.trim() : ''
    return fromObj || selected?.name || (isCreating ? '新建书源' : '')
  }, [sourceObj, selected?.name, isCreating])

  const currentUrl = useMemo(() => {
    const fromObj = sourceObj && typeof sourceObj.bookSourceUrl === 'string' ? sourceObj.bookSourceUrl.trim() : ''
    return fromObj || selected?.url || ''
  }, [sourceObj, selected?.url])

  const updateObject = useCallback((nextObj: SourceJsonObject) => {
    setRawText(formatSourceJson(nextObj))
    setStatus(null)
  }, [])

  const save = useCallback(async (): Promise<SourceRecord | null> => {
    if (saving) return null
    const check = parseSourceObject(rawText)
    if (!check.obj) {
      setStatus({ message: check.error || 'JSON 格式错误', isError: true })
      toast.error(check.error || 'JSON 格式错误')
      return null
    }
    const urlVal = typeof check.obj.bookSourceUrl === 'string' ? check.obj.bookSourceUrl.trim() : ''
    if (!urlVal) {
      setStatus({ message: '请填写源地址 (bookSourceUrl)', isError: true })
      toast.error('请填写源地址 (bookSourceUrl)')
      setActiveTab('base')
      return null
    }

    setSaving(true)
    try {
      if (isCreating) {
        const created = await api.createSource(rawText)
        const pretty = prettyPrintRawJson(created.json) ?? created.json
        setRecord(created)
        setRawText(pretty)
        setSavedText(pretty)
        setStatus({ message: '已创建书源', isError: false })
        toast.success('已创建书源')
        onCreated(created)
        return created
      }
      if (!record || !selected || record.id !== selected.id) return null
      const next = await api.save(selected.id, rawText, record.version)
      const pretty = prettyPrintRawJson(next.json) ?? next.json
      setRecord(next)
      setRawText(pretty)
      setSavedText(pretty)
      setStatus({ message: t('source.saved', '已保存'), isError: false })
      toast.success(t('source.saved', '已保存'))
      onSaved()
      return next
    } catch (error) {
      const msg = error instanceof Error ? error.message : t('source.saveFailed', '保存失败')
      setStatus({ message: msg, isError: true })
      toast.error(msg)
      return null
    } finally {
      setSaving(false)
    }
  }, [isCreating, onCreated, onSaved, rawText, record, saving, selected, t])

  // Ctrl+S / Cmd+S 保存快捷键（模态弹窗或确认框打开时暂停，防止穿透触发保存）
  useEffect(() => {
    if (!selected && !isCreating) return
    const hasOpenModalDialog = () => {
      if (isConfirmDialogOpen()) return true
      for (const dlg of document.querySelectorAll('m-dialog')) {
        if (dlg.shadowRoot?.querySelector('dialog[open]')) return true
      }
      return false
    }
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 's') {
        if (hasOpenModalDialog()) return
        e.preventDefault()
        void save()
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [selected, isCreating, save])

  // 对齐 Android：调试 / 登录 / 设置源变量前若有改动先自动保存
  const ensureSavedThen = async (action: (id: string) => void) => {
    if (isCreating || isDirtyRef.current) {
      const saved = await save()
      if (!saved) return
      action(saved.id)
      return
    }
    if (selected) action(selected.id)
  }

  const handleModeChange = (nextMode: EditorMode) => {
    if (nextMode === mode) return
    if (nextMode === 'form' && !parsed.obj) {
      toast.error(`JSON 语法错误，无法切换到表单：${parsed.error}`)
      setStatus({ message: `JSON 语法错误：${parsed.error}`, isError: true })
      return
    }
    if (nextMode === 'json' && parsed.obj) {
      setRawText(formatSourceJson(parsed.obj))
    }
    setMode(nextMode)
  }

  const handleValidate = async () => {
    await ensureSavedThen(id => {
      void api.validate(id).then(result => {
        const msg = result.valid
          ? (result.warnings.join('；') || t('source.validatePass', '结构校验通过'))
          : result.errors.join('；')
        setStatus({ message: msg, isError: !result.valid })
        if (result.valid) toast.success(msg)
        else toast.error(msg)
      }).catch(error => {
        const msg = error instanceof Error ? error.message : t('source.validateFailed', '校验失败')
        setStatus({ message: msg, isError: true })
      })
    })
  }

  const handleCopyJson = async () => {
    try {
      await navigator.clipboard.writeText(rawText)
      toast.success('已复制书源 JSON')
    } catch {
      toast.error('复制失败')
    }
  }

  const handlePasteJson = async () => {
    try {
      const clip = await navigator.clipboard.readText()
      const check = parseSourceObject(clip)
      if (!check.obj) {
        toast.error(`剪贴板不是有效书源 JSON：${check.error}`)
        return
      }
      const confirmed = await confirmDialog({
        title: '覆盖当前编辑内容',
        message: '确认用剪贴板中的书源 JSON 覆盖当前编辑内容？',
        confirmLabel: '覆盖',
        tone: 'danger',
      })
      if (!confirmed) return
      const nextObj = { ...check.obj }
      if (!isCreating && selected) {
        nextObj.bookSourceUrl = selected.id
      }
      setRawText(formatSourceJson(nextObj))
      setStatus({ message: '已粘贴覆盖，请检查后保存', isError: false })
    } catch {
      toast.error('无法读取剪贴板')
    }
  }

  const handleClearCookie = async () => {
    if (!selected) return
    try {
      await Promise.all([
        api.clearSourceLoginHeader(selected.id),
        api.clearSourceLoginInfo(selected.id),
      ])
      toast.success('已清空登录信息与 Cookie')
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '清空失败')
    }
  }

  const handleDelete = async () => {
    if (!selected) return
    const confirmed = await confirmDialog({
      title: '删除书源',
      message: `确定删除“${selected.name}”？`,
      confirmLabel: '删除',
      tone: 'danger',
    })
    if (!confirmed) return
    try {
      await api.remove(selected.id)
      toast.success(`已删除“${selected.name}”`)
      onDeleted()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '删除失败')
    }
  }

  if (!selected && !isCreating) {
    return (
      <M3EmptyState
        icon={<Icon name="book" size={24} />}
        title={t('source.selectOneSource', '选择书源以编辑')}
        className="m3-sources-empty"
      />
    )
  }

  const currentTabSpec = SOURCE_TABS.find(tab => tab.id === activeTab) ?? SOURCE_TABS[0]
  const primaryFields = currentTabSpec.fields.filter(f => !f.advanced)
  const advancedFields = currentTabSpec.fields.filter(f => f.advanced)
  const advancedFilledCount = advancedFields.filter(f => readFieldValue(sourceObj, f).trim() !== '').length
  const isAdvancedOpen = Boolean(advancedOpen[currentTabSpec.id])

  const enabledFlag = readBoolFlag(sourceObj, 'enabled', true)
  const exploreFlag = readBoolFlag(sourceObj, 'enabledExplore', false)
  const cookieJarFlag = readBoolFlag(sourceObj, 'enabledCookieJar', true)
  const sourceTypeVal = readSourceType(sourceObj)
  const loginCapable = Boolean(selected?.hasLogin || hasLoginConfig(sourceObj))

  const checkKeyWordVal = sourceObj
    ? readFieldValue(sourceObj, { section: 'ruleSearch', key: 'checkKeyWord', label: '' })
    : ''
  const hasExploreRule = Boolean(
    sourceObj && typeof sourceObj.exploreUrl === 'string' && sourceObj.exploreUrl.trim() !== '',
  )
  const variableCommentVal = sourceObj && typeof sourceObj.variableComment === 'string'
    ? sourceObj.variableComment
    : ''

  const renderField = (field: SourceFieldSpec) => {
    const val = readFieldValue(sourceObj, field)
    const isReadonly = Boolean(field.readonlyOnEdit && !isCreating)
    const isCodeOrMulti = field.kind === 'code' || field.kind === 'multiline'
    const fieldKey = `${field.section ?? 'root'}.${field.key}`

    return (
      <div
        key={fieldKey}
        className={`m3-source-field${field.fullWidth ? ' m3-source-field-full' : ''}`}
      >
        {isCodeOrMulti ? (
          <div className="m3-stack m3-gap-1">
            <div className="m3-between m3-gap-1-5">
              <label className="m3-label-sm m3-muted">
                {field.label}
                <span className="m3-mono" style={{ marginLeft: 6, opacity: 0.7 }}>{field.key}</span>
              </label>
              <M3IconButton
                size="sm"
                title="全屏编辑"
                onClick={() => setExpandedField(field)}
              >
                <Icon name="maximize" size={14} />
              </M3IconButton>
            </div>
            <textarea
              className={`m3-code-area${field.kind === 'code' ? '' : ' m3-code-area-text'}`}
              rows={field.rows ?? 3}
              value={val}
              readOnly={isReadonly}
              placeholder={field.placeholder}
              spellCheck={false}
              onChange={e => {
                if (!sourceObj) return
                updateObject(patchFieldValue(sourceObj, field, e.target.value))
              }}
            />
          </div>
        ) : (
          <M3TextField
            label={`${field.label} (${field.key})`}
            value={val}
            readonly={isReadonly}
            required={field.required}
            type={field.kind === 'number' ? 'number' : 'text'}
            placeholder={field.placeholder}
            spellCheck={false}
            endIcon={
              isReadonly && val ? (
                <M3IconButton
                  size="sm"
                  title="复制地址"
                  onClick={e => {
                    e.stopPropagation()
                    void navigator.clipboard.writeText(val).then(() => toast.success('已复制源地址'))
                  }}
                >
                  <Icon name="copy" size={14} />
                </M3IconButton>
              ) : undefined
            }
            onChange={next => {
              if (!sourceObj || isReadonly) return
              updateObject(patchFieldValue(sourceObj, field, next))
            }}
          />
        )}
      </div>
    )
  }

  return (
    <>
      <M3Card variant="outlined" className="m3-source-editor-card">
        <div className="m3-stack">
          {/* 顶部工具栏：标题与更多菜单同行，操作按钮独立成行，避免窄屏出现孤立的更多按钮 */}
          <div className="m3-source-editor-header">
            <div className="m3-source-header-top">
              {onBack && (
                <div className="m3-mobile-only">
                  <M3IconButton size="sm" title="返回列表" onClick={onBack}>
                    <Icon name="arrowLeft" size={18} />
                  </M3IconButton>
                </div>
              )}
              <div className="m3-desktop-only">
                <M3IconButton
                  size="sm"
                  selected={listCollapsed}
                  title={listCollapsed ? '展开书源列表' : '收起书源列表'}
                  onClick={onToggleListCollapsed}
                >
                  <Icon name="panelLeft" size={18} />
                </M3IconButton>
              </div>
              <div className="m3-stack m3-flex-1 m3-gap-0-5">
                <div className="m3-row-wrap m3-gap-1-5">
                  <span className="m3-title-md m3-truncate">{currentName || '未命名书源'}</span>
                  {isDirty && <M3Tag tone="warning" size="xs">未保存</M3Tag>}
                  {!enabledFlag && <M3Tag tone="neutral" size="xs">停用</M3Tag>}
                </div>
                {currentUrl && (
                  <span className="m3-body-xs m3-muted m3-mono m3-truncate">{currentUrl}</span>
                )}
              </div>
              <div className="m3-source-header-more">
                <M3DropdownMenu
                  placement="bottom-end"
                  trigger={
                    <M3IconButton size="sm" title="更多操作" aria-label="更多操作">
                      <Icon name="more" size={18} />
                    </M3IconButton>
                  }
                  items={[
                    {
                      key: 'variable',
                      label: '设置源变量',
                      icon: <Icon name="braces" size={15} />,
                      onClick: () => void ensureSavedThen(() => setShowVariableModal(true)),
                    },
                    {
                      key: 'validate',
                      label: '结构校验',
                      icon: <Icon name="checkCircle" size={15} />,
                      onClick: () => void handleValidate(),
                    },
                    {
                      key: 'copy',
                      label: '复制 JSON',
                      icon: <Icon name="copy" size={15} />,
                      onClick: () => void handleCopyJson(),
                    },
                    {
                      key: 'paste',
                      label: '粘贴覆盖',
                      icon: <Icon name="paste" size={15} />,
                      onClick: () => void handlePasteJson(),
                    },
                    ...(!isCreating && selected
                      ? [
                          {
                            key: 'clear-cookie',
                            label: '清空登录与 Cookie',
                            icon: <Icon name="cookie" size={15} />,
                            onClick: () => void handleClearCookie(),
                          },
                          {
                            key: 'delete',
                            label: '删除书源',
                            icon: <Icon name="trash" size={15} />,
                            danger: true,
                            onClick: () => void handleDelete(),
                          },
                        ]
                      : []),
                  ]}
                />
              </div>
            </div>

            <div className="m3-source-header-actions">
              <M3Segmented
                aria-label="编辑模式"
                size="s"
                value={mode}
                onChange={handleModeChange}
                options={[
                  { value: 'form', label: '表单' },
                  { value: 'json', label: 'JSON' },
                ]}
              />

              <M3Button
                size="sm"
                variant="tonal"
                tone="neutral"
                disabled={loading || saving}
                icon={<Icon name="bug" size={15} />}
                onClick={() => void ensureSavedThen(() => setShowDebugModal(true))}
              >
                调试
              </M3Button>

              {loginCapable && (
                <M3Button
                  size="sm"
                  variant="tonal"
                  disabled={loading || saving}
                  icon={<Icon name="key" size={15} />}
                  onClick={() => {
                    void ensureSavedThen(() => {
                      if (selected) onOpenLogin?.(selected)
                    })
                  }}
                >
                  登录
                </M3Button>
              )}

              <M3Button
                size="sm"
                variant="filled"
                loading={saving}
                disabled={loading}
                icon={<Icon name="save" size={15} />}
                onClick={() => void save()}
              >
                保存
              </M3Button>
            </div>
          </div>

          {status && (
            <M3Alert tone={status.isError ? 'error' : 'success'}>
              {status.message}
            </M3Alert>
          )}

          {loading ? (
            <div className="m3-muted m3-body-sm" style={{ padding: '40px 0', textAlign: 'center' }}>
              加载书源中…
            </div>
          ) : mode === 'form' && sourceObj ? (
            <div className="m3-stack m3-gap-3-5">
              {/* 元开关条（对齐 Android BookSourceEditActivity 顶部） */}
              <div className="m3-source-meta-bar">
                <div className="m3-source-switches">
                  <M3Switch
                    label="启用"
                    checked={enabledFlag}
                    onChange={checked => updateObject(patchTopLevelValue(sourceObj, 'enabled', checked))}
                  />
                  <M3Switch
                    label="发现"
                    checked={exploreFlag}
                    onChange={checked => updateObject(patchTopLevelValue(sourceObj, 'enabledExplore', checked))}
                  />
                  <M3Switch
                    label="CookieJar"
                    checked={cookieJarFlag}
                    onChange={checked => updateObject(patchTopLevelValue(sourceObj, 'enabledCookieJar', checked))}
                  />
                </div>
                <div className="m3-source-type-select">
                  <M3Select
                    aria-label="书源类型"
                    density="compact"
                    value={sourceTypeVal}
                    onChange={next => {
                      const num = Number.parseInt(next, 10)
                      updateObject(patchTopLevelValue(sourceObj, 'bookSourceType', Number.isFinite(num) ? num : 0))
                    }}
                    options={SOURCE_TYPE_OPTIONS}
                  />
                </div>
              </div>

              {/* 6 个规则分栏（对齐 Android） */}
              <M3Tabs
                variant="secondary"
                value={activeTab}
                onChange={next => setActiveTab(next as SourceTabId)}
                tabs={SOURCE_TABS.map(tab => {
                  const filled = countTabFilled(sourceObj, tab)
                  return {
                    value: tab.id,
                    label: filled > 0 ? `${tab.label} (${filled})` : tab.label,
                  }
                })}
              />

              {/* 当前分栏：常用字段 */}
              <div className="m3-source-field-grid">
                {primaryFields.map(renderField)}
              </div>

              {/* 当前分栏：高级字段折叠区 */}
              {advancedFields.length > 0 && (
                <div className="m3-source-advanced">
                  <button
                    type="button"
                    className="m3-source-advanced-toggle"
                    aria-expanded={isAdvancedOpen}
                    onClick={() =>
                      setAdvancedOpen(prev => ({ ...prev, [currentTabSpec.id]: !prev[currentTabSpec.id] }))
                    }
                  >
                    <Icon name={isAdvancedOpen ? 'chevronDown' : 'chevronRight'} size={16} />
                    <span>
                      高级字段 ({advancedFilledCount}/{advancedFields.length})
                    </span>
                  </button>
                  {isAdvancedOpen && (
                    <div className="m3-source-field-grid" style={{ marginTop: 12 }}>
                      {advancedFields.map(renderField)}
                    </div>
                  )}
                </div>
              )}
            </div>
          ) : (
            /* 原始 JSON 源码模式 */
            <div className="m3-stack m3-gap-2">
              <div className="m3-between m3-wrap m3-gap-2">
                <div className="m3-row-wrap m3-gap-1-5">
                  {parsed.error ? (
                    <M3Tag tone="error" size="xs">JSON 语法错误</M3Tag>
                  ) : (
                    <M3Tag tone="success" size="xs">JSON 有效</M3Tag>
                  )}
                  <span className="m3-body-xs m3-muted m3-mono">{rawText.length} 字符</span>
                </div>
                <div className="m3-row m3-gap-1-5">
                  <M3Button size="xs" variant="text" tone="neutral" onClick={() => setJsonWrap(v => !v)}>
                    {jsonWrap ? '关闭换行' : '自动换行'}
                  </M3Button>
                  <M3Button
                    size="xs"
                    variant="outlined"
                    tone="neutral"
                    onClick={() => {
                      const pretty = prettyPrintRawJson(rawText)
                      if (!pretty) {
                        toast.error(parsed.error || 'JSON 语法错误')
                        return
                      }
                      setRawText(pretty)
                      toast.success('已格式化')
                    }}
                  >
                    格式化
                  </M3Button>
                </div>
              </div>

              {parsed.error && <M3Alert tone="error">{parsed.error}</M3Alert>}

              <textarea
                aria-label={t('source.editorAria', '书源 JSON 编辑器')}
                className="m3-code-area m3-code-area-json"
                value={rawText}
                spellCheck={false}
                style={{ whiteSpace: jsonWrap ? 'pre-wrap' : 'pre' }}
                onChange={e => {
                  setRawText(e.target.value)
                  setStatus(null)
                }}
                onKeyDown={e => {
                  if (e.key === 'Tab') {
                    e.preventDefault()
                    const el = e.currentTarget
                    const start = el.selectionStart
                    const end = el.selectionEnd
                    const next = rawText.slice(0, start) + '  ' + rawText.slice(end)
                    setRawText(next)
                    window.requestAnimationFrame(() => {
                      el.selectionStart = el.selectionEnd = start + 2
                    })
                  }
                }}
              />
            </div>
          )}
        </div>
      </M3Card>

      <CodeModal
        field={expandedField}
        value={expandedField ? readFieldValue(sourceObj, expandedField) : ''}
        readonly={Boolean(expandedField?.readonlyOnEdit && !isCreating)}
        onChange={nextVal => {
          if (!sourceObj || !expandedField) return
          updateObject(patchFieldValue(sourceObj, expandedField, nextVal))
        }}
        onClose={() => setExpandedField(null)}
      />

      <SourceDebugModal
        open={showDebugModal}
        sourceId={selected?.id ?? record?.id ?? null}
        sourceName={currentName}
        defaultKeyword={checkKeyWordVal}
        hasExplore={hasExploreRule}
        onClose={() => setShowDebugModal(false)}
        onApplied={onSaved}
      />

      <SourceVariableModal
        open={showVariableModal}
        sourceId={selected?.id ?? record?.id ?? null}
        sourceName={currentName}
        fallbackComment={variableCommentVal}
        onClose={() => setShowVariableModal(false)}
      />
    </>
  )
}
