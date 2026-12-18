export type SourceTabId = 'base' | 'search' | 'explore' | 'info' | 'toc' | 'content'

export type SourceRuleSection =
  | 'ruleSearch'
  | 'ruleExplore'
  | 'ruleBookInfo'
  | 'ruleToc'
  | 'ruleContent'

export type SourceFieldKind = 'text' | 'number' | 'multiline' | 'code'

export interface SourceFieldSpec {
  key: string
  section?: SourceRuleSection
  label: string
  kind?: SourceFieldKind
  advanced?: boolean
  fullWidth?: boolean
  readonlyOnEdit?: boolean
  required?: boolean
  placeholder?: string
  rows?: number
}

export interface SourceTabSpec {
  id: SourceTabId
  label: string
  fields: SourceFieldSpec[]
}

export const SOURCE_TYPE_OPTIONS: { value: string; label: string }[] = [
  { value: '0', label: '文本' },
  { value: '1', label: '音频' },
  { value: '2', label: '图片 / 漫画' },
  { value: '3', label: '文件' },
  { value: '4', label: '视频' },
]

/**
 * 书源编辑器 6 个分栏定义，逐字段对齐 Android `BookSourceEditActivity.kt`。
 * 常用字段默认显示，低频或脚本字段归入 `advanced: true` 的折叠区，保持首屏清爽。
 */
export const SOURCE_TABS: SourceTabSpec[] = [
  {
    id: 'base',
    label: '基本',
    fields: [
      { key: 'bookSourceName', label: '源名称', required: true, placeholder: '书源显示名称' },
      { key: 'bookSourceUrl', label: '源地址 (ID)', required: true, readonlyOnEdit: true, placeholder: 'https://example.com' },
      { key: 'bookSourceGroup', label: '源分组', placeholder: '多个分组用逗号分隔' },
      { key: 'concurrentRate', label: '并发率', placeholder: '如 1/1000 或 500' },
      { key: 'bookUrlPattern', label: '书籍 URL 正则', fullWidth: true },
      { key: 'header', label: '请求头 (header)', kind: 'code', fullWidth: true, rows: 3, placeholder: '{"User-Agent": "..."}' },
      { key: 'bookSourceComment', label: '源注释', kind: 'multiline', fullWidth: true, rows: 3 },
      // 高级字段
      { key: 'loginUrl', label: '登录地址', advanced: true, fullWidth: true },
      { key: 'loginUi', label: '登录 UI', kind: 'code', advanced: true, fullWidth: true, rows: 4 },
      { key: 'loginCheckJs', label: '登录检测 JS', kind: 'code', advanced: true, fullWidth: true, rows: 4 },
      { key: 'jsLib', label: 'JS 库 (jsLib)', kind: 'code', advanced: true, fullWidth: true, rows: 5 },
      { key: 'coverDecodeJs', label: '封面解密 JS', kind: 'code', advanced: true, fullWidth: true, rows: 3 },
      { key: 'variableComment', label: '变量说明', kind: 'multiline', advanced: true, fullWidth: true, rows: 3 },
      { key: 'customOrder', label: '排序编号', kind: 'number', advanced: true },
      { key: 'weight', label: '权重', kind: 'number', advanced: true },
    ],
  },
  {
    id: 'search',
    label: '搜索',
    fields: [
      { key: 'searchUrl', label: '搜索地址', kind: 'code', fullWidth: true, rows: 3, placeholder: '/search?q={{key}}&page={{page}}' },
      { section: 'ruleSearch', key: 'checkKeyWord', label: '校验关键字', placeholder: '默认「我的」' },
      { section: 'ruleSearch', key: 'bookList', label: '书籍列表规则' },
      { section: 'ruleSearch', key: 'name', label: '书名规则' },
      { section: 'ruleSearch', key: 'author', label: '作者规则' },
      { section: 'ruleSearch', key: 'bookUrl', label: '详情页 URL 规则', fullWidth: true },
      // 高级字段
      { section: 'ruleSearch', key: 'kind', label: '分类规则', advanced: true },
      { section: 'ruleSearch', key: 'wordCount', label: '字数规则', advanced: true },
      { section: 'ruleSearch', key: 'lastChapter', label: '最新章节规则', advanced: true },
      { section: 'ruleSearch', key: 'coverUrl', label: '封面规则', advanced: true },
      { section: 'ruleSearch', key: 'intro', label: '简介规则', kind: 'multiline', advanced: true, fullWidth: true, rows: 2 },
    ],
  },
  {
    id: 'explore',
    label: '发现',
    fields: [
      { key: 'exploreUrl', label: '发现地址规则', kind: 'code', fullWidth: true, rows: 4 },
      { section: 'ruleExplore', key: 'bookList', label: '书籍列表规则' },
      { section: 'ruleExplore', key: 'name', label: '书名规则' },
      { section: 'ruleExplore', key: 'author', label: '作者规则' },
      { section: 'ruleExplore', key: 'bookUrl', label: '详情页 URL 规则' },
      // 高级字段
      { section: 'ruleExplore', key: 'kind', label: '分类规则', advanced: true },
      { section: 'ruleExplore', key: 'wordCount', label: '字数规则', advanced: true },
      { section: 'ruleExplore', key: 'lastChapter', label: '最新章节规则', advanced: true },
      { section: 'ruleExplore', key: 'coverUrl', label: '封面规则', advanced: true },
      { section: 'ruleExplore', key: 'intro', label: '简介规则', kind: 'multiline', advanced: true, fullWidth: true, rows: 2 },
    ],
  },
  {
    id: 'info',
    label: '详情',
    fields: [
      { section: 'ruleBookInfo', key: 'init', label: '预处理规则', kind: 'code', fullWidth: true, rows: 3 },
      { section: 'ruleBookInfo', key: 'name', label: '书名规则' },
      { section: 'ruleBookInfo', key: 'author', label: '作者规则' },
      { section: 'ruleBookInfo', key: 'coverUrl', label: '封面规则' },
      { section: 'ruleBookInfo', key: 'tocUrl', label: '目录 URL 规则' },
      { section: 'ruleBookInfo', key: 'intro', label: '简介规则', kind: 'multiline', fullWidth: true, rows: 2 },
      // 高级字段
      { section: 'ruleBookInfo', key: 'kind', label: '分类规则', advanced: true },
      { section: 'ruleBookInfo', key: 'wordCount', label: '字数规则', advanced: true },
      { section: 'ruleBookInfo', key: 'lastChapter', label: '最新章节规则', advanced: true },
      { section: 'ruleBookInfo', key: 'canReName', label: '允许修改书名', advanced: true },
      { section: 'ruleBookInfo', key: 'downloadUrls', label: '下载 URL 规则', advanced: true, fullWidth: true },
    ],
  },
  {
    id: 'toc',
    label: '目录',
    fields: [
      { section: 'ruleToc', key: 'chapterList', label: '目录列表规则', fullWidth: true },
      { section: 'ruleToc', key: 'chapterName', label: '章节名称规则' },
      { section: 'ruleToc', key: 'chapterUrl', label: '章节 URL 规则' },
      { section: 'ruleToc', key: 'nextTocUrl', label: '目录下一页规则', fullWidth: true },
      // 高级字段
      { section: 'ruleToc', key: 'preUpdateJs', label: '更新前 JS', kind: 'code', advanced: true, fullWidth: true, rows: 3 },
      { section: 'ruleToc', key: 'formatJs', label: '格式化 JS', kind: 'code', advanced: true, fullWidth: true, rows: 3 },
      { section: 'ruleToc', key: 'isVolume', label: '卷名标识规则', advanced: true },
      { section: 'ruleToc', key: 'updateTime', label: '章节信息 / 时间', advanced: true },
      { section: 'ruleToc', key: 'isVip', label: 'VIP 标识规则', advanced: true },
      { section: 'ruleToc', key: 'isPay', label: '付费标识规则', advanced: true },
    ],
  },
  {
    id: 'content',
    label: '正文',
    fields: [
      { section: 'ruleContent', key: 'content', label: '正文规则', kind: 'code', fullWidth: true, rows: 4 },
      { section: 'ruleContent', key: 'nextContentUrl', label: '正文下一页规则', fullWidth: true },
      { section: 'ruleContent', key: 'title', label: '章节标题规则' },
      { section: 'ruleContent', key: 'imageStyle', label: '图片样式' },
      { section: 'ruleContent', key: 'replaceRegex', label: '替换净化规则', kind: 'multiline', fullWidth: true, rows: 3 },
      // 高级字段
      { section: 'ruleContent', key: 'subContent', label: '子正文规则', kind: 'code', advanced: true, fullWidth: true, rows: 3 },
      { section: 'ruleContent', key: 'sourceRegex', label: '资源正则', advanced: true, fullWidth: true },
      { section: 'ruleContent', key: 'imageDecode', label: '图片解密 JS', kind: 'code', advanced: true, fullWidth: true, rows: 3 },
      { section: 'ruleContent', key: 'webJs', label: 'WebView JS', kind: 'code', advanced: true, fullWidth: true, rows: 3 },
      { section: 'ruleContent', key: 'payAction', label: '购买操作', kind: 'code', advanced: true, fullWidth: true, rows: 3 },
      { section: 'ruleContent', key: 'callBackJs', label: '回调 JS', kind: 'code', advanced: true, fullWidth: true, rows: 3 },
    ],
  },
]

export type SourceJsonObject = Record<string, unknown>

export function parseSourceObject(rawText: string): { obj: SourceJsonObject | null; error: string | null } {
  const trimmed = rawText.trim()
  if (!trimmed) {
    return { obj: null, error: 'JSON 内容不能为空' }
  }
  try {
    const parsed: unknown = JSON.parse(trimmed)
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return { obj: null, error: '书源根节点必须是 JSON 对象' }
    }
    return { obj: parsed as SourceJsonObject, error: null }
  } catch (err) {
    return { obj: null, error: err instanceof Error ? err.message : 'JSON 语法错误' }
  }
}

export function formatSourceJson(obj: SourceJsonObject): string {
  return JSON.stringify(obj, null, 2)
}

export function prettyPrintRawJson(rawText: string): string | null {
  const { obj } = parseSourceObject(rawText)
  if (!obj) return null
  return formatSourceJson(obj)
}

export function readBoolFlag(obj: SourceJsonObject | null, key: string, defaultValue: boolean): boolean {
  if (!obj) return defaultValue
  const raw = obj[key]
  if (typeof raw === 'boolean') return raw
  if (typeof raw === 'number') return raw !== 0
  if (typeof raw === 'string') {
    const lower = raw.trim().toLowerCase()
    if (lower === 'true' || lower === '1') return true
    if (lower === 'false' || lower === '0') return false
  }
  return defaultValue
}

export function readSourceType(obj: SourceJsonObject | null): string {
  if (!obj) return '0'
  const raw = obj.bookSourceType
  const n = typeof raw === 'number' ? raw : Number.parseInt(String(raw ?? '0'), 10)
  if (n >= 0 && n <= 4) return String(n)
  return '0'
}

export function readFieldValue(obj: SourceJsonObject | null, field: SourceFieldSpec): string {
  if (!obj) return ''
  let raw: unknown
  if (field.section) {
    const sec = obj[field.section]
    if (!sec || typeof sec !== 'object' || Array.isArray(sec)) return ''
    raw = (sec as Record<string, unknown>)[field.key]
  } else {
    raw = obj[field.key]
  }
  if (raw === undefined || raw === null) return ''
  if (typeof raw === 'string') return raw
  if (typeof raw === 'number' || typeof raw === 'boolean') return String(raw)
  try {
    return JSON.stringify(raw, null, 2)
  } catch {
    return String(raw)
  }
}

/**
 * 无损更新单个字段，保留原书源 JSON 里的所有未知字段（如 respondTime、ruleReview、customButton 等）。
 */
export function patchFieldValue(obj: SourceJsonObject, field: SourceFieldSpec, nextValue: string): SourceJsonObject {
  const next: SourceJsonObject = { ...obj }

  if (field.section) {
    const prevSec = obj[field.section]
    const nextSec: Record<string, unknown> =
      prevSec && typeof prevSec === 'object' && !Array.isArray(prevSec)
        ? { ...(prevSec as Record<string, unknown>) }
        : {}

    if (nextValue === '') {
      delete nextSec[field.key]
    } else {
      nextSec[field.key] = nextValue
    }

    if (Object.keys(nextSec).length === 0) {
      delete next[field.section]
    } else {
      next[field.section] = nextSec
    }
    return next
  }

  if (field.kind === 'number') {
    const trimmed = nextValue.trim()
    if (!trimmed) {
      delete next[field.key]
    } else {
      const parsed = Number(trimmed)
      next[field.key] = Number.isFinite(parsed) ? parsed : trimmed
    }
    return next
  }

  if (nextValue === '' && !field.required) {
    delete next[field.key]
  } else {
    next[field.key] = nextValue
  }
  return next
}

export function patchTopLevelValue(obj: SourceJsonObject, key: string, value: unknown): SourceJsonObject {
  return { ...obj, [key]: value }
}

export function countTabFilled(obj: SourceJsonObject | null, tab: SourceTabSpec): number {
  if (!obj) return 0
  let count = 0
  for (const field of tab.fields) {
    if (readFieldValue(obj, field).trim() !== '') count += 1
  }
  return count
}

export function hasLoginConfig(obj: SourceJsonObject | null): boolean {
  if (!obj) return false
  for (const key of ['loginUrl', 'loginUi', 'loginCheckJs']) {
    const val = obj[key]
    if (typeof val === 'string' && val.trim() !== '') return true
  }
  return false
}

export function createNewSourceTemplate(): SourceJsonObject {
  return {
    bookSourceName: '',
    bookSourceUrl: '',
    bookSourceType: 0,
    enabled: true,
    enabledExplore: false,
    enabledCookieJar: true,
    searchUrl: '',
    ruleSearch: {},
    ruleBookInfo: {},
    ruleToc: {},
    ruleContent: {},
  }
}
