import { useEffect, useState } from 'react'
import { api } from '../../api'
import { toast } from '../../Toast'
import { M3Alert, M3Button, M3Dialog, M3TextField } from '../../ui/m3'

export function SourceVariableModal({
  open,
  sourceId,
  sourceName,
  fallbackComment,
  onClose,
}: {
  open: boolean
  sourceId: string | null
  sourceName: string
  fallbackComment?: string
  onClose: () => void
}) {
  const [loading, setLoading] = useState(false)
  const [saving, setSaving] = useState(false)
  const [variable, setVariable] = useState('')
  const [comment, setComment] = useState('')
  const [error, setError] = useState('')

  useEffect(() => {
    if (!open || !sourceId) return
    let cancelled = false
    setLoading(true)
    setError('')
    void api.getSourceVariable(sourceId).then(resp => {
      if (cancelled) return
      setVariable(resp.variable ?? '')
      setComment(resp.comment ?? fallbackComment ?? '')
    }).catch(err => {
      if (cancelled) return
      setError(err instanceof Error ? err.message : '读取源变量失败')
    }).finally(() => {
      if (!cancelled) setLoading(false)
    })
    return () => { cancelled = true }
  }, [open, sourceId, fallbackComment])

  const handleSave = async (nextValue: string | null) => {
    if (!sourceId) return
    setSaving(true)
    setError('')
    try {
      await api.saveSourceVariable(sourceId, nextValue)
      toast.success(nextValue ? '源变量已保存' : '源变量已清空')
      onClose()
    } catch (err) {
      setError(err instanceof Error ? err.message : '保存失败')
    } finally {
      setSaving(false)
    }
  }

  return (
    <M3Dialog
      open={open}
      onClose={onClose}
      headline={`源变量 · ${sourceName}`}
      size="md"
      actions={
        <>
          <M3Button
            size="sm"
            variant="text"
            tone="danger"
            disabled={loading || saving || !variable}
            onClick={() => void handleSave(null)}
          >
            清空
          </M3Button>
          <div style={{ flex: 1 }} />
          <M3Button size="sm" variant="text" tone="neutral" onClick={onClose}>
            取消
          </M3Button>
          <M3Button
            size="sm"
            variant="filled"
            loading={saving}
            disabled={loading}
            onClick={() => void handleSave(variable || null)}
          >
            保存
          </M3Button>
        </>
      }
    >
      <div className="m3-stack" style={{ gap: 12 }}>
        {comment && (
          <M3Alert tone="info">
            <div style={{ whiteSpace: 'pre-wrap' }}>{comment}</div>
          </M3Alert>
        )}
        {error && <M3Alert tone="error">{error}</M3Alert>}
        <M3TextField
          label="sourceVariable"
          placeholder="输入源变量内容（如 token、JSON 配置等）"
          value={variable}
          onChange={setVariable}
          disabled={loading}
          rows={6}
          spellCheck={false}
          className="m3-mono"
        />
      </div>
    </M3Dialog>
  )
}
