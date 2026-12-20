import { LoadingIndicator } from 'material/react'

export interface ButtonSpinnerProps {
  size?: number | 'sm' | 'md' | 'lg'
  className?: string
  label?: string
}

const PRESET_SIZE: Record<'sm' | 'md' | 'lg', number> = {
  sm: 14,
  md: 16,
  lg: 20,
}

export function ButtonSpinner({ size = 'md', className = '', label = 'loading' }: ButtonSpinnerProps) {
  const px = typeof size === 'number' ? size : PRESET_SIZE[size]
  return (
    <LoadingIndicator
      size={px}
      className={['m3-loading-inline', className].filter(Boolean).join(' ')}
      aria-label={label}
      style={{ flexShrink: 0 }}
    />
  )
}
