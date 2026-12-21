import { applyScheme, createScheme, tonalSpot } from 'material/theme/2025'
import type { ReaderTheme } from './readerSettings'

const THEME_META_FALLBACK: Record<ReaderTheme, string> = {
  light: '#FAF8FE',
  paper: '#FFF8F3',
  dark: '#0D0E12',
}

const THEME_SEEDS: Record<ReaderTheme, string> = {
  // Editorial royal-blue seed for crisp luminous light and calm deep dark surfaces
  light: '#0B57D0',
  dark: '#0B57D0',
  // Warm editorial olive-bronze seed so material/theme/2025 natively generates
  // warm parchment surfaces (#FFF8F3 -> #EFE0CE), sepia ink (#3A3125), and
  // ochre-bronze accents without any hardcoded surface overrides.
  paper: '#7E6338',
}

const HARMONIZED_STATUS_ROLES = ['success', 'warning', 'info'] as const

type MinimalStyleTarget = {
  style: {
    setProperty: (name: string, value: string) => void
  }
}

function deriveStatusContainerPair(
  harmonizedStatusHex: string,
  mode: 'light' | 'dark',
): { container: string; onContainer: string } | null {
  if (!harmonizedStatusHex) return null
  const tokens: Record<string, string> = {}
  const collector: MinimalStyleTarget = {
    style: {
      setProperty: (name, value) => {
        tokens[name] = value
      },
    },
  }
  const statusScheme = createScheme(harmonizedStatusHex, {
    variant: tonalSpot,
    mode,
    contrast: 0,
    spec: '2025',
  })
  applyScheme(statusScheme, collector as unknown as HTMLElement)
  const container = tokens['--mtrl-sys-color-primary-container']
  const onContainer = tokens['--mtrl-sys-color-on-primary-container']
  return container && onContainer ? { container, onContainer } : null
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
    // Pure MD3 Expressive 2025 (tonalSpot): primary/secondary/tertiary roles and
    // harmonized status containers hold >= 6.02:1 contrast; errorContainer /
    // onErrorContainer holds >= 4.54:1 (WCAG AA) across light, paper, and dark.
    const scheme = createScheme(THEME_SEEDS[theme], {
      variant: tonalSpot,
      mode,
      contrast: 0,
      spec: '2025',
    })
    applyScheme(scheme, root)

    // material/theme/2025 emits harmonized success/warning/info without *-container
    // pairs; derive matching container/on-container pairs from those harmonized
    // hues using the same 2025 tonalSpot spec.
    for (const role of HARMONIZED_STATUS_ROLES) {
      const baseHex = root.style.getPropertyValue(`--mtrl-sys-color-${role}`).trim()
      const pair = deriveStatusContainerPair(baseHex, mode)
      if (pair) {
        root.style.setProperty(`--mtrl-sys-color-${role}-container`, pair.container)
        root.style.setProperty(`--mtrl-sys-color-on-${role}-container`, pair.onContainer)
      }
    }

    // applyScheme (material/theme/2025) does not emit --mtrl-sys-color-background.
    root.style.setProperty('--mtrl-sys-color-background', 'var(--mtrl-sys-color-surface)')
    lastAppliedKey = key
  }

  const meta = document.querySelector('meta[name="theme-color"]')
  if (meta) {
    const surfaceColor = root.style.getPropertyValue('--mtrl-sys-color-surface').trim()
    meta.setAttribute('content', surfaceColor || THEME_META_FALLBACK[theme])
  }
}
