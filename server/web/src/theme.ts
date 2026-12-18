import { setColorScheme } from 'mdui/functions/setColorScheme.js'
import { setTheme } from 'mdui/functions/setTheme.js'
import type { ReaderTheme } from './readerSettings'

const THEME_META_COLOR: Record<ReaderTheme, string> = {
  light: '#F0F4F9',
  paper: '#F4EFE6',
  dark: '#111318',
}

const GOOGLE_BLUE_SEED = '#0B57D0'
const PAPER_INK_SEED = '#1A5C9E'

const CUSTOM_COLORS = [
  { name: 'success', value: '#146C2E' },
  { name: 'warning', value: '#B06000' },
  { name: 'comic', value: '#5E35B1' },
  { name: 'audio', value: '#00796B' },
]

let lastAppliedSeed = ''

export function applyThemeClasses(theme: ReaderTheme): void {
  if (typeof document === 'undefined') return
  const classes = ['theme-light', 'theme-paper', 'theme-dark']
  document.documentElement.classList.remove(...classes)
  document.documentElement.classList.add(`theme-${theme}`)
  document.body.classList.remove(...classes)
  document.body.classList.add(`theme-${theme}`)

  setTheme(theme === 'dark' ? 'dark' : 'light')

  const seed = theme === 'paper' ? PAPER_INK_SEED : GOOGLE_BLUE_SEED
  if (seed !== lastAppliedSeed) {
    setColorScheme(seed, { customColors: CUSTOM_COLORS })
    lastAppliedSeed = seed
  }

  const meta = document.querySelector('meta[name="theme-color"]')
  if (meta) meta.setAttribute('content', THEME_META_COLOR[theme])
}
