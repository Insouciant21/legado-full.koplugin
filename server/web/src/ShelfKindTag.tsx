import { useTranslation } from 'react-i18next'
import { M3Tag } from './ui/m3'

export function ShelfKindTag({ bookKind, local }: { bookKind?: string; local?: boolean }) {
  const { t } = useTranslation()
  const overlayStyle = { position: 'absolute' as const, top: 6, right: 6, zIndex: 2 }
  if (local || bookKind === 'local') {
    return (
      <M3Tag tone="warning" variant="filled" size="xs" style={overlayStyle}>
        {t('shelf.localTag', '本地')}
      </M3Tag>
    )
  }
  if (bookKind === 'comic') {
    return (
      <M3Tag tone="comic" variant="filled" size="xs" style={overlayStyle}>
        {t('shelf.comicTag', '漫画')}
      </M3Tag>
    )
  }
  if (bookKind === 'audio') {
    return (
      <M3Tag tone="audio" variant="filled" size="xs" style={overlayStyle}>
        {t('shelf.audioTag', '听书')}
      </M3Tag>
    )
  }
  return null
}
