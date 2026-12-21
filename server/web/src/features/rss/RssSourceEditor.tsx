import { useEffect, useMemo, useState } from 'react'
import { api, type RssSourceDetail } from '../../api'
import { confirmDialog } from '../../ConfirmDialog'
import { Icon } from '../../icons'
import { SourceLoginModal } from '../../SourceLoginModal'
import { toast } from '../../Toast'
import {
  M3Alert,
  M3Button,
  M3Card,
  M3Dialog,
  M3DropdownMenu,
  M3IconButton,
  M3Select,
  M3Switch,
  M3Tabs,
  M3Tag,
  M3TextField,
} from '../../ui/m3'
import { RssDebugModal } from './RssDebugModal'

type Props = {
  detail: RssSourceDetail | null
  creating: boolean
  listCollapsed?: boolean
  onToggleList?: () => void
  onBack?: () => void
  onSaved: (saved: RssSourceDetail) => void
  onDeleted: (id: string) => void
  onRefreshOrder: () => void
  onDirtyChange?: (dirty: boolean) => void
}

type EditorTab = 'basic' | 'list' | 'content' | 'json'

const DEFAULT_TEMPLATE: Record<string, unknown> = {
  sourceName: '',
  sourceUrl: '',
  sourceGroup: '',
  sourceIcon: '',
  enabled: true,
  singleUrl: false,
  type: 0,
  articleStyle: 0,
  enabledCookieJar: true,
  sortUrl: '',
  ruleArticles: '',
  ruleNextPage: '',
  ruleTitle: '',
  rulePubDate: '',
  ruleDescription: '',
  ruleImage: '',
  ruleLink: '',
  ruleContent: '',
  enableJs: true,
  loadWithBaseUrl: true,
  customOrder: 0,
}

function parseObject(jsonText: string): Record<string, unknown> | null {
  try {
    const parsed = JSON.parse(jsonText) as unknown
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      return parsed as Record<string, unknown>
    }
    return null
  } catch {
    return null
  }
}

export function RssSourceEditor({
  detail,
  creating,
  listCollapsed = false,
  onToggleList,
  onBack,
  onSaved,
  onDeleted,
  onRefreshOrder,
  onDirtyChange,
}: Props) {
  const initialJson = useMemo(() => {
    if (creating) return JSON.stringify(DEFAULT_TEMPLATE, null, 2)
    if (!detail?.json) return '{}'
    try {
      return JSON.stringify(JSON.parse(detail.json), null, 2)
    } catch {
      return detail.json
    }
  }, [creating, detail?.json])

  const [tab, setTab] = useState<EditorTab>('basic')
  const [jsonText, setJsonText] = useState(initialJson)
  const [dirty, setDirty] = useState(false)
  const [saving, setSaving] = useState(false)
  const [validating, setValidating] = useState(false)
  const [validationMsg, setValidationMsg] = useState<{ ok: boolean; text: string } | null>(null)
  const [loginOpen, setLoginOpen] = useState(false)
  const [debugOpen, setDebugOpen] = useState(false)
  const [varOpen, setVarOpen] = useState(false)
  const [varText, setVarText] = useState('')
  const [varComment, setVarComment] = useState<string | null>(null)
  const [varBusy, setVarBusy] = useState(false)

  useEffect(() => {
    setJsonText(initialJson)
    setDirty(false)
    setValidationMsg(null)
    onDirtyChange?.(false)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [detail?.id, detail?.version, creating])

  const parsedObj = useMemo(() => parseObject(jsonText), [jsonText])

  const updateJson = (next: string) => {
    setJsonText(next)
    setDirty(true)
    onDirtyChange?.(true)
  }

  const setField = (key: string, value: unknown) => {
    const base = parseObject(jsonText) ?? { ...DEFAULT_TEMPLATE }
    const next = { ...base }
    if (value === '' || value === undefined || value === null) {
      delete next[key]
    } else {
      next[key] = value
    }
    updateJson(JSON.stringify(next, null, 2))
  }

  const getStr = (key: string, altKey?: string): string => {
    if (!parsedObj) return ''
    const v = parsedObj[key] ?? (altKey ? parsedObj[altKey] : undefined)
    return typeof v === 'string' ? v : v !== undefined && v !== null ? String(v) : ''
  }

  const getBool = (key: string, fallback = false): boolean => {
    if (!parsedObj) return fallback
    const v = parsedObj[key]
    return typeof v === 'boolean' ? v : fallback
  }

  const getIntStr = (key: string, fallback: number): string => {
    if (!parsedObj) return String(fallback)
    const v = parsedObj[key]
    const n = typeof v === 'number' ? v : Number(v)
    return Number.isFinite(n) ? String(Math.trunc(n)) : String(fallback)
  }

  const handleValidate = async () => {
    setValidating(true)
    try {
      const res = await api.validateRssSource(jsonText)
      if (res.valid) {
        setValidationMsg({ ok: true, text: '格式校验通过' })
        toast.success('订阅源格式校验通过')
      } else {
        const msg = res.errors.join('；') || '校验失败'
        setValidationMsg({ ok: false, text: msg })
        toast.error(msg)
      }
    } catch (err) {
      const msg = err instanceof Error ? err.message : '校验失败'
      setValidationMsg({ ok: false, text: msg })
      toast.error(msg)
    } finally {
      setValidating(false)
    }
  }

  const handleFormatJson = () => {
    const obj = parseObject(jsonText)
    if (!obj) {
      toast.error('当前 JSON 语法无效，无法格式化')
      return
    }
    updateJson(JSON.stringify(obj, null, 2))
  }

  const handleSave = async () => {
    setSaving(true)
    try {
      const saved = creating || !detail
        ? await api.createRssSource(jsonText)
        : await api.updateRssSource(detail.id, jsonText, detail.version)
      setDirty(false)
      onDirtyChange?.(false)
      setValidationMsg(null)
      toast.success(creating ? '已新建订阅源' : '已保存订阅源')
      onSaved(saved)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '保存失败')
    } finally {
      setSaving(false)
    }
  }

  const handleDelete = async () => {
    if (!detail) return
    const confirmed = await confirmDialog({
      title: '删除订阅源',
      message: `确定删除订阅源「${detail.sourceName}」吗？关联的文章缓存也会清理（收藏记录保留）。`,
      confirmLabel: '删除',
      tone: 'danger',
    })
    if (!confirmed) return
    try {
      await api.deleteRssSource(detail.id)
      toast.success('已删除订阅源')
      onDeleted(detail.id)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '删除失败')
    }
  }

  const handleMoveOrder = async (direction: 'top' | 'bottom') => {
    if (!detail) return
    try {
      if (direction === 'top') await api.topRssSource(detail.id)
      else await api.bottomRssSource(detail.id)
      toast.success(direction === 'top' ? '已置顶' : '已置底')
      onRefreshOrder()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '排序操作失败')
    }
  }

  const openVariableDialog = async () => {
    if (!detail) return
    setVarOpen(true)
    setVarBusy(true)
    try {
      const resp = await api.getRssVariable(detail.id)
      setVarText(resp.variable ?? '')
      setVarComment(resp.comment ?? null)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '读取源变量失败')
    } finally {
      setVarBusy(false)
    }
  }

  const saveVariable = async () => {
    if (!detail) return
    setVarBusy(true)
    try {
      await api.saveRssVariable(detail.id, varText.trim() ? varText : null)
      toast.success('已保存订阅源变量')
      setVarOpen(false)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '保存失败')
    } finally {
      setVarBusy(false)
    }
  }

  const title = creating ? '新建订阅源' : (getStr('sourceName') || detail?.sourceName || '未命名订阅源')

  return (
    <M3Card variant="outlined" className="m3-source-editor-card">
      <div className="m3-stack m3-gap-3-5">
        <div className="m3-source-editor-header">
          <div className="m3-row m3-flex-1">
            {onBack && (
              <M3IconButton size="sm" className="m3-mobile-only" aria-label="返回列表" onClick={onBack}>
                <Icon name="arrowLeft" size={18} />
              </M3IconButton>
            )}
            {onToggleList && (
              <M3IconButton
                size="sm"
                className="m3-desktop-only"
                title={listCollapsed ? '展开订阅源列表' : '收起订阅源列表'}
                aria-label={listCollapsed ? '展开订阅源列表' : '收起订阅源列表'}
                onClick={onToggleList}
              >
                <Icon name="panelLeft" size={17} />
              </M3IconButton>
            )}
            <div className="m3-stack m3-flex-1 m3-gap-0-5">
              <div className="m3-row m3-wrap m3-gap-1-5">
                <span className="m3-title-md m3-truncate">{title}</span>
                {dirty && <M3Tag tone="warning">未保存</M3Tag>}
                {detail && <M3Tag tone={detail.enabled ? 'success' : 'neutral'}>{detail.enabled ? '已启用' : '已禁用'}</M3Tag>}
                {detail?.singleUrl && <M3Tag tone="primary">单源模式</M3Tag>}
              </div>
              {detail && (
                <span className="m3-body-xs m3-muted m3-mono m3-truncate">{detail.sourceUrl}</span>
              )}
            </div>
          </div>

          <div className="m3-row m3-wrap m3-gap-1-5">
            <M3Button
              size="xs"
              variant="outlined"
              tone="neutral"
              loading={validating}
              icon={<Icon name="check" size={14} />}
              onClick={() => void handleValidate()}
            >
              校验
            </M3Button>
            {!creating && detail && (
              <>
                <M3Button
                  size="xs"
                  variant="outlined"
                  tone="neutral"
                  icon={<Icon name="bug" size={14} />}
                  onClick={() => setDebugOpen(true)}
                >
                  调试
                </M3Button>
                <M3Button
                  size="xs"
                  variant="outlined"
                  tone="neutral"
                  icon={<Icon name="key" size={14} />}
                  onClick={() => setLoginOpen(true)}
                >
                  登录
                </M3Button>
                <M3DropdownMenu
                  trigger={
                    <M3IconButton size="sm" aria-label="更多操作">
                      <Icon name="more" size={18} />
                    </M3IconButton>
                  }
                  items={[
                    { key: 'var', label: '源变量 (variable)', icon: <Icon name="braces" size={15} />, onClick: () => void openVariableDialog() },
                    { key: 'top', label: '置顶排序', icon: <Icon name="arrowUp" size={15} />, onClick: () => void handleMoveOrder('top') },
                    { key: 'bottom', label: '置底排序', icon: <Icon name="arrowDown" size={15} />, onClick: () => void handleMoveOrder('bottom') },
                    { key: 'delete', label: '删除订阅源', icon: <Icon name="trash" size={15} />, danger: true, dividerBefore: true, onClick: () => void handleDelete() },
                  ]}
                />
              </>
            )}
            <M3Button
              size="xs"
              variant="filled"
              loading={saving}
              icon={<Icon name="save" size={14} />}
              onClick={() => void handleSave()}
            >
              保存
            </M3Button>
          </div>
        </div>

        {validationMsg && (
          <M3Alert tone={validationMsg.ok ? 'success' : 'error'}>
            {validationMsg.text}
          </M3Alert>
        )}

        <M3Tabs
          value={tab}
          onChange={val => setTab((val as EditorTab) || 'basic')}
          tabs={[
            { value: 'basic', label: '基本设置' },
            { value: 'list', label: '分类与列表规则' },
            { value: 'content', label: '正文、样式与登录' },
            { value: 'json', label: 'JSON 原文' },
          ]}
        />

        {!parsedObj && tab !== 'json' && (
          <M3Alert tone="warning" icon={<Icon name="alert" size={18} />}>
            当前 JSON 原文无法解析，请切换到“JSON 原文”修复语法后再切回表单模式。
          </M3Alert>
        )}

        {tab === 'basic' && parsedObj && (
          <div className="m3-stack">
            <div className="m3-source-field-grid">
              <M3TextField label="订阅源名称 (sourceName)" value={getStr('sourceName')} onChange={v => setField('sourceName', v)} required />
              <M3TextField label="订阅源地址 / 唯一键 (sourceUrl)" value={getStr('sourceUrl')} onChange={v => setField('sourceUrl', v)} required />
              <M3TextField label="分组 (sourceGroup)" value={getStr('sourceGroup', 'group')} onChange={v => setField('sourceGroup', v)} placeholder="多个分组可用逗号分隔" />
              <M3TextField label="图标地址 (sourceIcon)" value={getStr('sourceIcon')} onChange={v => setField('sourceIcon', v)} />
              <M3Select
                label="订阅类型 (type)"
                value={getIntStr('type', 0)}
                onChange={v => setField('type', Number(v))}
                options={[
                  { value: '0', label: '0 · 文章列表' },
                  { value: '1', label: '1 · 图片看图' },
                  { value: '2', label: '2 · 视频流' },
                ]}
              />
              <M3Select
                label="列表卡片样式 (articleStyle)"
                value={getIntStr('articleStyle', 0)}
                onChange={v => setField('articleStyle', Number(v))}
                options={[
                  { value: '0', label: '0 · 默认紧凑图左' },
                  { value: '1', label: '1 · 大图卡片' },
                  { value: '2', label: '2 · 双列瀑布' },
                  { value: '3', label: '3 · 纯文字列表' },
                  { value: '4', label: '4 · 右侧缩略图' },
                ]}
              />
              <M3TextField label="并发限制 (concurrentRate)" value={getStr('concurrentRate')} onChange={v => setField('concurrentRate', v)} placeholder="例如 1000 或 1/2000" />
              <M3TextField label="排序序号 (customOrder)" type="number" value={getIntStr('customOrder', 0)} onChange={v => setField('customOrder', Number(v) || 0)} />
            </div>

            <div className="m3-row-wrap" style={{ gap: 18, paddingTop: 4 }}>
              <label className="m3-row">
                <M3Switch checked={getBool('enabled', true)} aria-label="启用订阅源" onChange={checked => setField('enabled', checked)} />
                <span className="m3-body-sm">启用订阅源</span>
              </label>
              <label className="m3-row">
                <M3Switch checked={getBool('singleUrl', false)} aria-label="单 URL 入口 (singleUrl)" onChange={checked => setField('singleUrl', checked)} />
                <span className="m3-body-sm">单 URL 入口 (singleUrl)</span>
              </label>
              <label className="m3-row">
                <M3Switch checked={getBool('enabledCookieJar', true)} aria-label="自动 CookieJar" onChange={checked => setField('enabledCookieJar', checked)} />
                <span className="m3-body-sm">自动 CookieJar</span>
              </label>
            </div>

            <M3TextField
              label="注释说明 (sourceComment)"
              rows={2}
              autosize
              value={getStr('sourceComment')}
              onChange={v => setField('sourceComment', v)}
            />
          </div>
        )}

        {tab === 'list' && parsedObj && (
          <div className="m3-stack">
            <M3TextField
              label="分类地址 / 动态 JS (sortUrl)"
              rows={3}
              autosize
              value={getStr('sortUrl')}
              onChange={v => setField('sortUrl', v)}
              placeholder="每行一个 名称::URL 或支持 @js: / <js>..."
            />
            <div className="m3-source-field-grid">
              <M3TextField label="文章列表规则 (ruleArticles)" value={getStr('ruleArticles')} onChange={v => setField('ruleArticles', v)} placeholder="留空走内置 RSS/Atom XML 解析" />
              <M3TextField label="下一页规则 (ruleNextPage)" value={getStr('ruleNextPage')} onChange={v => setField('ruleNextPage', v)} />
              <M3TextField label="标题规则 (ruleTitle)" value={getStr('ruleTitle')} onChange={v => setField('ruleTitle', v)} />
              <M3TextField label="发布日期规则 (rulePubDate)" value={getStr('rulePubDate')} onChange={v => setField('rulePubDate', v)} />
              <M3TextField label="摘要规则 (ruleDescription)" value={getStr('ruleDescription')} onChange={v => setField('ruleDescription', v)} />
              <M3TextField label="封面图规则 (ruleImage)" value={getStr('ruleImage')} onChange={v => setField('ruleImage', v)} />
              <M3TextField label="文章链接规则 (ruleLink)" value={getStr('ruleLink')} onChange={v => setField('ruleLink', v)} />
              <M3TextField label="图片解密 JS (coverDecodeJs)" value={getStr('coverDecodeJs')} onChange={v => setField('coverDecodeJs', v)} />
              <M3TextField label="搜索地址 (searchUrl)" value={getStr('searchUrl')} onChange={v => setField('searchUrl', v)} />
              <M3TextField label="搜索结果规则 (ruleSearch)" value={getStr('ruleSearch')} onChange={v => setField('ruleSearch', v)} />
            </div>
          </div>
        )}

        {tab === 'content' && parsedObj && (
          <div className="m3-stack">
            <M3TextField label="正文规则 (ruleContent)" rows={3} autosize value={getStr('ruleContent')} onChange={v => setField('ruleContent', v)} />
            <div className="m3-source-field-grid">
              <M3TextField label="自定义样式 CSS (style)" rows={2} autosize value={getStr('style')} onChange={v => setField('style', v)} />
              <M3TextField label="请求头 (header)" rows={2} autosize value={getStr('header')} onChange={v => setField('header', v)} />
              <M3TextField label="正文白名单 (contentWhitelist)" value={getStr('contentWhitelist')} onChange={v => setField('contentWhitelist', v)} />
              <M3TextField label="正文黑名单 (contentBlacklist)" value={getStr('contentBlacklist')} onChange={v => setField('contentBlacklist', v)} />
              <M3TextField label="登录地址 (loginUrl)" value={getStr('loginUrl')} onChange={v => setField('loginUrl', v)} />
              <M3TextField label="变量说明 (variableComment)" value={getStr('variableComment')} onChange={v => setField('variableComment', v)} />
            </div>
            <M3TextField label="登录 UI JSON (loginUi)" rows={3} autosize value={getStr('loginUi')} onChange={v => setField('loginUi', v)} />
            <M3TextField label="登录检测 JS (loginCheckJs)" rows={2} autosize value={getStr('loginCheckJs')} onChange={v => setField('loginCheckJs', v)} />
            <M3TextField label="公共 JS 库 (jsLib)" rows={2} autosize value={getStr('jsLib')} onChange={v => setField('jsLib', v)} />
            <div className="m3-row-wrap" style={{ gap: 18 }}>
              <label className="m3-row">
                <M3Switch checked={getBool('enableJs', true)} aria-label="页面启用 JS" onChange={checked => setField('enableJs', checked)} />
                <span className="m3-body-sm">页面启用 JS (enableJs，WebUI 阅读器将按沙盒安全策略降级)</span>
              </label>
              <label className="m3-row">
                <M3Switch checked={getBool('loadWithBaseUrl', true)} aria-label="loadWithBaseUrl" onChange={checked => setField('loadWithBaseUrl', checked)} />
                <span className="m3-body-sm">loadWithBaseUrl</span>
              </label>
            </div>
          </div>
        )}

        {tab === 'json' && (
          <div className="m3-stack m3-gap-2">
            <div className="m3-between">
              <span className="m3-body-xs m3-muted">完整 Android RssSource JSON（保留所有自定义扩展字段）</span>
              <M3Button size="xs" variant="outlined" tone="neutral" onClick={handleFormatJson}>
                格式化 JSON
              </M3Button>
            </div>
            <textarea
              className="m3-rss-json-textarea m3-mono"
              value={jsonText}
              onChange={e => updateJson(e.target.value)}
              spellCheck={false}
            />
          </div>
        )}
      </div>

      {loginOpen && detail && (
        <SourceLoginModal
          mode="rss"
          sourceId={detail.id}
          sourceName={detail.sourceName}
          onClose={() => setLoginOpen(false)}
          onToast={(msg, type) => {
            if (type === 'error') toast.error(msg)
            else if (type === 'success') toast.success(msg)
            else toast.info(msg)
          }}
        />
      )}

      {debugOpen && detail && (
        <RssDebugModal
          sourceId={detail.id}
          sourceName={detail.sourceName}
          onClose={() => setDebugOpen(false)}
        />
      )}

      {varOpen && detail && (
        <M3Dialog
          open
          onClose={() => setVarOpen(false)}
          size="md"
          zIndex={2650}
          headline={`订阅源变量 · ${detail.sourceName}`}
          actions={
            <>
              <M3Button variant="outlined" tone="neutral" onClick={() => setVarOpen(false)}>
                取消
              </M3Button>
              <M3Button variant="filled" loading={varBusy} onClick={() => void saveVariable()}>
                保存变量
              </M3Button>
            </>
          }
        >
          <div className="m3-stack m3-gap-2-5">
            {varComment && <M3Alert tone="info">{varComment}</M3Alert>}
            <M3TextField
              label="sourceVariable 内容"
              rows={5}
              autosize
              value={varText}
              onChange={setVarText}
            />
          </div>
        </M3Dialog>
      )}
    </M3Card>
  )
}
