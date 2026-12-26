/**
 * 本地导入书的**唯一判定点**（前端侧）。
 *
 * 判据与服务端 `BookKind.isLocalRef` / `ShelfKind.isLocalBook` 的身份判据逐字对齐：
 * `sourceId === 'loc_book'`（本服务自己导入时写的虚拟书源）或 `bookUrl` 以 `local://` 开头。
 */
export function isLocalBook(item: { sourceId: string; bookUrl: string }): boolean {
  return item.sourceId === 'loc_book' || item.bookUrl.startsWith('local://')
}

export type LocalDeliveryMode = 'raw_file' | 'parsed_epub'
export type LocalDuplicateAction = 'skip' | 'replace' | 'keep_both'

export const SUPPORTED_LOCAL_EXTENSIONS = [
  'txt',
  'text',
  'epub',
  'mobi',
  'azw',
  'azw3',
  'umd',
  'pdf',
  'cbz',
  'cbr',
] as const

export const RAW_DELIVERY_EXTENSIONS = new Set(['epub', 'mobi', 'azw', 'azw3', 'pdf', 'cbz', 'cbr'])
export const REPACKABLE_EXTENSIONS = new Set(['txt', 'epub', 'mobi', 'azw', 'azw3', 'umd'])
export const FIXED_LAYOUT_EXTENSIONS = new Set(['pdf', 'cbz', 'cbr'])
export const COMIC_ARCHIVE_EXTENSIONS = new Set(['cbz', 'cbr'])

export const LOCAL_BOOK_ACCEPT =
  '.txt,.text,.epub,.mobi,.azw,.azw3,.umd,.pdf,.cbz,.cbr,application/epub+zip,application/pdf,text/plain'

export const LOCAL_BOOK_FORMATS_LABEL = 'TXT / EPUB / MOBI / AZW3 / UMD / PDF / CBZ / CBR'

export function normalizeLocalExt(filenameOrExt?: string | null): string | null {
  if (!filenameOrExt) return null
  const trimmed = filenameOrExt.trim().toLowerCase()
  const raw = trimmed.includes('.') ? trimmed.slice(trimmed.lastIndexOf('.') + 1) : trimmed
  if (raw === 'text') return 'txt'
  if ((SUPPORTED_LOCAL_EXTENSIONS as readonly string[]).includes(raw)) return raw
  return null
}

export function isSupportedLocalFile(filename: string): boolean {
  return normalizeLocalExt(filename) !== null
}

export function supportsRawDelivery(ext?: string | null): boolean {
  const norm = normalizeLocalExt(ext)
  return norm !== null && RAW_DELIVERY_EXTENSIONS.has(norm)
}

export function supportsRepack(ext?: string | null): boolean {
  const norm = normalizeLocalExt(ext)
  return norm !== null && REPACKABLE_EXTENSIONS.has(norm)
}

export function canToggleDeliveryMode(ext?: string | null): boolean {
  const norm = normalizeLocalExt(ext)
  return norm !== null && RAW_DELIVERY_EXTENSIONS.has(norm) && REPACKABLE_EXTENSIONS.has(norm)
}

export function isPdfExt(ext?: string | null): boolean {
  return normalizeLocalExt(ext) === 'pdf'
}

export function isComicArchiveExt(ext?: string | null): boolean {
  const norm = normalizeLocalExt(ext)
  return norm !== null && COMIC_ARCHIVE_EXTENSIONS.has(norm)
}

export function isFixedLayoutExt(ext?: string | null): boolean {
  const norm = normalizeLocalExt(ext)
  return norm !== null && FIXED_LAYOUT_EXTENSIONS.has(norm)
}

export function defaultDeliveryMode(ext?: string | null): LocalDeliveryMode {
  return supportsRawDelivery(ext) ? 'raw_file' : 'parsed_epub'
}

export function formatFileSize(bytes?: number | null): string {
  if (bytes == null || !Number.isFinite(bytes) || bytes < 0) return ''
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`
}
