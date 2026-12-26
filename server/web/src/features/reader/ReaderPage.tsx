import type { SourceSummary } from '../../api'
import { isComicArchiveExt, isLocalBook, isPdfExt } from '../../localBook'
import type { OpenBook } from '../../openBook'
import type { ReaderTheme } from '../../readerSettings'
import { TextReaderScreen } from '../../TextReaderScreen'
import { LocalComicViewer } from './LocalComicViewer'
import { LocalPdfViewer } from './LocalPdfViewer'

export default function ReaderPage({
  book,
  startIndex,
  theme,
  onClose,
  onBookChange,
  onThemeChange,
  source,
}: {
  book: OpenBook
  startIndex: number
  theme: ReaderTheme
  onClose: () => void
  onBookChange: (book: OpenBook, index: number) => void
  onThemeChange?: (theme: ReaderTheme) => void
  source?: SourceSummary
}) {
  const local = isLocalBook({ sourceId: book.details.sourceId, bookUrl: book.bookUrl })
  if (local && isPdfExt(book.localFileExt)) {
    return (
      <LocalPdfViewer
        openBook={book}
        onClose={onClose}
        onBookChange={onBookChange}
      />
    )
  }
  if (local && isComicArchiveExt(book.localFileExt)) {
    return (
      <LocalComicViewer
        openBook={book}
        onClose={onClose}
        onBookChange={onBookChange}
      />
    )
  }
  return (
    <TextReaderScreen
      openBook={book}
      startIndex={startIndex}
      onClose={onClose}
      onBookChange={onBookChange}
      onThemeChange={onThemeChange}
      source={source}
      theme={theme}
    />
  )
}
