import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { api } from './api'
import { Icon } from './icons'
import {
  isBubbleResult,
  mergeBubbleResult,
  readSettingsResultMessage,
  type SettingsPayload,
} from './sourceSettingsResult'
import { M3Alert, M3Button, M3Dialog, M3IconButton, M3Spinner, M3Tag, M3TextField } from './ui/m3'

interface SourceWebViewModalProps {
  sourceId: string
  sourceName: string
  startUrl?: string
  onClose: () => void
  onToast: (message: string, type?: 'info' | 'success' | 'error') => void
  onLoggedIn?: () => void
  onSettingsSaved?: () => void
  onImportOnline?: (url: string) => void
  childModalOpen?: boolean
}

type NavState = { list: string[]; index: number }

export const SourceWebViewModal: React.FC<SourceWebViewModalProps> = ({
  sourceId,
  sourceName,
  startUrl: startUrlOverride,
  onClose,
  onToast,
  onLoggedIn,
  onSettingsSaved,
  onImportOnline,
  childModalOpen = false,
}) => {
  const { t } = useTranslation()
  const [token, setToken] = useState('')
  const [startUrl, setStartUrl] = useState('')
  const [navTarget, setNavTarget] = useState('')
  const [inlineKey, setInlineKey] = useState('')
  const [navSeq, setNavSeq] = useState(0)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const [nav, setNav] = useState<NavState>({ list: [], index: -1 })
  const [cookieCount, setCookieCount] = useState<number | null>(null)
  const [busy, setBusy] = useState(false)
  const [addressDraft, setAddressDraft] = useState('')
  const tokenRef = useRef('')
  const iframeRef = useRef<HTMLIFrameElement | null>(null)
  const settingsRef = useRef<SettingsPayload | null>(null)
  const bubbleRef = useRef<SettingsPayload | null>(null)
  const resultIdRef = useRef('')
  const savedRef = useRef(false)
  const saveTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null)
  const onImportOnlineRef = useRef<((url: string) => void) | undefined>(onImportOnline)
  onImportOnlineRef.current = onImportOnline

  const flushSettings = useCallback(async () => {
    if (saveTimerRef.current) {
      clearTimeout(saveTimerRef.current)
      saveTimerRef.current = null
    }
    const settings = mergeBubbleResult(settingsRef.current, bubbleRef.current)
    const currentToken = tokenRef.current
    if (!settings || !currentToken) return
    try {
      await api.saveSourceBrowserResult(sourceId, currentToken, settings, resultIdRef.current)
      if (!savedRef.current) {
        savedRef.current = true
        onToast('书源设置已保存', 'success')
        onSettingsSaved?.()
      }
    } catch (err) {
      onToast(err instanceof Error ? err.message : '书源设置保存失败', 'error')
    }
  }, [sourceId, onToast, onSettingsSaved])

  const flushRef = useRef(flushSettings)
  flushRef.current = flushSettings

  const scheduleFlush = useCallback(() => {
    if (saveTimerRef.current) clearTimeout(saveTimerRef.current)
    saveTimerRef.current = setTimeout(() => { void flushRef.current() }, 300)
  }, [])

  useEffect(() => {
    let cancelled = false
    const open = async () => {
      try {
        const session = await api.createSourceBrowserSession(sourceId, startUrlOverride)
        if (cancelled) return
        tokenRef.current = session.token
        setToken(session.token)
        setStartUrl(session.startUrl)
        if (session.inlineOnly) {
          const { key } = await api.registerSourceBrowserInline(sourceId, session.token, (startUrlOverride ?? '').trim())
          if (cancelled) return
          setInlineKey(key)
          setAddressDraft('内置页面')
          setNav({ list: ['内置页面'], index: 0 })
        } else {
          setNavTarget(session.startUrl)
          setAddressDraft(session.startUrl)
          setNav({ list: [session.startUrl], index: 0 })
        }
      } catch (err) {
        if (cancelled) return
        setError(err instanceof Error ? err.message : '无法打开内置浏览器')
      } finally {
        if (!cancelled) setLoading(false)
      }
    }
    void open()
    return () => {
      cancelled = true
      void flushRef.current().finally(() => {
        if (tokenRef.current) void api.closeSourceBrowserSession(sourceId, tokenRef.current).catch(() => undefined)
      })
    }
  }, [sourceId, startUrlOverride])

  useEffect(() => {
    const onMessage = (event: MessageEvent) => {
      const data = event.data as { source?: string; type?: string; url?: string } | null
      if (!data || data.source !== 'legado-webview') return
      if (data.type === 'settings-result') {
        if (!iframeRef.current || event.source !== iframeRef.current.contentWindow) return
        const parsed = readSettingsResultMessage(data)
        if (!parsed) return
        if (isBubbleResult(parsed.resultId)) bubbleRef.current = parsed.settings
        else settingsRef.current = parsed.settings
        resultIdRef.current = parsed.resultId
        scheduleFlush()
        return
      }
      if (data.type === 'import-online') {
        if (!iframeRef.current || event.source !== iframeRef.current.contentWindow) return
        const target = typeof data.url === 'string' ? data.url.trim() : ''
        if (!target) return
        onImportOnlineRef.current?.(target)
        return
      }
      if (data.type !== 'navigated') return
      const url = typeof data.url === 'string' ? data.url : ''
      if (!url) return
      setNav(prev => {
        if (prev.list[prev.index] === url) return prev
        const list = prev.list.slice(0, prev.index + 1)
        list.push(url)
        return { list, index: list.length - 1 }
      })
      setAddressDraft(url)
    }
    window.addEventListener('message', onMessage)
    return () => window.removeEventListener('message', onMessage)
  }, [scheduleFlush])

  const refreshCookies = useCallback(async () => {
    try {
      const result = await api.sourceBrowserCookies(sourceId)
      setCookieCount(result.count)
      return result.count
    } catch {
      return null
    }
  }, [sourceId])

  useEffect(() => {
    if (!token) return
    void refreshCookies()
  }, [token, nav.index, refreshCookies])

  const pageSrc = useMemo(() => {
    if (!token) return ''
    if (inlineKey) return api.sourceBrowserInlineUrl(sourceId, token, inlineKey)
    return navTarget ? api.sourceBrowserPageUrl(sourceId, token, navTarget) : ''
  }, [sourceId, token, navTarget, inlineKey])

  const navigate = useCallback((url: string) => {
    if (!url) return
    setLoading(true)
    setInlineKey('')
    setNavTarget(url)
    setAddressDraft(url)
    setNavSeq(seq => seq + 1)
  }, [])

  const canGoBack = nav.index > 0
  const canGoForward = nav.index >= 0 && nav.index < nav.list.length - 1

  const handleCheckLogin = async () => {
    setBusy(true)
    try {
      await flushRef.current()
      const count = await refreshCookies()
      const status = await api.checkSourceLogin(sourceId)
      if (status.loggedIn) {
        onToast(`登录成功，已捕获 ${count ?? 0} 个域名的 Cookie`, 'success')
        onLoggedIn?.()
        setTimeout(onClose, 600)
      } else {
        onToast(status.message ?? '尚未检测到有效登录凭据，请完成登录后重试', 'info')
      }
    } catch (err) {
      onToast(err instanceof Error ? err.message : '检查登录状态失败', 'error')
    } finally {
      setBusy(false)
    }
  }

  const submitAddress = (event: React.FormEvent) => {
    event.preventDefault()
    const value = addressDraft.trim()
    if (!value) return
    navigate(/^https?:\/\//i.test(value) ? value : `https://${value}`)
  }

  return (
    <M3Dialog
      open
      onClose={onClose}
      size="xl"
      zIndex={2600}
      closeOnEsc={!childModalOpen}
      closeOnOverlayClick={!childModalOpen}
      headline={
        <div className="m3-row-wrap m3-gap-1-5">
          <M3IconButton size="sm" disabled={!canGoBack} onClick={() => canGoBack && navigate(nav.list[nav.index - 1])} title="后退">
            <Icon name="arrowLeft" size={16} />
          </M3IconButton>
          <M3IconButton size="sm" disabled={!canGoForward} onClick={() => canGoForward && navigate(nav.list[nav.index + 1])} title="前进">
            <Icon name="arrowRight" size={16} />
          </M3IconButton>
          <M3IconButton size="sm" disabled={!token} onClick={() => { setLoading(true); setNavSeq(seq => seq + 1) }} title="刷新">
            <Icon name="refresh" size={15} />
          </M3IconButton>
          <M3IconButton size="sm" disabled={!startUrl} onClick={() => navigate(startUrl)} title="回到登录页">
            <Icon name="home" size={15} />
          </M3IconButton>
          <form onSubmit={submitAddress} style={{ flex: '1 1 200px', minWidth: 160 }}>
            <M3TextField
              value={addressDraft}
              spellCheck={false}
              onChange={setAddressDraft}
              placeholder={t('source.browserUrlPlaceholder', '输入网址')}
              icon={<Icon name="globe" size={14} />}
              className="m3-mono"
            />
          </form>
          {cookieCount !== null && (
            <M3Tag tone="primary" icon={<Icon name="cookie" size={12} />}>{cookieCount}</M3Tag>
          )}
          <M3IconButton size="sm" disabled={!pageSrc} onClick={() => pageSrc && window.open(pageSrc, '_blank', 'noopener,noreferrer')} title="在新标签页打开">
            <Icon name="externalLink" size={15} />
          </M3IconButton>
          <M3Button size="xs" variant="filled" loading={busy} disabled={!token} icon={<Icon name="check" size={14} />} onClick={handleCheckLogin}>
            {busy ? '检测中…' : '登录完成'}
          </M3Button>
          <M3IconButton size="sm" onClick={onClose} title="关闭">
            <Icon name="close" size={18} />
          </M3IconButton>
        </div>
      }
    >
      <div style={{ position: 'relative', minHeight: 'min(62vh, 560px)', borderRadius: 12, overflow: 'hidden', border: '1px solid var(--mtrl-sys-color-outline-variant)' }}>
        {error ? (
          <div style={{ padding: 24 }}>
            <M3Alert tone="error" icon={<Icon name="alert" size={18} />} title="无法打开内置浏览器">
              {error}
            </M3Alert>
          </div>
        ) : (
          <>
            {loading && (
              <div
                style={{
                  position: 'absolute',
                  inset: 0,
                  zIndex: 2,
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                  gap: 10,
                  background: 'color-mix(in srgb, var(--legado-surface-elevated) 86%, transparent)',
                }}
              >
                <M3Spinner size={22} />
                <span className="m3-body-sm m3-muted">正在打开 {sourceName}…</span>
              </div>
            )}
            {pageSrc && (
              <iframe
                key={navSeq}
                ref={iframeRef}
                title={`${sourceName} 登录`}
                src={pageSrc}
                sandbox="allow-forms allow-scripts allow-popups allow-modals allow-downloads"
                referrerPolicy="no-referrer"
                onLoad={() => setLoading(false)}
                style={{ width: '100%', height: 'min(62vh, 560px)', border: 0, display: 'block', background: '#fff' }}
              />
            )}
          </>
        )}
      </div>
    </M3Dialog>
  )
}
