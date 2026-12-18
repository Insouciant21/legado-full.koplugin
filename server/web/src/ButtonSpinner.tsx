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
    <mdui-circular-progress
      className={className || undefined}
      aria-label={label}
      style={{ width: px, height: px, flexShrink: 0 }}
    />
  )
}
