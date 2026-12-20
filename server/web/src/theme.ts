import { applyScheme, createScheme, tonalSpot } from 'material/theme/2025'
import type { ReaderTheme } from './readerSettings'

const THEME_META_FALLBACK: Record<ReaderTheme, string> = {
  light: '#FAF8FE',
  paper: '#F7F2E8',
  dark: '#0D0E12',
}

const GOOGLE_BLUE_SEED = '#0B57D0'
const PAPER_INK_SEED = '#1A5C9E'

const PAPER_SURFACE_OVERRIDES: Record<string, string> = {
  '--mtrl-sys-color-background': '#F3EDE2',
  '--mtrl-sys-color-surface': '#F7F2E8',
  '--mtrl-sys-color-surface-dim': '#DED6C6',
  '--mtrl-sys-color-surface-bright': '#FCF9F2',
  '--mtrl-sys-color-surface-container-lowest': '#FCF9F2',
  '--mtrl-sys-color-surface-container-low': '#F3EDE1',
  '--mtrl-sys-color-surface-container': '#ECE5D7',
  '--mtrl-sys-color-surface-container-high': '#E5DDD0',
  '--mtrl-sys-color-surface-container-highest': '#DDD4C3',
  '--mtrl-sys-color-surface-variant': '#E7DFD0',
  '--mtrl-sys-color-on-surface': '#221F19',
  '--mtrl-sys-color-on-surface-variant': '#524C41',
  '--mtrl-sys-color-outline': '#81796C',
  '--mtrl-sys-color-outline-variant': '#D3CABA',
}

let lastAppliedKey = ''

export function applyThemeClasses(theme: ReaderTheme): void {
  if (typeof document === 'undefined') return
  const root = document.documentElement
  const classes = ['theme-light', 'theme-paper', 'theme-dark']
  root.classList.remove(...classes)
  root.classList.add(`theme-${theme}`)
  document.body.classList.remove(...classes)
  document.body.classList.add(`theme-${theme}`)

  const mode = theme === 'dark' ? 'dark' : 'light'
  root.setAttribute('data-theme-mode', mode)
  root.setAttribute('data-theme', theme === 'paper' ? 'paper' : 'legado')
  root.style.colorScheme = mode

  const key = `${theme}:${mode}`
  if (key !== lastAppliedKey) {
    const seed = theme === 'paper' ? PAPER_INK_SEED : GOOGLE_BLUE_SEED
    // Use 2025 tonalSpot for calm long-form reading surfaces (avoids neon-mint
    // secondary/tertiary containers in expressive). Primary/secondary/tertiary
    // roles and their containers hold >= 6.02:1 contrast; errorContainer /
    // onErrorContainer holds >= 4.54:1 (WCAG AA).
    const scheme = createScheme(seed, {
      variant: tonalSpot,
      mode,
      contrast: 0,
      spec: '2025',
    })
    applyScheme(scheme, root)

    if (theme === 'paper') {
      for (const [token, value] of Object.entries(PAPER_SURFACE_OVERRIDES)) {
        root.style.setProperty(token, value)
      }
    } else {
      // applyScheme (material/theme/2025) does not emit --mtrl-sys-color-background.
      root.style.setProperty('--mtrl-sys-color-background', 'var(--mtrl-sys-color-surface)')
    }
    lastAppliedKey = key
  }

  const meta = document.querySelector('meta[name="theme-color"]')
  if (meta) {
    const surfaceColor = root.style.getPropertyValue('--mtrl-sys-color-surface').trim()
    meta.setAttribute('content', surfaceColor || THEME_META_FALLBACK[theme])
  }
}
