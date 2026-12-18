import React, { useCallback, useEffect, useRef, useState } from 'react'
import { api, SourceLoginUiItem, SourceLoginUiResponse } from './api'
import type { SourceLoginBookRefresh, SourceLoginContext } from './api'
import { Icon } from './icons'
import { NetworkImportModal } from './NetworkImportModal'
import { isInlineBrowserTarget } from './sourceSettingsResult'
import { SourceWebViewModal } from './SourceWebViewModal'
import {
  M3Alert,
  M3Button,
  M3Dialog,
  M3DropdownMenu,
  M3IconButton,
  M3Select,
  M3Spinner,
  M3TextField,
} from './ui/m3'

const isBrowserCancellation = (error?: string) =>
  Boolean(error && /(浏览器.*取消|取消.*浏览器)/.test(error))

const isFailureMessage = (message: string) =>
  /(失败|错误|无法|未获取|未登录|已失效|请先登录|取消)/.test(message)

const isHttpUrl = (val?: string | null) =>
  Boolean(val && /^https?:\/\//i.test(val.trim()))

function mapAlignSelf(value?: string): React.CSSProperties['alignSelf'] {
  switch (value) {
    case 'flex_start': return 'flex-start'
    case 'flex_end': return 'flex-end'
    case 'center': return 'center'
    case 'baseline': return 'baseline'
    case 'stretch': return 'stretch'
    default: return 'auto'
  }
}

function mapJustifyContent(value?: string): React.CSSProperties['justifyContent'] {
  switch (value) {
    case 'flex_start': return 'flex-start'
    case 'flex_end': return 'flex-end'
    default: return 'center'
  }
}

function getItemFlexStyle(item: SourceLoginUiItem, type: string): React.CSSProperties {
  const style = item.style
  const basisPercent = style?.layout_flexBasisPercent ?? -1
  const flexGrow = style?.layout_flexGrow ?? 0
  const flexShrink = style?.layout_flexShrink ?? 1
  const alignSelf = mapAlignSelf(style?.layout_alignSelf)

  if (basisPercent >= 0) {
    const clampedPct = Math.min(100, Math.max(0, basisPercent * 100))
    return {
      flexGrow,
      flexShrink,
      flexBasis: `${clampedPct}%`,
      alignSelf,
    }
  }

  // 对齐 Android：text/password 为 match_parent，button/toggle/select 为 wrap_content
  if (type === 'text' || type === 'password' || type === 'label' || type === 'textlabel') {
    return {
      flexGrow: flexGrow || 1,
      flexShrink,
      flexBasis: '100%',
      alignSelf,
    }
  }

  return {
    flexGrow,
    flexShrink,
    flexBasis: 'auto',
    alignSelf,
  }
}

function buildInitialFormData(
  items: SourceLoginUiItem[],
  savedInfo: Record<string, string> | undefined,
): Record<string, string> {
  const next: Record<string, string> = { ...(savedInfo || {}) }
  for (const item of items) {
    const key = item.key || item.name
    if (!key) continue
    const type = (item.type || 'text').toLowerCase()
    if (type === 'button') continue

    const existing = next[key]
    if (existing !== undefined && existing !== '') continue

    if (type === 'toggle' || type === 'select' || type === 'dropdown') {
      const chars = (item.chars ?? []).filter((c): c is string => c !== null)
      const options = chars.length > 0 ? chars : (item.options ?? [])
      const fallback = item.default || options[0] || ''
      next[key] = fallback
    } else if (item.default !== undefined && item.default !== null && existing === undefined) {
      next[key] = item.default
    }
  }
  return next
}

interface SourceLoginModalProps {
  sourceId: string
  sourceName?: string
  context?: SourceLoginContext
  onBookRefresh?: (refresh: SourceLoginBookRefresh, context: SourceLoginContext) => void
  onClose: () => void
  onToast: (message: string, type?: 'info' | 'success' | 'error') => void
}

export const SourceLoginModal: React.FC<SourceLoginModalProps> = ({
  sourceId,
  sourceName,
  context,
  onBookRefresh,
  onClose,
  onToast,
}) => {
  const [loading, setLoading] = useState(true)
  const [executing, setExecuting] = useState(false)
  const [executingKey, setExecutingKey] = useState<string | null>(null)
  const [uiResponse, setUiResponse] = useState<SourceLoginUiResponse | null>(null)
  const [formData, setFormData] = useState<Record<string, string>>({})
  const [headerEditOpen, setHeaderEditOpen] = useState(false)
  const [headerEditText, setHeaderEditText] = useState('')
  const [cookieModalOpen, setCookieModalOpen] = useState(false)
  const [cookieInputText, setCookieInputText] = useState('')
  const [webViewOpen, setWebViewOpen] = useState(false)
  const [webViewStartUrl, setWebViewStartUrl] = useState<string | undefined>(undefined)
  const [networkImportUrl, setNetworkImportUrl] = useState<string | null>(null)

  const activeRef = useRef(false)
  const formDataRef = useRef<Record<string, string>>({})
  formDataRef.current = formData
  const hasChangeRef = useRef(false)
  const okClosedRef = useRef(false)
  const debounceTimersRef = useRef<Map<string, number>>(new Map())
  const pressTimersRef = useRef<Map<string, { downAt: number; firedLong: boolean; timer: number }>>(new Map())

  const clearAllTimers = useCallback(() => {
    debounceTimersRef.current.forEach(id => window.clearTimeout(id))
    debounceTimersRef.current.clear()
    pressTimersRef.current.forEach(entry => window.clearTimeout(entry.timer))
    pressTimersRef.current.clear()
  }, [])

  const loadLoginUi = useCallback(async () => {
    try {
      setLoading(true)
      const res = await api.getSourceLoginUi(sourceId)
      if (!activeRef.current) return
      setUiResponse(res)
      setHeaderEditText(res.loginHeader || '')
      const initialData = buildInitialFormData(res.loginUi, res.loginInfo)
      setFormData(initialData)
      formDataRef.current = initialData
    } catch (err: unknown) {
      if (!activeRef.current) return
      onToast(err instanceof Error ? err.message : '获取登录界面失败', 'error')
    } finally {
      if (activeRef.current) setLoading(false)
    }
  }, [sourceId, onToast])

  useEffect(() => {
    activeRef.current = true
    void loadLoginUi()
    return () => {
      activeRef.current = false
      clearAllTimers()
    }
  }, [loadLoginUi, clearAllTimers])

  // 对齐 Android onDismiss：未点确定但修改过输入/toggle/select 时自动持久化 loginInfo
  const handleClose = useCallback(() => {
    clearAllTimers()
    if (!okClosedRef.current && hasChangeRef.current) {
      const latest = formDataRef.current
      if (Object.keys(latest).length > 0) {
        void api.saveSourceLoginInfo(sourceId, latest).catch(() => undefined)
      }
    }
    onClose()
  }, [clearAllTimers, onClose, sourceId])

  const openBuiltInBrowser = useCallback((url?: string) => {
    setWebViewStartUrl(url)
    setWebViewOpen(true)
  }, [])

  const executeAction = useCallback(async (
    action: string,
    isLongClick = false,
    overrideData?: Record<string, string>,
  ) => {
    const payload = overrideData ?? formDataRef.current
    const result = await api.executeSourceLoginAction(sourceId, action, payload, isLongClick, context)
    if (activeRef.current && result.bookRefresh && context) {
      onBookRefresh?.(result.bookRefresh, context)
      result.bookRefresh.errors?.forEach(error => onToast(error, 'error'))
    }
    return result
  }, [sourceId, context, onBookRefresh, onToast])

  const handleAction = useCallback(async (
    actionCode?: string | null,
    isLongClick = false,
    overrideData?: Record<string, string>,
    actionId?: string,
    useBuiltInForUrl = false,
  ) => {
    if (actionCode === undefined || actionCode === null) return
    const trimmed = actionCode.trim()
    if (!trimmed) return

    if (isHttpUrl(trimmed)) {
      if (useBuiltInForUrl) {
        openBuiltInBrowser(trimmed)
      } else {
        window.open(trimmed, '_blank', 'noopener,noreferrer')
      }
      return
    }

    try {
      setExecuting(true)
      setExecutingKey(actionId ?? trimmed)
      const res = await executeAction(actionCode, isLongClick, overrideData)
      if (!activeRef.current) return

      if (res.error) {
        if (isBrowserCancellation(res.error)) onToast(res.error, 'info')
        else onToast(`书源脚本执行失败：${res.error}`, 'error')
      } else if (res.toastMessages && res.toastMessages.length > 0) {
        res.toastMessages.forEach(msg => onToast(msg, res.success && !isFailureMessage(msg) ? 'success' : 'error'))
      }

      if (res.openUrl) {
        if (isInlineBrowserTarget(res.openUrl) || isHttpUrl(res.openUrl)) {
          openBuiltInBrowser(res.openUrl)
        } else {
          window.open(res.openUrl, '_blank', 'noopener,noreferrer')
        }
      }
      if (res.copyText) {
        await navigator.clipboard.writeText(res.copyText).catch(() => undefined)
        onToast(`已复制到剪贴板: ${res.copyText}`, 'info')
      }
      if (res.updatedLoginInfo) {
        const merged = { ...formDataRef.current, ...res.updatedLoginInfo }
        formDataRef.current = merged
        setFormData(merged)
      }
      if (res.reRenderUi) {
        await loadLoginUi()
      }
    } catch (err: unknown) {
      if (!activeRef.current) return
      onToast(err instanceof Error ? err.message : '执行操作失败', 'error')
    } finally {
      if (activeRef.current) {
        setExecuting(false)
        setExecutingKey(null)
      }
    }
  }, [executeAction, loadLoginUi, onToast, openBuiltInBrowser])

  // 对齐 Android menu_ok：保存 loginInfo 后调用无参 login()，成功无弹窗/刷新需求则关闭
  const handleSaveAndLogin = async () => {
    clearAllTimers()
    const latest = formDataRef.current
    try {
      setExecuting(true)
      setExecutingKey('__login__')
      await api.saveSourceLoginInfo(sourceId, latest)
      hasChangeRef.current = false
      const res = await executeAction('login', false, latest)
      if (!activeRef.current) return

      if (res.error) {
        if (isBrowserCancellation(res.error)) onToast(res.error, 'info')
        else onToast(`登录出错：${res.error}`, 'error')
        return
      }
      if (res.toastMessages && res.toastMessages.length > 0) {
        res.toastMessages.forEach(msg => onToast(msg, res.success && !isFailureMessage(msg) ? 'success' : 'error'))
      } else {
        onToast('登录成功', 'success')
      }
      if (res.copyText) {
        await navigator.clipboard.writeText(res.copyText).catch(() => undefined)
      }
      if (res.updatedLoginInfo) {
        const merged = { ...formDataRef.current, ...res.updatedLoginInfo }
        formDataRef.current = merged
        setFormData(merged)
      }
      if (res.openUrl) {
        openBuiltInBrowser(res.openUrl)
        return
      }
      if (res.reRenderUi) {
        await loadLoginUi()
        return
      }
      if (res.success && !res.bookRefresh?.errors?.length) {
        okClosedRef.current = true
        onClose()
      }
    } catch (err: unknown) {
      if (!activeRef.current) return
      onToast(err instanceof Error ? err.message : '保存或登录失败', 'error')
    } finally {
      if (activeRef.current) {
        setExecuting(false)
        setExecutingKey(null)
      }
    }
  }

  const updateField = (key: string, nextVal: string, action?: string | null, debounceMs = 0) => {
    const nextData = { ...formDataRef.current, [key]: nextVal }
    formDataRef.current = nextData
    hasChangeRef.current = true
    setFormData(nextData)

    if (!action) return
    if (debounceMs > 0) {
      const prevTimer = debounceTimersRef.current.get(key)
      if (prevTimer) window.clearTimeout(prevTimer)
      const timerId = window.setTimeout(() => {
        debounceTimersRef.current.delete(key)
        void handleAction(action, false, formDataRef.current, `input:${key}`)
      }, debounceMs)
      debounceTimersRef.current.set(key, timerId)
    } else {
      void handleAction(action, false, nextData, `field:${key}`)
    }
  }

  const handleTogglePress = (item: SourceLoginUiItem, key: string, actionId: string, isLongClick: boolean) => {
    const chars = (item.chars ?? []).filter((c): c is string => c !== null)
    const effectiveChars = chars.length > 0 ? chars : ['✓', '✗']
    const current = formDataRef.current[key] || item.default || effectiveChars[0] || ''
    const idx = effectiveChars.indexOf(current)
    const nextChar = effectiveChars[(idx + 1) % effectiveChars.length] ?? ''

    const nextData = { ...formDataRef.current, [key]: nextChar }
    formDataRef.current = nextData
    hasChangeRef.current = true
    setFormData(nextData)

    if (item.action) {
      void handleAction(item.action, isLongClick, nextData, actionId)
    }
  }

  // 对齐 Android 666ms 长按检测（同时兼容桌面右键触发 isLongClick）
  const bindPressHandlers = (id: string, onTrigger: (isLongClick: boolean) => void) => ({
    onPointerDown: (e: React.PointerEvent<HTMLButtonElement>) => {
      if (e.button !== 0 || executing) return
      const existing = pressTimersRef.current.get(id)
      if (existing) window.clearTimeout(existing.timer)
      const entry = {
        downAt: Date.now(),
        firedLong: false,
        timer: window.setTimeout(() => {
          entry.firedLong = true
          pressTimersRef.current.delete(id)
          onTrigger(true)
        }, 666),
      }
      pressTimersRef.current.set(id, entry)
    },
    onPointerUp: (e: React.PointerEvent<HTMLButtonElement>) => {
      if (e.button !== 0) return
      const entry = pressTimersRef.current.get(id)
      if (!entry) return
      window.clearTimeout(entry.timer)
      pressTimersRef.current.delete(id)
      if (!entry.firedLong && !executing) {
        onTrigger(false)
      }
    },
    onPointerLeave: () => {
      const entry = pressTimersRef.current.get(id)
      if (!entry) return
      window.clearTimeout(entry.timer)
      pressTimersRef.current.delete(id)
    },
    onPointerCancel: () => {
      const entry = pressTimersRef.current.get(id)
      if (!entry) return
      window.clearTimeout(entry.timer)
      pressTimersRef.current.delete(id)
    },
    onContextMenu: (e: React.MouseEvent<HTMLButtonElement>) => {
      e.preventDefault()
      const entry = pressTimersRef.current.get(id)
      if (entry) {
        window.clearTimeout(entry.timer)
        pressTimersRef.current.delete(id)
      }
      if (!executing) onTrigger(true)
    },
    onKeyDown: (e: React.KeyboardEvent<HTMLButtonElement>) => {
      if ((e.key === 'Enter' || e.key === ' ') && !executing) {
        e.preventDefault()
        onTrigger(false)
      }
    },
  })

  const handleCopyLoginHeader = async () => {
    const header = uiResponse?.loginHeader
    if (!header) {
      onToast('当前书源无登录头', 'info')
      return
    }
    await navigator.clipboard.writeText(header)
    onToast('登录头已复制', 'success')
  }

  const handleSaveHeader = async () => {
    try {
      setExecuting(true)
      await api.saveSourceLoginHeader(sourceId, headerEditText.trim())
      onToast('登录头已保存', 'success')
      setHeaderEditOpen(false)
      await loadLoginUi()
    } catch (err: unknown) {
      onToast(err instanceof Error ? err.message : '保存登录头失败', 'error')
    } finally {
      setExecuting(false)
    }
  }

  const handleSaveCookie = async () => {
    if (!cookieInputText.trim()) {
      onToast('请输入 Cookie 内容', 'error')
      return
    }
    try {
      setExecuting(true)
      await api.saveSourceCookie(sourceId, cookieInputText.trim())
      onToast('Cookie 已保存', 'success')
      setCookieModalOpen(false)
      setCookieInputText('')
      await loadLoginUi()
    } catch (err: unknown) {
      onToast(err instanceof Error ? err.message : '保存 Cookie 失败', 'error')
    } finally {
      setExecuting(false)
    }
  }

  const handleDeleteLoginHeader = async () => {
    if (!confirm('确定删除此书源保存的登录头吗？')) return
    try {
      await api.clearSourceLoginHeader(sourceId)
      onToast('登录头已删除', 'success')
      void loadLoginUi()
    } catch (err: unknown) {
      onToast(err instanceof Error ? err.message : '删除登录头失败', 'error')
    }
  }

  const handleClearLoginInfo = async () => {
    if (!confirm('确定清空此书源的所有登录输入信息吗？')) return
    try {
      await api.clearSourceLoginInfo(sourceId)
      hasChangeRef.current = false
      const resetData = uiResponse ? buildInitialFormData(uiResponse.loginUi, {}) : {}
      formDataRef.current = resetData
      setFormData(resetData)
      onToast('登录信息已清空', 'success')
    } catch (err: unknown) {
      onToast(err instanceof Error ? err.message : '清空登录信息失败', 'error')
    }
  }

  const isUrlLoginSource = isHttpUrl(uiResponse?.loginUrl)
  const isSyntheticUrlOnly = Boolean(
    isUrlLoginSource
    && uiResponse?.loginUi.length === 1
    && uiResponse.loginUi[0].type === 'button'
    && uiResponse.loginUi[0].action === uiResponse.loginUrl,
  )

  const renderControl = (item: SourceLoginUiItem, index: number) => {
    const key = item.key || item.name
    const displayName = item.viewName ?? item.name
    const type = (item.type || 'text').toLowerCase()
    const value = formData[key] ?? ''
    const flexStyle = getItemFlexStyle(item, type)
    const actionId = `${type}:${key}:${index}`
    const wrapBefore = Boolean(item.style?.layout_wrapBefore)

    const wrapNode = (node: React.ReactNode) => (
      <React.Fragment key={`${key}-${index}`}>
        {wrapBefore && <div className="m3-login-flex-break" aria-hidden="true" />}
        <div className="m3-login-flex-item" style={flexStyle}>
          {node}
        </div>
      </React.Fragment>
    )

    if (type === 'button') {
      const isBusy = executing && executingKey === actionId
      const justifyContent = mapJustifyContent(item.style?.layout_justifySelf)
      return wrapNode(
        <button
          type="button"
          className="m3-login-fillet-btn"
          style={{ justifyContent }}
          disabled={executing}
          title={displayName}
          {...bindPressHandlers(actionId, isLong => {
            void handleAction(item.action, isLong, undefined, actionId, isSyntheticUrlOnly)
          })}
        >
          {isBusy && <M3Spinner size={14} />}
          <span className="m3-login-fillet-label">{displayName}</span>
        </button>,
      )
    }

    if (type === 'toggle') {
      const chars = (item.chars ?? []).filter((c): c is string => c !== null)
      const effectiveChars = chars.length > 0 ? chars : ['✓', '✗']
      const currentChar = value || item.default || effectiveChars[0] || ''
      const left = item.style?.layout_justifySelf !== 'right'
      const text = left ? `${currentChar}${displayName}` : `${displayName}${currentChar}`
      const isBusy = executing && executingKey === actionId
      const justifyContent = mapJustifyContent(item.style?.layout_justifySelf)

      return wrapNode(
        <button
          type="button"
          className="m3-login-fillet-btn m3-login-toggle-btn"
          style={{ justifyContent }}
          disabled={executing}
          title={text}
          {...bindPressHandlers(actionId, isLong => {
            handleTogglePress(item, key, actionId, isLong)
          })}
        >
          {isBusy && <M3Spinner size={14} />}
          <span className="m3-login-fillet-label">{text}</span>
        </button>,
      )
    }

    if (type === 'select' || type === 'dropdown') {
      const rawChars = (item.chars ?? []).filter((c): c is string => c !== null)
      const options = Array.from(new Set(rawChars.length > 0 ? rawChars : (item.options ?? [])))
      const effectiveValue = value || item.default || options[0] || ''
      return wrapNode(
        <M3Select
          label={displayName}
          value={effectiveValue}
          disabled={executing}
          onChange={v => updateField(key, v, item.action, 0)}
          options={options.map(opt => ({ value: opt, label: opt }))}
        />,
      )
    }

    if (type === 'label' || type === 'textlabel') {
      return wrapNode(
        <M3Alert tone="info">{item.hint || item.default || displayName}</M3Alert>,
      )
    }

    const textAlign =
      item.style?.layout_justifySelf === 'center'
        ? 'center'
        : item.style?.layout_justifySelf === 'flex_end'
          ? 'right'
          : undefined

    return wrapNode(
      <M3TextField
        type={type === 'password' ? 'password' : 'text'}
        togglePassword={type === 'password'}
        autosize={type !== 'password'}
        minRows={type !== 'password' ? 1 : undefined}
        maxRows={type !== 'password' ? 5 : undefined}
        label={displayName}
        value={value}
        placeholder={item.hint || undefined}
        style={textAlign ? { textAlign } : undefined}
        onChange={v => updateField(key, v, item.action, 600)}
      />,
    )
  }

  const hasChildModal = headerEditOpen || cookieModalOpen || webViewOpen || networkImportUrl !== null
  const displayName = uiResponse?.sourceName || sourceName
  const hasLoginUi = Boolean(uiResponse?.loginUi && uiResponse.loginUi.length > 0 && !isSyntheticUrlOnly)

  return (
    <>
      <M3Dialog
        open
        onClose={handleClose}
        size="lg"
        zIndex={2550}
        closeOnEsc={!hasChildModal}
        closeOnOverlayClick={!hasChildModal}
        headline={
          <div className="m3-between" style={{ gap: 8, width: '100%' }}>
            <div className="m3-row" style={{ gap: 8, minWidth: 0, flex: 1 }}>
              <Icon name="key" size={18} />
              <span className="m3-truncate">{displayName ? `登录 · ${displayName}` : '书源登录'}</span>
            </div>

            <div className="m3-row" style={{ gap: 4, flexShrink: 0 }}>
              {isUrlLoginSource && (
                <M3IconButton size="sm" variant="tonal" onClick={() => openBuiltInBrowser()} title="用内置浏览器登录">
                  <Icon name="globe" size={16} />
                </M3IconButton>
              )}
              {hasLoginUi && (
                <M3IconButton
                  size="sm"
                  variant="filled"
                  loading={executing && executingKey === '__login__'}
                  disabled={executing || loading}
                  onClick={() => void handleSaveAndLogin()}
                  title="保存并登录"
                >
                  <Icon name="check" size={16} />
                </M3IconButton>
              )}
              <M3DropdownMenu
                placement="bottom-end"
                trigger={
                  <M3IconButton size="sm" title="更多选项">
                    <Icon name="more" size={16} />
                  </M3IconButton>
                }
                items={[
                  ...(!isUrlLoginSource
                    ? [{ key: 'browser', label: '内置浏览器登录', icon: <Icon name="globe" size={14} />, onClick: () => openBuiltInBrowser() }]
                    : []),
                  {
                    key: 'edit-header',
                    label: '查看 / 编辑登录头',
                    icon: <Icon name="edit" size={14} />,
                    onClick: () => { setHeaderEditText(uiResponse?.loginHeader || ''); setHeaderEditOpen(true) },
                  },
                  {
                    key: 'fill-cookie',
                    label: '填入 Cookie',
                    icon: <Icon name="cookie" size={14} />,
                    onClick: () => setCookieModalOpen(true),
                  },
                  ...(uiResponse?.loginHeader
                    ? [{ key: 'copy-header', label: '复制登录头', icon: <Icon name="copy" size={14} />, onClick: () => void handleCopyLoginHeader() }]
                    : []),
                  {
                    key: 'del-header',
                    label: '删除登录头',
                    icon: <Icon name="trash" size={14} />,
                    danger: true,
                    dividerBefore: true,
                    onClick: () => void handleDeleteLoginHeader(),
                  },
                  {
                    key: 'clear-info',
                    label: '清空登录信息',
                    icon: <Icon name="close" size={14} />,
                    danger: true,
                    onClick: () => void handleClearLoginInfo(),
                  },
                ]}
              />
              <M3IconButton size="sm" onClick={handleClose} title="关闭">
                <Icon name="close" size={18} />
              </M3IconButton>
            </div>
          </div>
        }
      >
        {loading ? (
          <div className="m3-row" style={{ justifyContent: 'center', padding: '32px 0' }}>
            <M3Spinner size={22} />
            <span className="m3-body-sm m3-muted">加载中…</span>
          </div>
        ) : !hasLoginUi ? (
          <div className="m3-stack" style={{ gap: 14 }}>
            {isUrlLoginSource && (
              <M3Button fullWidth variant="filled" icon={<Icon name="globe" size={16} />} onClick={() => openBuiltInBrowser(uiResponse?.loginUrl || undefined)}>
                打开登录网页
              </M3Button>
            )}

            <div className="m3-surface-box m3-stack" style={{ gap: 10 }}>
              <div className="m3-row" style={{ gap: 6 }}>
                <Icon name="cookie" size={16} />
                <span className="m3-title-sm">Cookie / Token</span>
              </div>
              <M3TextField
                rows={5}
                value={cookieInputText}
                placeholder="k1=v1; k2=v2 或 Cookie-Editor JSON"
                onChange={setCookieInputText}
                className="m3-mono"
              />
              <div className="m3-between">
                <div>
                  {uiResponse?.loginHeader && (
                    <M3Button size="xs" variant="text" tone="danger" icon={<Icon name="trash" size={14} />} onClick={() => void handleDeleteLoginHeader()}>
                      清除登录头
                    </M3Button>
                  )}
                </div>
                <M3Button size="sm" variant="filled" loading={executing} disabled={!cookieInputText.trim()} onClick={() => void handleSaveCookie()}>
                  保存 Cookie
                </M3Button>
              </div>
            </div>

            {uiResponse?.loginHeader && (
              <M3Alert tone="success" icon={<Icon name="checkCircle" size={18} />} title="已保存登录头">
                <div className="m3-mono m3-body-xs" style={{ wordBreak: 'break-all', maxHeight: 72, overflowY: 'auto' }}>
                  {uiResponse.loginHeader}
                </div>
              </M3Alert>
            )}
          </div>
        ) : (
          <form onSubmit={e => { e.preventDefault(); void handleSaveAndLogin() }}>
            <div className="m3-login-flexbox">
              {uiResponse!.loginUi.map((item, idx) => renderControl(item, idx))}
            </div>
          </form>
        )}
      </M3Dialog>

      <M3Dialog
        open={headerEditOpen}
        onClose={() => setHeaderEditOpen(false)}
        headline="编辑登录头"
        size="md"
        zIndex={2650}
        actions={
          <>
            <M3Button variant="outlined" tone="neutral" onClick={() => setHeaderEditOpen(false)}>取消</M3Button>
            <M3Button variant="filled" loading={executing} onClick={() => void handleSaveHeader()}>保存</M3Button>
          </>
        }
      >
        <M3TextField
          rows={6}
          value={headerEditText}
          placeholder='{"Authorization": "Bearer ...", "Cookie": "..."}'
          onChange={setHeaderEditText}
          className="m3-mono"
        />
      </M3Dialog>

      <M3Dialog
        open={cookieModalOpen}
        onClose={() => setCookieModalOpen(false)}
        headline="填入 Cookie"
        size="md"
        zIndex={2650}
        actions={
          <>
            <M3Button variant="outlined" tone="neutral" onClick={() => setCookieModalOpen(false)}>取消</M3Button>
            <M3Button variant="filled" loading={executing} onClick={() => void handleSaveCookie()}>保存</M3Button>
          </>
        }
      >
        <M3TextField
          rows={5}
          value={cookieInputText}
          placeholder="token=xxxx; uid=12345; session=yyyy"
          onChange={setCookieInputText}
          className="m3-mono"
        />
      </M3Dialog>

      {webViewOpen && (
        <SourceWebViewModal
          sourceId={sourceId}
          sourceName={displayName || sourceId}
          startUrl={webViewStartUrl}
          childModalOpen={networkImportUrl !== null}
          onClose={() => setWebViewOpen(false)}
          onToast={onToast}
          onSettingsSaved={() => void loadLoginUi()}
          onLoggedIn={() => void loadLoginUi()}
          onImportOnline={url => setNetworkImportUrl(url)}
        />
      )}

      {networkImportUrl !== null && (
        <NetworkImportModal
          initialUrl={networkImportUrl}
          onClose={() => setNetworkImportUrl(null)}
          onImported={() => void loadLoginUi()}
          onToast={onToast}
        />
      )}
    </>
  )
}
