import type { ReactNode } from 'react'
import { isValidElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'

/**
 * Converts a small icon ReactNode (typically `<Icon name="..." />`) into
 * static SVG/HTML markup for `material` elements whose icon attributes accept HTML.
 * Preserves Lucide outline strokes even inside slots whose stylesheet sets `svg { fill: currentColor }`.
 */
export function renderIconHtml(node: ReactNode | undefined | null): string | undefined {
  if (node == null || typeof node === 'boolean') return undefined
  if (typeof node === 'string') return node
  if (isValidElement(node)) {
    const markup = renderToStaticMarkup(node)
    if (markup.startsWith('<svg ') && !markup.includes('style=')) {
      return markup.replace('<svg ', '<svg style="fill:none" ')
    }
    return markup
  }
  return undefined
}
