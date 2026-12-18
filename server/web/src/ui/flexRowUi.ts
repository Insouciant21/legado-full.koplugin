import type React from 'react'
import type { FlexChildStyle } from '../api'

export function mapFlexAlignSelf(value?: string): React.CSSProperties['alignSelf'] {
  switch (value) {
    case 'flex_start': return 'flex-start'
    case 'flex_end': return 'flex-end'
    case 'center': return 'center'
    case 'baseline': return 'baseline'
    case 'stretch': return 'stretch'
    default: return 'auto'
  }
}

export function mapFlexJustifyContent(value?: string): React.CSSProperties['justifyContent'] {
  switch (value) {
    case 'flex_start': return 'flex-start'
    case 'flex_end': return 'flex-end'
    default: return 'center'
  }
}

export function mapFlexTextAlign(value?: string): React.CSSProperties['textAlign'] | undefined {
  if (value === 'center') return 'center'
  if (value === 'flex_end') return 'right'
  return undefined
}

/**
 * 将 Android Legado `FlexChildStyle` 映射为无负边距的 CSS Flexbox 项样式。
 * 配合外层 `.m3-login-flexbox` + 项内 `padding: 4px; box-sizing: border-box;`
 * 保证任意百分比组合（25%×4 / 33%×3 / 50%×2 / 100%）不溢出、不触发横向滚动条。
 */
export function getFlexRowItemStyle(
  style: FlexChildStyle | undefined,
  type: string,
  defaultFullWidth = false,
): React.CSSProperties {
  const basisPercent = style?.layout_flexBasisPercent ?? -1
  const flexGrow = style?.layout_flexGrow ?? 0
  const flexShrink = style?.layout_flexShrink ?? 1
  const alignSelf = mapFlexAlignSelf(style?.layout_alignSelf)

  if (basisPercent >= 0) {
    const clampedPct = Math.min(100, Math.max(0, basisPercent * 100))
    return {
      flexGrow,
      flexShrink,
      flexBasis: `${clampedPct}%`,
      alignSelf,
    }
  }

  if (defaultFullWidth || type === 'text' || type === 'password' || type === 'label' || type === 'textlabel') {
    return {
      flexGrow: flexGrow || 1,
      flexShrink,
      flexBasis: '100%',
      alignSelf,
    }
  }

  return {
    flexGrow,
    flexShrink,
    flexBasis: 'auto',
    alignSelf,
  }
}
