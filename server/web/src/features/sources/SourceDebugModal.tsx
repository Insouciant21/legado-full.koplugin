import { useEffect, useState } from 'react'
import { api, SourceCheckResult } from '../../api'
import { Icon } from '../../icons'
import { M3Alert, M3Button, M3Checkbox, M3ChipSet, M3Dialog, M3Tag, M3TextField } from '../../ui/m3'

const STEP_LABELS: Record<string, string> = {
  domain: '域名可达',
  search: '搜索',
  discovery: '发现',
  info: '详情',
  category: '目录',
  toc: '目录',
  content: '正文',
}

export function SourceDebugModal({
  open,
  sourceId,
  sourceName,
  defaultKeyword,
  hasExplore,
  onClose,
  onApplied,
}: {
  open: boolean
  sourceId: string | null
  sourceName: string
  defaultKeyword?: string
  hasExplore?: boolean
  onClose: () => void
  onApplied?: () => void
}) {
  const [keyword, setKeyword] = useState(defaultKeyword || '我的')
  const [checkSearch, setCheckSearch] = useState(true)
  const [checkDiscovery, setCheckDiscovery] = useState(Boolean(hasExplore))
  const [checkInfo, setCheckInfo] = useState(true)
  const [checkCategory, setCheckCategory] = useState(true)
  const [checkContent, setCheckContent] = useState(true)
  const [checkDomain, setCheckDomain] = useState(false)
  const [applyResult, setApplyResult] = useState(false)
  const [running, setRunning] = useState(false)
  const [result, setResult] = useState<SourceCheckResult | null>(null)
  const [error, setError] = useState('')

  useEffect(() => {
    if (!open) return
    setKeyword(defaultKeyword?.trim() || '我的')
    setCheckDiscovery(Boolean(hasExplore))
    setResult(null)
    setError('')
  }, [open, sourceId, defaultKeyword, hasExplore])

  const runDebug = async () => {
    if (!sourceId) return
    setRunning(true)
    setError('')
    setResult(null)
    try {
      const resp = await api.checkSources([sourceId], {
        keyword: keyword.trim() || null,
        checkDomain,
        checkSearch,
        checkDiscovery,
        checkInfo,
        checkCategory,
        checkContent,
        applyResult,
        writeErrorComment: applyResult,
      })
      const first = resp.results[0] ?? null
      setResult(first)
      if (applyResult && first?.applied) {
        onApplied?.()
      }
    } catch (err) {
      setError(err instanceof Error ? err.message : '调试执行失败')
    } finally {
      setRunning(false)
    }
  }

  return (
    <M3Dialog
      open={open}
      onClose={onClose}
      headline={`调试 · ${sourceName}`}
      size="lg"
      actions={
        <>
          <M3Button size="sm" variant="text" tone="neutral" onClick={onClose}>
            关闭
          </M3Button>
          <M3Button
            size="sm"
            variant="filled"
            loading={running}
            icon={<Icon name="play" size={14} />}
            onClick={() => void runDebug()}
          >
            {running ? '执行中' : '开始调试'}
          </M3Button>
        </>
      }
    >
      <div className="m3-stack m3-gap-3-5">
        <div className="m3-row" style={{ gap: 10, alignItems: 'flex-end', flexWrap: 'wrap' }}>
          <div style={{ flex: '1 1 220px' }}>
            <M3TextField
              label="测试关键字"
              value={keyword}
              onChange={setKeyword}
              placeholder="我的"
              onKeyDown={e => {
                if (e.key === 'Enter' && !running) void runDebug()
              }}
            />
          </div>
          <M3Checkbox
            checked={applyResult}
            onChange={setApplyResult}
            label="写回失效分组与耗时"
          />
        </div>

        <M3ChipSet
          selection="multiple"
          aria-label="调试检查项"
          items={[
            { key: 'search', label: '搜索', variant: 'filter', selected: checkSearch, onClick: () => setCheckSearch(v => !v) },
            { key: 'discovery', label: '发现', variant: 'filter', selected: checkDiscovery, onClick: () => setCheckDiscovery(v => !v) },
            { key: 'info', label: '详情', variant: 'filter', selected: checkInfo, onClick: () => setCheckInfo(v => !v) },
            { key: 'category', label: '目录', variant: 'filter', selected: checkCategory, onClick: () => setCheckCategory(v => !v) },
            { key: 'content', label: '正文', variant: 'filter', selected: checkContent, onClick: () => setCheckContent(v => !v) },
            { key: 'domain', label: '域名', variant: 'filter', selected: checkDomain, onClick: () => setCheckDomain(v => !v) },
          ]}
        />

        {error && <M3Alert tone="error">{error}</M3Alert>}

        {result && (
          <div className="m3-stack">
            <div className="m3-between m3-wrap m3-gap-2">
              <div className="m3-row-wrap m3-gap-1-5">
                <M3Tag tone={result.ok ? 'success' : 'error'}>
                  {result.ok ? '全部通过' : '存在失败'}
                </M3Tag>
                <M3Tag tone="neutral">{result.respondTimeMs} ms</M3Tag>
                <M3Tag tone="neutral">关键字：{result.keyword}</M3Tag>
                {result.invalidGroups.map(g => (
                  <M3Tag key={g} tone="warning">{g}</M3Tag>
                ))}
              </div>
            </div>

            {result.error && (
              <M3Alert tone="error">
                <div className="m3-mono" style={{ whiteSpace: 'pre-wrap', fontSize: 12 }}>{result.error}</div>
              </M3Alert>
            )}

            <div className="m3-debug-steps">
              {result.steps.map((step, idx) => (
                <div key={`${step.step}-${idx}`} className="m3-debug-step" data-ok={step.ok ? 'true' : 'false'}>
                  <div className="m3-between m3-gap-2">
                    <div className="m3-row m3-gap-1-5">
                      <Icon name={step.ok ? 'checkCircle' : 'alert'} size={15} />
                      <span className="m3-title-sm">{STEP_LABELS[step.step] ?? step.step}</span>
                    </div>
                    <span className="m3-body-xs m3-muted m3-mono">{step.elapsedMs} ms</span>
                  </div>
                  {step.message && (
                    <div className="m3-body-xs m3-mono" style={{ marginTop: 4, whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>
                      {step.message}
                    </div>
                  )}
                </div>
              ))}
            </div>

            {result.book && (
              <div className="m3-surface-box m3-stack" style={{ gap: 4, padding: 12 }}>
                <div className="m3-row-wrap">
                  <span className="m3-title-sm">{result.book.name}</span>
                  {result.book.author && <span className="m3-body-xs m3-muted">{result.book.author}</span>}
                  {result.book.chapterCount > 0 && <M3Tag tone="neutral" size="xs">{result.book.chapterCount} 章</M3Tag>}
                </div>
                {result.book.firstChapter && (
                  <div className="m3-body-xs m3-muted">首章：{result.book.firstChapter}</div>
                )}
                <div className="m3-body-xs m3-muted m3-mono m3-truncate">{result.book.bookUrl}</div>
              </div>
            )}
          </div>
        )}
      </div>
    </M3Dialog>
  )
}
