import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { M3Button, M3Dialog, M3Segmented, M3Slider, M3Tag } from './ui/m3'

export const MIN_BOOK_CACHE_CONCURRENCY = 1
export const MAX_BOOK_CACHE_CONCURRENCY = 9
export const DEFAULT_BOOK_CACHE_CONCURRENCY = MAX_BOOK_CACHE_CONCURRENCY

const CACHE_CONCURRENCY_STORAGE_KEY = 'legado-book-cache-concurrency-v1'
const PRESETS = [1, 3, 6, 9] as const

function normalizeConcurrency(value: number | undefined): number {
  if (!Number.isFinite(value)) return DEFAULT_BOOK_CACHE_CONCURRENCY
  return Math.max(
    MIN_BOOK_CACHE_CONCURRENCY,
    Math.min(MAX_BOOK_CACHE_CONCURRENCY, Math.round(value as number)),
  )
}

export function loadPreferredCacheConcurrency(): number {
  try {
    const raw = window.localStorage.getItem(CACHE_CONCURRENCY_STORAGE_KEY)
    return raw == null ? DEFAULT_BOOK_CACHE_CONCURRENCY : normalizeConcurrency(Number(raw))
  } catch {
    return DEFAULT_BOOK_CACHE_CONCURRENCY
  }
}

export function savePreferredCacheConcurrency(value: number) {
  const normalized = normalizeConcurrency(value)
  try {
    window.localStorage.setItem(CACHE_CONCURRENCY_STORAGE_KEY, String(normalized))
  } catch {
    // ignore storage errors
  }
}

export function CacheConcurrencyDialog({
  bookName,
  initialConcurrency,
  busy = false,
  onCancel,
  onConfirm,
}: {
  bookName: string
  initialConcurrency?: number
  busy?: boolean
  onCancel: () => void
  onConfirm: (chapterConcurrency: number) => void
}) {
  const { t } = useTranslation()
  const [chapterConcurrency, setChapterConcurrency] = useState(() =>
    normalizeConcurrency(initialConcurrency ?? loadPreferredCacheConcurrency()),
  )

  const levelLabel = chapterConcurrency <= 2
    ? '稳妥'
    : chapterConcurrency <= 5
      ? '均衡'
      : '高速'

  const confirm = () => {
    const normalized = normalizeConcurrency(chapterConcurrency)
    savePreferredCacheConcurrency(normalized)
    onConfirm(normalized)
  }

  return (
    <M3Dialog
      open
      onClose={() => { if (!busy) onCancel() }}
      closeOnEsc={!busy}
      closeOnOverlayClick={!busy}
      zIndex={2600}
      size="sm"
      headline={t('shelf.cacheConcurrencyTitle', '章节并发数')}
      actions={
        <>
          <M3Button variant="text" tone="neutral" disabled={busy} onClick={onCancel}>
            {t('common.cancel', '取消')}
          </M3Button>
          <M3Button variant="filled" loading={busy} onClick={confirm}>
            {busy ? t('shelf.startingCache', '启动中…') : '开始缓存'}
          </M3Button>
        </>
      }
    >
      <div className="m3-stack m3-gap-4">
        <div className="m3-between">
          <span className="m3-body-sm m3-truncate m3-medium">{bookName}</span>
          <M3Tag tone="primary">{chapterConcurrency} 并发 · {levelLabel}</M3Tag>
        </div>

        <M3Slider
          min={MIN_BOOK_CACHE_CONCURRENCY}
          max={MAX_BOOK_CACHE_CONCURRENCY}
          step={1}
          value={chapterConcurrency}
          disabled={busy}
          onChange={setChapterConcurrency}
          aria-label="章节并发数"
          className="m3-concurrency-slider"
        />

        <M3Segmented
          fullWidth
          value={PRESETS.includes(chapterConcurrency as (typeof PRESETS)[number]) ? String(chapterConcurrency) : ''}
          onChange={value => {
            if (!busy && value) setChapterConcurrency(Number(value))
          }}
          options={PRESETS.map(v => ({ value: String(v), label: `${v}`, disabled: busy }))}
        />
      </div>
    </M3Dialog>
  )
}
