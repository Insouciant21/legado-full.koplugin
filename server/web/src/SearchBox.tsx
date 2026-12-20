import React, { useEffect, useRef } from 'react'
import { useTranslation } from 'react-i18next'
import { Search } from 'material/react'
import { Icon } from './icons'
import { M3Button, M3Spinner } from './ui/m3'

export interface SearchBoxProps {
  keyword: string
  loading: boolean
  onChange: (keyword: string) => void
  onSubmit: () => void
  onStop: () => void
}

export function clearSearchInput(
  input: { current: Pick<HTMLInputElement, 'focus'> | null },
  onChange: (keyword: string) => void,
): void {
  onChange('')
  input.current?.focus()
}

export function handleSearchKeyDown(
  event: Pick<React.KeyboardEvent<HTMLInputElement>, 'key' | 'preventDefault'>,
  onClear: () => void,
): void {
  if (event.key !== 'Escape') return
  event.preventDefault()
  onClear()
}

export function SearchBox({ keyword, loading, onChange, onSubmit, onStop }: SearchBoxProps) {
  const { t } = useTranslation()
  const searchRef = useRef<HTMLElement | null>(null)
  const composingRef = useRef(false)
  const canSubmit = keyword.trim().length > 0
  const placeholder = t('library.searchPlaceholder', '输入书名或作者')

  useEffect(() => {
    const el = searchRef.current
    if (!el) return
    const onCompositionStart = () => { composingRef.current = true }
    const onCompositionEnd = () => { composingRef.current = false }
    el.addEventListener('compositionstart', onCompositionStart)
    el.addEventListener('compositionend', onCompositionEnd)
    return () => {
      el.removeEventListener('compositionstart', onCompositionStart)
      el.removeEventListener('compositionend', onCompositionEnd)
    }
  }, [])

  const triggerSubmit = (value = keyword) => {
    if (value.trim().length > 0 && !loading) onSubmit()
  }

  return (
    <form
      className="m3-search-form"
      onSubmit={event => {
        event.preventDefault()
        triggerSubmit()
      }}
    >
      <Search
        ref={searchRef as never}
        className="m3-search-control"
        variant="divided"
        fullWidth
        minWidth="0"
        maxWidth="100%"
        noExpandOnFocus
        value={keyword}
        placeholder={placeholder}
        aria-label={placeholder}
        onInput={event => {
          const next = (event as CustomEvent<{ value?: string }>).detail?.value ?? ''
          onChange(next)
        }}
        onChange={event => {
          if (composingRef.current) return
          const next = (event as CustomEvent<{ value?: string }>).detail?.value ?? keyword
          triggerSubmit(next)
        }}
      />
      {loading && (
        <M3Spinner
          size={18}
          className="m3-search-spinner"
          label={t('library.searching', '正在搜索')}
        />
      )}
      {loading ? (
        <M3Button
          type="button"
          size="sm"
          variant="tonal"
          tone="danger"
          onClick={onStop}
          icon={<Icon name="stop" size={14} />}
          style={{ flexShrink: 0 }}
        >
          {t('library.stopSearch', '停止')}
        </M3Button>
      ) : (
        <M3Button
          type="button"
          onClick={() => triggerSubmit()}
          size="sm"
          variant="filled"
          disabled={!canSubmit}
          style={{ flexShrink: 0 }}
        >
          {t('library.startSearch', '搜索')}
        </M3Button>
      )}
    </form>
  )
}
