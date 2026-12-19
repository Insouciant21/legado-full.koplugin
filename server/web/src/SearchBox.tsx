import React, { useRef } from 'react'
import { useTranslation } from 'react-i18next'
import { Icon } from './icons'
import { M3Button, M3IconButton, M3Spinner } from './ui/m3'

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
  const inputRef = useRef<HTMLInputElement>(null)
  const hasContent = keyword.length > 0
  const canSubmit = keyword.trim().length > 0
  const clear = () => clearSearchInput(inputRef, onChange)

  return (
    <form
      role="search"
      className="m3-search-bar"
      onSubmit={event => {
        event.preventDefault()
        if (canSubmit && !loading) onSubmit()
      }}
    >
      <span className="m3-search-bar-icon" aria-hidden="true">
        <Icon name="search" size={20} />
      </span>
      <input
        ref={inputRef}
        type="search"
        className="m3-search-bar-input"
        value={keyword}
        onChange={event => onChange(event.target.value)}
        onKeyDown={event => handleSearchKeyDown(event, clear)}
        placeholder={t('library.searchPlaceholder', '输入书名或作者')}
        aria-label={t('library.searchPlaceholder', '输入书名或作者')}
        enterKeyHint="search"
        autoComplete="off"
        spellCheck={false}
      />
      {loading && <M3Spinner size={18} label={t('library.searching', '正在搜索')} />}
      {hasContent && (
        <M3IconButton
          size="sm"
          variant="standard"
          onClick={clear}
          title={t('library.clearSearch', '清空')}
          aria-label={t('library.clearSearch', '清空')}
        >
          <Icon name="close" size={16} />
        </M3IconButton>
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
          onClick={() => inputRef.current?.form?.requestSubmit()}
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
