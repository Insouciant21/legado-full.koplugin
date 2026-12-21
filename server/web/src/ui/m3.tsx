import React, {
  forwardRef,
  useCallback,
  useEffect,
  useImperativeHandle,
  useLayoutEffect,
  useRef,
  useState,
  type CSSProperties,
  type KeyboardEventHandler,
  type MouseEventHandler,
  type ReactNode,
} from 'react'
import {
  Badge,
  Button,
  ButtonGroup,
  ButtonGroupItem,
  Card,
  Checkbox,
  Chip,
  Chips,
  Dialog,
  Divider,
  ExtendedFab,
  Fab,
  IconButton,
  List,
  ListItem,
  LoadingIndicator,
  Menu,
  MenuItem,
  Progress,
  Select,
  SelectOption,
  SideSheet,
  Slider,
  SplitButton,
  Switch,
  Tab,
  Tabs,
  TextField,
  Toolbar,
} from 'material/react'
import { Icon } from '../icons'
import { registerToastModalHost, syncToastModalHost } from '../Toast'
import { renderIconHtml } from './iconHtml'

export type M3ButtonVariant = 'filled' | 'tonal' | 'outlined' | 'text' | 'elevated'
export type M3ButtonTone = 'primary' | 'danger' | 'neutral'
export type M3ButtonSize = 'xs' | 'sm' | 'md'

export interface M3ButtonProps {
  variant?: M3ButtonVariant
  tone?: M3ButtonTone
  size?: M3ButtonSize
  loading?: boolean
  disabled?: boolean
  fullWidth?: boolean
  icon?: ReactNode
  endIcon?: ReactNode
  type?: 'button' | 'submit' | 'reset'
  href?: string
  target?: '_blank' | '_parent' | '_self' | '_top'
  onClick?: MouseEventHandler<HTMLElement>
  className?: string
  style?: CSSProperties
  title?: string
  'aria-label'?: string
  slot?: string
  children?: ReactNode
}

function buttonToneStyle(variant: M3ButtonVariant, tone: M3ButtonTone): CSSProperties | undefined {
  if (tone === 'danger') {
    if (variant === 'filled') {
      return {
        '--mtrl-sys-color-primary': 'var(--mtrl-sys-color-error)',
        '--mtrl-sys-color-on-primary': 'var(--mtrl-sys-color-on-error)',
      } as CSSProperties
    }
    if (variant === 'tonal') {
      return {
        '--mtrl-sys-color-secondary-container': 'var(--mtrl-sys-color-error-container)',
        '--mtrl-sys-color-on-secondary-container': 'var(--mtrl-sys-color-on-error-container)',
      } as CSSProperties
    }
    return {
      '--mtrl-sys-color-primary': 'var(--mtrl-sys-color-error)',
    } as CSSProperties
  }
  if (tone === 'neutral') {
    if (variant === 'outlined' || variant === 'text') {
      return {
        '--mtrl-sys-color-primary': 'var(--mtrl-sys-color-on-surface)',
      } as CSSProperties
    }
    if (variant === 'tonal') {
      return {
        '--mtrl-sys-color-secondary-container': 'var(--mtrl-sys-color-surface-container-high)',
        '--mtrl-sys-color-on-secondary-container': 'var(--mtrl-sys-color-on-surface)',
      } as CSSProperties
    }
  }
  return undefined
}

function mapButtonSize(size: M3ButtonSize): 'xs' | 's' | 'm' {
  if (size === 'xs') return 'xs'
  if (size === 'sm') return 's'
  return 's'
}

export function M3Button({
  variant = 'filled',
  tone = 'primary',
  size = 'md',
  loading = false,
  disabled = false,
  fullWidth = false,
  icon,
  endIcon,
  type = 'button',
  href,
  target,
  onClick,
  className,
  style,
  title,
  'aria-label': ariaLabel,
  slot,
  children,
}: M3ButtonProps) {
  const toneStyle = buttonToneStyle(variant, tone)
  const mergedStyle: CSSProperties = {
    ...(fullWidth ? { width: '100%' } : null),
    ...toneStyle,
    ...style,
  }
  const classes = ['m3-btn', size !== 'md' ? `m3-btn-${size}` : '', fullWidth ? 'm3-btn-full' : '', className || '']
    .filter(Boolean)
    .join(' ')
  const isDisabled = disabled || loading
  const iconHtml = renderIconHtml(icon)

  if (href && !isDisabled) {
    return (
      <a
        href={href}
        target={target}
        rel={target === '_blank' ? 'noopener noreferrer' : undefined}
        className={['m3-btn-link', `m3-btn-link-${variant}`, `m3-btn-link-${tone}`, size !== 'md' ? `m3-btn-${size}` : '', fullWidth ? 'm3-btn-full' : '', className || '']
          .filter(Boolean)
          .join(' ')}
        style={mergedStyle}
        title={title}
        aria-label={ariaLabel}
        slot={slot}
        onClick={onClick}
      >
        {icon && <span className="m3-slot-icon">{icon}</span>}
        {children}
        {endIcon && <span className="m3-slot-icon">{endIcon}</span>}
      </a>
    )
  }

  const handleClick: MouseEventHandler<HTMLElement> = event => {
    if (isDisabled) return
    onClick?.(event)
  }

  return (
    <Button
      variant={variant}
      size={mapButtonSize(size)}
      shape="round"
      type={type}
      loading={loading || undefined}
      disabled={isDisabled || undefined}
      icon={iconHtml}
      className={classes}
      style={mergedStyle}
      title={title}
      aria-label={ariaLabel}
      slot={slot}
      onClick={handleClick}
    >
      {children}
      {endIcon && <span className="m3-slot-icon m3-btn-end-icon">{endIcon}</span>}
    </Button>
  )
}

export interface M3IconButtonProps {
  variant?: 'standard' | 'filled' | 'tonal' | 'outlined'
  tone?: 'default' | 'primary' | 'danger'
  size?: 'sm' | 'md'
  selected?: boolean
  loading?: boolean
  disabled?: boolean
  onClick?: MouseEventHandler<HTMLElement>
  title?: string
  'aria-label'?: string
  className?: string
  style?: CSSProperties
  slot?: string
  children: ReactNode
}

export function M3IconButton({
  variant = 'standard',
  tone = 'default',
  size = 'md',
  selected = false,
  loading = false,
  disabled = false,
  onClick,
  title,
  'aria-label': ariaLabel,
  className,
  style,
  slot,
  children,
}: M3IconButtonProps) {
  let toneStyle: CSSProperties | undefined
  if (tone === 'danger') {
    toneStyle = variant === 'filled'
      ? ({ '--mtrl-sys-color-primary': 'var(--mtrl-sys-color-error)', '--mtrl-sys-color-on-primary': 'var(--mtrl-sys-color-on-error)' } as CSSProperties)
      : variant === 'tonal'
        ? ({ '--mtrl-sys-color-secondary-container': 'var(--mtrl-sys-color-error-container)', '--mtrl-sys-color-on-secondary-container': 'var(--mtrl-sys-color-on-error-container)' } as CSSProperties)
        : ({ color: 'var(--mtrl-sys-color-error)' } as CSSProperties)
  } else if (tone === 'primary' && variant === 'standard') {
    toneStyle = { color: 'var(--mtrl-sys-color-primary)' }
  }
  const mergedStyle = toneStyle || style ? { ...toneStyle, ...style } : undefined
  const classes = ['m3-icon-btn', size === 'sm' ? 'm3-icon-btn-sm' : '', className || ''].filter(Boolean).join(' ')
  const isDisabled = disabled || loading
  const iconHtml = loading
    ? renderIconHtml(<LoadingIndicator size={size === 'sm' ? 16 : 18} aria-label="Loading" />)
    : renderIconHtml(children)

  return (
    <IconButton
      variant={variant}
      size={size === 'sm' ? 'xs' : 's'}
      shape="round"
      icon={iconHtml}
      toggle={selected ? true : undefined}
      selected={selected || undefined}
      disabled={isDisabled || undefined}
      title={title}
      aria-label={ariaLabel ?? title}
      className={classes}
      style={mergedStyle}
      slot={slot}
      onClick={event => {
        if (isDisabled) return
        onClick?.(event)
      }}
    />
  )
}

export interface M3FabProps {
  variant?: 'primary' | 'secondary' | 'tertiary' | 'surface'
  size?: 'small' | 'default' | 'large'
  icon: ReactNode
  disabled?: boolean
  onClick?: MouseEventHandler<HTMLElement>
  title?: string
  'aria-label'?: string
  className?: string
  style?: CSSProperties
}

export function M3Fab({
  variant = 'primary',
  size = 'default',
  icon,
  disabled = false,
  onClick,
  title,
  'aria-label': ariaLabel,
  className,
  style,
}: M3FabProps) {
  return (
    <Fab
      variant={variant}
      size={size}
      icon={renderIconHtml(icon)}
      disabled={disabled || undefined}
      title={title}
      aria-label={ariaLabel ?? title}
      className={className}
      style={style}
      onClick={event => {
        if (disabled) return
        onClick?.(event)
      }}
    />
  )
}

export interface M3ExtendedFabProps {
  variant?: 'primary-container' | 'secondary-container' | 'tertiary-container' | 'primary' | 'secondary' | 'tertiary' | 'surface' | 'branded'
  size?: 'baseline' | 'small' | 'medium' | 'large'
  icon?: ReactNode
  disabled?: boolean
  onClick?: MouseEventHandler<HTMLElement>
  title?: string
  'aria-label'?: string
  className?: string
  style?: CSSProperties
  children: ReactNode
}

export function M3ExtendedFab({
  variant = 'primary',
  size = 'small',
  icon,
  disabled = false,
  onClick,
  title,
  'aria-label': ariaLabel,
  className,
  style,
  children,
}: M3ExtendedFabProps) {
  return (
    <ExtendedFab
      variant={variant}
      size={size}
      icon={renderIconHtml(icon)}
      disabled={disabled || undefined}
      title={title}
      aria-label={ariaLabel ?? title}
      className={className}
      style={style}
      onClick={event => {
        if (disabled) return
        onClick?.(event)
      }}
    >
      {children}
    </ExtendedFab>
  )
}

export interface M3SplitButtonProps {
  label: string
  icon?: ReactNode
  variant?: 'filled' | 'tonal' | 'outlined' | 'elevated'
  tone?: M3ButtonTone
  size?: M3ButtonSize
  loading?: boolean
  disabled?: boolean
  trailingLabel?: string
  groupLabel?: string
  items: M3MenuItemDef[]
  onClick?: () => void
  className?: string
  style?: CSSProperties
  'aria-label'?: string
}

export function M3SplitButton({
  label,
  icon,
  variant = 'outlined',
  tone = 'primary',
  size = 'md',
  loading = false,
  disabled = false,
  trailingLabel,
  groupLabel,
  items,
  onClick,
  className,
  style,
  'aria-label': ariaLabel,
}: M3SplitButtonProps) {
  const isDisabled = disabled || loading
  const toneStyle = buttonToneStyle(variant, tone)
  const mergedStyle = toneStyle || style ? { ...toneStyle, ...style } : undefined
  const leadingIconHtml = loading
    ? renderIconHtml(<Icon name="refresh" size={15} className="spin" />)
    : renderIconHtml(icon)

  return (
    <SplitButton
      label={label}
      icon={leadingIconHtml}
      variant={variant}
      size={mapButtonSize(size)}
      disabled={isDisabled || undefined}
      trailingLabel={trailingLabel}
      groupLabel={groupLabel}
      aria-label={ariaLabel}
      className={['m3-split-button', className || ''].filter(Boolean).join(' ')}
      style={mergedStyle}
      onClick={() => {
        if (isDisabled) return
        onClick?.()
      }}
      onClose={event => {
        event.stopPropagation()
      }}
      onSelect={event => {
        event.stopPropagation()
        const key = (event as CustomEvent<{ value: string | null }>).detail?.value
        const matched = items.find(item => item.key === key)
        if (matched && !matched.disabled) {
          matched.onClick()
        }
      }}
    >
      {items.map(item => (
        <React.Fragment key={item.key}>
          {item.dividerBefore && <MenuItem divider />}
          <MenuItem
            value={item.key}
            label={item.label}
            icon={renderIconHtml(item.icon)}
            disabled={item.disabled || undefined}
            className={item.danger ? 'm3-menu-item-danger' : undefined}
          />
        </React.Fragment>
      ))}
    </SplitButton>
  )
}

export interface M3FloatingToolbarProps {
  color?: 'standard' | 'vibrant'
  className?: string
  style?: CSSProperties
  'aria-label'?: string
  children: ReactNode
}

export function M3FloatingToolbar({
  color = 'standard',
  className,
  style,
  'aria-label': ariaLabel,
  children,
}: M3FloatingToolbarProps) {
  const toolbarRef = useRef<HTMLElement | null>(null)

  useEffect(() => {
    const el = toolbarRef.current
    if (!el || typeof window === 'undefined') return
    const root = document.documentElement
    const update = () => {
      const rect = el.getBoundingClientRect()
      if (rect.height > 0) {
        const clearance = Math.ceil(window.innerHeight - rect.top + 16)
        root.style.setProperty('--legado-batch-toolbar-clearance', `${clearance}px`)
      }
    }
    update()
    const raf = window.requestAnimationFrame(update)
    const observer = typeof ResizeObserver !== 'undefined' ? new ResizeObserver(update) : null
    observer?.observe(el)
    window.addEventListener('resize', update)
    return () => {
      window.cancelAnimationFrame(raf)
      observer?.disconnect()
      window.removeEventListener('resize', update)
      root.style.removeProperty('--legado-batch-toolbar-clearance')
    }
  }, [])

  return (
    <Toolbar
      ref={toolbarRef as never}
      variant="floating"
      color={color}
      aria-label={ariaLabel}
      className={['m3-floating-toolbar', className || ''].filter(Boolean).join(' ')}
      style={style}
    >
      {children}
    </Toolbar>
  )
}

export interface M3TextFieldHandle {
  focus: () => void
  blur: () => void
  select: () => void
  element: HTMLElement | null
}

export interface M3TextFieldProps {
  value: string
  onChange?: (value: string) => void
  label?: string
  placeholder?: string
  helper?: string
  variant?: 'outlined' | 'filled'
  density?: 'default' | 'compact'
  type?: 'text' | 'number' | 'password' | 'url' | 'email' | 'search' | 'tel'
  rows?: number
  autosize?: boolean
  minRows?: number
  maxRows?: number
  clearable?: boolean
  togglePassword?: boolean
  disabled?: boolean
  required?: boolean
  readonly?: boolean
  min?: number
  max?: number
  step?: number
  icon?: ReactNode
  endIcon?: ReactNode
  onKeyDown?: KeyboardEventHandler<HTMLElement>
  className?: string
  style?: CSSProperties
  'aria-label'?: string
  enterKeyHint?: 'enter' | 'done' | 'go' | 'next' | 'previous' | 'search' | 'send'
  autoComplete?: string
  spellCheck?: boolean
  autoFocus?: boolean
  name?: string
}

export const M3TextField = forwardRef<M3TextFieldHandle, M3TextFieldProps>(function M3TextField(
  {
    value,
    onChange,
    label,
    placeholder,
    helper,
    variant = 'outlined',
    density = 'default',
    type = 'text',
    rows,
    autosize,
    minRows,
    maxRows,
    clearable,
    togglePassword,
    disabled,
    required,
    readonly,
    min,
    max,
    step,
    icon,
    endIcon,
    onKeyDown,
    className,
    style,
    'aria-label': ariaLabel,
    enterKeyHint,
    autoComplete,
    spellCheck,
    autoFocus,
    name,
  },
  forwardedRef,
) {
  const hostRef = useRef<HTMLElement | null>(null)
  const [showPassword, setShowPassword] = useState(false)
  const isMultiline = Boolean(rows || autosize || minRows || maxRows)
  const wasAutosizeRef = useRef(Boolean(autosize))

  useImperativeHandle(forwardedRef, () => ({
    focus: () => {
      const el = hostRef.current as (HTMLElement & { focus?: () => void }) | null
      const inner = el?.shadowRoot?.querySelector('input, textarea') as HTMLElement | null
      if (inner) inner.focus()
      else el?.focus?.()
    },
    blur: () => {
      const el = hostRef.current as (HTMLElement & { blur?: () => void }) | null
      const inner = el?.shadowRoot?.querySelector('input, textarea') as HTMLElement | null
      if (inner) inner.blur()
      else el?.blur?.()
    },
    select: () => {
      const el = hostRef.current as (HTMLElement & { select?: () => void }) | null
      if (typeof el?.select === 'function') {
        el.select()
        return
      }
      const inner = el?.shadowRoot?.querySelector('input, textarea') as HTMLInputElement | HTMLTextAreaElement | null
      inner?.select?.()
    },
    get element() {
      return hostRef.current
    },
  }))

  useEffect(() => {
    if (!autoFocus) return
    const timer = window.setTimeout(() => {
      const el = hostRef.current
      const inner = el?.shadowRoot?.querySelector('input, textarea') as HTMLElement | null
      if (inner) inner.focus()
      else el?.focus()
    }, 60)
    return () => window.clearTimeout(timer)
  }, [autoFocus])

  // Keep numeric min/max/step and spellCheck synced to the underlying control inside shadow DOM.
  useEffect(() => {
    const syncControl = () => {
      const el = hostRef.current
      const inner = el?.shadowRoot?.querySelector('input, textarea') as HTMLInputElement | HTMLTextAreaElement | null
      if (!inner) return
      if (spellCheck !== undefined) inner.spellcheck = spellCheck
      if (!isMultiline && inner instanceof HTMLInputElement) {
        if (min !== undefined) inner.min = String(min)
        else inner.removeAttribute('min')
        if (max !== undefined) inner.max = String(max)
        else inner.removeAttribute('max')
        if (step !== undefined) inner.step = String(step)
        else inner.removeAttribute('step')
      }
    }
    syncControl()
    const raf = window.requestAnimationFrame(syncControl)
    return () => window.cancelAnimationFrame(raf)
  }, [isMultiline, min, max, step, type, spellCheck])

  // Static multiline row configuration (separated from value so user manual resize is preserved).
  useEffect(() => {
    if (!isMultiline) return
    const syncStatic = () => {
      const ta = hostRef.current?.shadowRoot?.querySelector('textarea') as HTMLTextAreaElement | null
      if (!ta) return
      const targetRows = rows ?? minRows ?? 3
      ta.rows = targetRows
      const minH = (minRows ?? rows ?? 2) * 24 + 36
      ta.style.minHeight = `${minH}px`
      if (!autosize) {
        if (wasAutosizeRef.current) {
          ta.style.height = ''
        }
        ta.style.overflowY = 'auto'
      }
      wasAutosizeRef.current = Boolean(autosize)
    }
    syncStatic()
    const raf = window.requestAnimationFrame(syncStatic)
    return () => window.cancelAnimationFrame(raf)
  }, [isMultiline, autosize, rows, minRows])

  // Dynamic autosize for multiline text fields — recomputes on both value and container width changes.
  useEffect(() => {
    if (!isMultiline || !autosize) return
    let lastWidth = -1
    const syncAutosize = () => {
      const ta = hostRef.current?.shadowRoot?.querySelector('textarea') as HTMLTextAreaElement | null
      if (!ta) return
      const minH = (minRows ?? rows ?? 2) * 24 + 36
      const maxH = maxRows ? maxRows * 24 + 36 : Infinity
      ta.style.minHeight = `${minH}px`
      ta.style.height = 'auto'
      const borderY = Math.max(0, ta.offsetHeight - ta.clientHeight)
      const scrollH = ta.scrollHeight
      const nextH = Math.max(minH, Math.min(maxH, (scrollH ? scrollH + borderY : minH)))
      ta.style.height = `${nextH}px`
      ta.style.overflowY = 'auto'
    }
    syncAutosize()
    const raf = window.requestAnimationFrame(syncAutosize)
    const el = hostRef.current
    const observer = typeof ResizeObserver !== 'undefined' && el
      ? new ResizeObserver(entries => {
          const width = entries[0]?.contentRect.width ?? el.getBoundingClientRect().width
          if (Math.abs(width - lastWidth) > 0.5) {
            lastWidth = width
            syncAutosize()
          }
        })
      : null
    if (el) {
      lastWidth = el.getBoundingClientRect().width
      observer?.observe(el)
    }
    return () => {
      window.cancelAnimationFrame(raf)
      observer?.disconnect()
    }
  }, [isMultiline, autosize, value, minRows, maxRows, rows])

  const effectiveType = isMultiline
    ? 'multiline'
    : type === 'password' && togglePassword && showPassword
      ? 'text'
      : type
  const showPasswordToggle = Boolean(!isMultiline && type === 'password' && togglePassword)
  const showClear = Boolean(!isMultiline && clearable && !showPasswordToggle && value.length > 0 && !disabled && !readonly)
  const hasInteractiveEndOverlay = Boolean(!showPasswordToggle && !showClear && endIcon)
  const builtInTrailingNode = showPasswordToggle
    ? <Icon name={showPassword ? 'eyeOff' : 'eye'} size={18} />
    : showClear
      ? <Icon name="close" size={18} />
      : undefined
  const trailingLabel = showPasswordToggle
    ? (showPassword ? '隐藏密码' : '显示密码')
    : showClear
      ? '清空'
      : undefined

  const handleTrailing = () => {
    if (showPasswordToggle) {
      setShowPassword(prev => !prev)
    } else if (showClear) {
      onChange?.('')
    }
  }

  const textFieldEl = (
    <TextField
      ref={hostRef as React.Ref<never>}
      name={name}
      variant={variant}
      density={density}
      type={effectiveType}
      label={label}
      value={value}
      placeholder={placeholder}
      supportingText={helper}
      leadingIcon={renderIconHtml(icon)}
      trailingIcon={renderIconHtml(builtInTrailingNode)}
      trailingIconLabel={trailingLabel}
      disabled={disabled || undefined}
      required={required || undefined}
      readonly={readonly || undefined}
      autocomplete={autoComplete}
      enterkeyhint={enterKeyHint}
      aria-label={ariaLabel ?? label ?? placeholder}
      className={[
        'm3-text-field',
        isMultiline ? 'm3-text-field-multiline' : '',
        hasInteractiveEndOverlay ? 'm3-text-field-has-trailing' : '',
        hasInteractiveEndOverlay ? '' : (className || ''),
      ].filter(Boolean).join(' ')}
      style={hasInteractiveEndOverlay ? undefined : style}
      onInput={event => {
        const next = (event as CustomEvent<{ value: string }>).detail?.value ?? ''
        onChange?.(next)
      }}
      onTrailing={handleTrailing}
      onKeyDown={onKeyDown}
    />
  )

  if (!hasInteractiveEndOverlay) {
    return textFieldEl
  }

  return (
    <div className={['m3-text-field-wrap', className || ''].filter(Boolean).join(' ')} style={style}>
      {textFieldEl}
      <span className="m3-text-field-trailing-overlay">{endIcon}</span>
    </div>
  )
})

export interface M3SelectOption {
  value: string
  label: string
  disabled?: boolean
}

export interface M3SelectProps {
  value: string
  onChange?: (value: string) => void
  options: M3SelectOption[]
  label?: string
  placeholder?: string
  variant?: 'outlined' | 'filled'
  density?: 'default' | 'compact'
  clearable?: boolean
  disabled?: boolean
  placement?: 'auto' | 'bottom' | 'top'
  className?: string
  style?: CSSProperties
  'aria-label'?: string
}

const M3_SELECT_EMPTY_SENTINEL = '__m3_select_empty__'

export function M3Select({
  value,
  onChange,
  options,
  label,
  placeholder,
  variant = 'outlined',
  density = 'default',
  clearable,
  disabled,
  placement = 'auto',
  className,
  style,
  'aria-label': ariaLabel,
}: M3SelectProps) {
  const wrapRef = useRef<HTMLDivElement | null>(null)
  const hasEmptyOption = options.some(opt => opt.value === '')
  const encodeValue = (v: string) => (v === '' && hasEmptyOption ? M3_SELECT_EMPTY_SENTINEL : v)
  const decodeValue = (v: string | null) => {
    if (v === null || v === M3_SELECT_EMPTY_SENTINEL) return ''
    return v
  }
  const encodedValue = encodeValue(value)
  const mappedPlacement = placement === 'top' ? 'top-start' : 'bottom-start'

  // Close the inner dropdown menu if its trigger scrolls outside the viewport or any clipping
  // ancestor — including Shadow DOM scroll containers like m-dialog's `.mtrl-dialog__content`.
  useEffect(() => {
    const wrap = wrapRef.current
    if (!wrap) return

    const getOpenMenu = (): (HTMLElement & { hidePopover?: () => void }) | null => {
      const host = wrap.querySelector('m-select') as HTMLElement | null
      const root = host?.shadowRoot
      if (!root) return null
      return root.querySelector('.mtrl-menu--open, .mtrl-menu:popover-open, m-menu[open]') as (HTMLElement & { hidePopover?: () => void }) | null
    }

    const collectScrollAncestors = (): { targets: EventTarget[]; clips: HTMLElement[] } => {
      const targets: EventTarget[] = []
      const clips: HTMLElement[] = []
      const seen = new Set<EventTarget>()
      const visited = new Set<Node>()
      let node: Node | null = wrap.parentNode
      while (node && node !== document && !visited.has(node)) {
        visited.add(node)
        if (node instanceof ShadowRoot) {
          if (!seen.has(node)) {
            seen.add(node)
            targets.push(node)
          }
          // Inspect scrollable elements inside the ShadowRoot containing our slot/host.
          const host = node.host
          const shadowEl: HTMLElement | null = (wrap.assignedSlot as HTMLElement | null) ?? null
          if (shadowEl) {
            let cur: Node | null = shadowEl.parentNode
            while (cur && cur !== node && !visited.has(cur)) {
              visited.add(cur)
              if (cur instanceof HTMLElement) {
                const cs = window.getComputedStyle(cur)
                if (/(auto|scroll|overlay|hidden|clip)/.test(cs.overflowY) || /(auto|scroll|overlay|hidden|clip)/.test(cs.overflowX)) {
                  clips.push(cur)
                  if (!seen.has(cur)) {
                    seen.add(cur)
                    targets.push(cur)
                  }
                }
              }
              cur = cur.parentNode
            }
          }
          // Also check standard dialog scrolling content inside m-dialog shadow root.
          if (host instanceof HTMLElement && host.localName.endsWith('-dialog')) {
            const dlgContent = node.querySelector('.mtrl-dialog__content') as HTMLElement | null
            if (dlgContent) {
              clips.push(dlgContent)
              if (!seen.has(dlgContent)) {
                seen.add(dlgContent)
                targets.push(dlgContent)
              }
            }
          }
          node = host.parentNode
          continue
        }
        if (node instanceof HTMLElement && node !== document.body && node !== document.documentElement) {
          const cs = window.getComputedStyle(node)
          if (/(auto|scroll|overlay|hidden|clip)/.test(cs.overflowY) || /(auto|scroll|overlay|hidden|clip)/.test(cs.overflowX)) {
            clips.push(node)
            if (!seen.has(node)) {
              seen.add(node)
              targets.push(node)
            }
          }
          // Light-DOM children projected into <m-dialog> scroll inside its ShadowRoot's `.mtrl-dialog__content`.
          if (node.shadowRoot && node.localName.endsWith('-dialog')) {
            const dlgContent = node.shadowRoot.querySelector('.mtrl-dialog__content') as HTMLElement | null
            if (dlgContent) {
              clips.push(dlgContent)
              if (!seen.has(dlgContent)) {
                seen.add(dlgContent)
                targets.push(dlgContent)
              }
            }
          }
        }
        node = node.parentNode
      }
      return { targets, clips }
    }

    let attachedTargets: EventTarget[] = []
    let activeClips: HTMLElement[] = []

    const closeMenu = (menu: HTMLElement & { hidePopover?: () => void; open?: boolean }) => {
      try {
        if (typeof menu.hidePopover === 'function') {
          menu.hidePopover()
          return
        }
      } catch {
        // Fall through to select-scoped close fallback.
      }
      // Dispatch Escape on the combobox input inside the select's shadow root
      // without mutating open state first, so Select keeps its internal state in sync
      // and the event never closes an outer dialog.
      const root = menu.getRootNode()
      if (root instanceof ShadowRoot) {
        const input = root.querySelector<HTMLInputElement>('input[role="combobox"]')
        if (!input) return
        const escapeEvent = new KeyboardEvent('keydown', {
          key: 'Escape',
          bubbles: true,
          cancelable: true,
          composed: false,
        })
        // Guard bubble phase on wrapper in case a browser ignores `composed: false`
        // on synthetic KeyboardEvents (observed in Firefox).
        const stopLeak = (e: Event) => {
          if (e === escapeEvent) e.stopPropagation()
        }
        wrap.addEventListener('keydown', stopLeak)
        try {
          input.dispatchEvent(escapeEvent)
        } finally {
          wrap.removeEventListener('keydown', stopLeak)
        }
      }
    }

    const isClippedOrOffscreen = (): boolean => {
      const rect = wrap.getBoundingClientRect()
      if (rect.width === 0 && rect.height === 0) return false
      const vh = window.innerHeight || document.documentElement.clientHeight || 800
      const vw = window.innerWidth || document.documentElement.clientWidth || 1200
      if (rect.bottom <= 0 || rect.top >= vh || rect.right <= 0 || rect.left >= vw) {
        return true
      }
      for (const container of activeClips) {
        if (!container.isConnected) continue
        const cr = container.getBoundingClientRect()
        if (cr.width <= 0 || cr.height <= 0) continue
        const cs = window.getComputedStyle(container)
        const clipsY = /(auto|scroll|overlay|hidden|clip)/.test(cs.overflowY)
        const clipsX = /(auto|scroll|overlay|hidden|clip)/.test(cs.overflowX)
        if (clipsY && (rect.bottom <= cr.top || rect.top >= cr.bottom)) return true
        if (clipsX && (rect.right <= cr.left || rect.left >= cr.right)) return true
      }
      return false
    }

    const handleScrollOrResize = (event: Event) => {
      const menu = getOpenMenu()
      if (!menu) return
      if (event.type === 'scroll') {
        const target = event.target
        if (target instanceof Node && (target === menu || menu.contains(target))) return
      }
      if (!isClippedOrOffscreen()) return
      closeMenu(menu)
    }

    const refreshAncestors = () => {
      for (const t of attachedTargets) {
        t.removeEventListener('scroll', handleScrollOrResize, { capture: true })
      }
      const { targets, clips } = collectScrollAncestors()
      attachedTargets = targets
      activeClips = clips
      for (const t of attachedTargets) {
        t.addEventListener('scroll', handleScrollOrResize, { capture: true, passive: true })
      }
    }

    refreshAncestors()
    wrap.addEventListener('pointerdown', refreshAncestors, { capture: true })
    wrap.addEventListener('focusin', refreshAncestors, { capture: true })
    window.addEventListener('scroll', handleScrollOrResize, { capture: true, passive: true })
    window.addEventListener('resize', handleScrollOrResize, { passive: true })
    return () => {
      for (const t of attachedTargets) {
        t.removeEventListener('scroll', handleScrollOrResize, { capture: true })
      }
      wrap.removeEventListener('pointerdown', refreshAncestors, { capture: true })
      wrap.removeEventListener('focusin', refreshAncestors, { capture: true })
      window.removeEventListener('scroll', handleScrollOrResize, { capture: true })
      window.removeEventListener('resize', handleScrollOrResize)
    }
  }, [])

  const showSelectClear = Boolean(clearable && value !== '' && !disabled)

  return (
    <div
      ref={wrapRef}
      className={['m3-select-wrap', showSelectClear ? 'm3-select-wrap-clearable' : '', className || ''].filter(Boolean).join(' ')}
      style={style}
    >
      <Select
        variant={variant}
        density={density}
        popupSurface="expressive"
        label={label ?? placeholder}
        value={encodedValue}
        disabled={disabled || undefined}
        placement={mappedPlacement}
        selectedIndicator="check"
        aria-label={ariaLabel ?? label ?? placeholder}
        style={{ width: '100%' }}
        onChange={event => {
          const raw = (event as CustomEvent<{ value: string | null }>).detail?.value ?? null
          if (raw === null && !clearable) {
            if (hasEmptyOption) {
              onChange?.('')
            }
            return
          }
          const next = decodeValue(raw)
          if (next !== value) {
            onChange?.(next)
          }
        }}
      >
        {options.map(opt => {
          const itemVal = opt.value === '' ? M3_SELECT_EMPTY_SENTINEL : opt.value
          return (
            <SelectOption
              key={itemVal}
              value={itemVal}
              label={opt.label}
              disabled={opt.disabled || undefined}
            />
          )
        })}
      </Select>
      {showSelectClear && (
        <button
          type="button"
          className="m3-select-clear-btn"
          aria-label="清空"
          title="清空"
          onClick={event => {
            event.stopPropagation()
            onChange?.('')
          }}
        >
          <Icon name="close" size={14} />
        </button>
      )}
    </div>
  )
}

const useIsomorphicLayoutEffect = typeof window !== 'undefined' ? useLayoutEffect : useEffect

// Reconcile document.body scroll locking across sequential, nested, and
// Suspense-deferred M3Dialog instances. Upstream material@3.20.2 defers
// `<m-dialog>` teardown to a microtask in `disconnectedCallback()` and stores
// `scrollLock` per instance without ref-counting. By omitting the initial
// client `open` attribute and calling `host.show()` in `useIsomorphicLayoutEffect`
// while temporarily presenting the true pre-dialog `savedBodyOverflow.value`,
// every managed `<m-dialog>` snapshots an unpoisoned `scrollLock` so upstream
// `releaseBackground()` restores the true pre-dialog overflow BEFORE any
// capture or bubble `close` listener runs.
type BodyOverflowSnapshot = { value: string; priority: string }
type MaterialDialogElement = HTMLElement & {
  show?: () => void
  component?: { isOpen?: () => boolean }
}

const openDialogTokens = new Set<symbol>()
const pendingTeardownHosts = new Set<HTMLElement>()
let savedBodyOverflow: BodyOverflowSnapshot | null = null
let scrollLockRafId: number | null = null

function readBodyOverflow(): BodyOverflowSnapshot {
  if (typeof document === 'undefined' || !document.body) {
    return { value: '', priority: '' }
  }
  return {
    value: document.body.style.getPropertyValue('overflow'),
    priority: document.body.style.getPropertyPriority('overflow'),
  }
}

function writeBodyOverflow(snapshot: BodyOverflowSnapshot): void {
  if (typeof document === 'undefined' || !document.body) return
  if (snapshot.value) {
    document.body.style.setProperty('overflow', snapshot.value, snapshot.priority)
  } else {
    document.body.style.removeProperty('overflow')
  }
}

function pruneDisconnectedDialogHosts(): void {
  for (const host of pendingTeardownHosts) {
    if (!host.isConnected) {
      pendingTeardownHosts.delete(host)
    }
  }
}

function hasExternalOpenDialogElement(): boolean {
  if (typeof document === 'undefined') return false
  const hosts = document.querySelectorAll('m-dialog')
  for (let i = 0; i < hosts.length; i += 1) {
    const host = hosts[i] as MaterialDialogElement
    if (pendingTeardownHosts.has(host)) continue
    if (typeof host.component?.isOpen === 'function') {
      if (host.component.isOpen()) return true
      continue
    }
    const inner = host.shadowRoot?.querySelector('dialog')
    if (inner ? inner.open : host.hasAttribute('open')) return true
  }
  return false
}

function releaseBodyOverflowOwnership(): void {
  savedBodyOverflow = null
  if (typeof window !== 'undefined' && scrollLockRafId !== null) {
    window.cancelAnimationFrame(scrollLockRafId)
    scrollLockRafId = null
  }
}

function shouldRestoreSavedBodyOverflow(snapshot: BodyOverflowSnapshot): boolean {
  if (hasExternalOpenDialogElement()) return false
  const current = readBodyOverflow()
  if (current.priority === 'important') {
    return false
  }
  if (pendingTeardownHosts.size === 0) {
    // Every managed `<m-dialog>` opened with an unpoisoned `scrollLock`, so
    // upstream `releaseBackground()` already restored `snapshot.value` (only
    // stripping `!important` if any). Only write back to restore a stripped
    // `!important` on the matching value; any other value was set externally.
    return snapshot.priority === 'important' && current.value === snapshot.value
  }
  // A Suspense-hidden `<m-dialog>` is still connected in the DOM and has not
  // run `releaseBackground()` yet, so unlock its `"hidden"` during the wait.
  return current.value === 'hidden' || current.value === snapshot.value
}

function applyDialogBodyScrollLock(finalizeIfIdle: boolean): void {
  if (typeof document === 'undefined' || !document.body) return
  pruneDisconnectedDialogHosts()
  if (openDialogTokens.size > 0) {
    if (savedBodyOverflow === null) {
      savedBodyOverflow = readBodyOverflow()
    }
    document.body.style.overflow = 'hidden'
    return
  }
  if (savedBodyOverflow !== null) {
    if (shouldRestoreSavedBodyOverflow(savedBodyOverflow)) {
      writeBodyOverflow(savedBodyOverflow)
    }
    if (finalizeIfIdle && pendingTeardownHosts.size === 0) {
      releaseBodyOverflowOwnership()
    }
  }
}

function scheduleDialogBodyScrollLockReconcile(): void {
  if (openDialogTokens.size > 0) {
    applyDialogBodyScrollLock(false)
  } else if (savedBodyOverflow === null && pendingTeardownHosts.size === 0) {
    return
  }
  // material's `<m-dialog>` defers `#teardown()` (and `releaseBackground()`) to
  // `queueMicrotask` inside `disconnectedCallback()`. Run a 2-hop microtask
  // barrier so hop 2 always executes strictly AFTER any tearing-down dialog
  // finishes, re-locking if another dialog is still open or releasing ownership
  // once idle and all connected hosts have detached.
  queueMicrotask(() => {
    applyDialogBodyScrollLock(false)
    queueMicrotask(() => {
      applyDialogBodyScrollLock(true)
    })
  })
  if (typeof window !== 'undefined' && scrollLockRafId === null) {
    scrollLockRafId = window.requestAnimationFrame(() => {
      scrollLockRafId = null
      applyDialogBodyScrollLock(true)
    })
  }
}

export interface M3DialogProps {
  open: boolean
  onClose: () => void
  headline?: ReactNode
  description?: ReactNode
  size?: 'sm' | 'md' | 'lg' | 'xl'
  fullscreen?: boolean
  closeOnEsc?: boolean
  closeOnOverlayClick?: boolean
  actions?: ReactNode
  zIndex?: number
  className?: string
  children: ReactNode
}

export function M3Dialog({
  open,
  onClose,
  headline,
  description,
  size = 'md',
  fullscreen = false,
  closeOnEsc = true,
  closeOnOverlayClick = true,
  actions,
  zIndex,
  className,
  children,
}: M3DialogProps) {
  const onCloseRef = useRef(onClose)
  onCloseRef.current = onClose
  const openRef = useRef(open)
  openRef.current = open
  const dialogHostRef = useRef<MaterialDialogElement | null>(null)
  const dialogTokenRef = useRef<symbol | null>(null)
  if (!dialogTokenRef.current) {
    dialogTokenRef.current = Symbol('m3-dialog')
  }

  const handleDialogHostRef = useCallback((node: HTMLElement | null) => {
    const previous = dialogHostRef.current
    dialogHostRef.current = node as MaterialDialogElement | null
    if (node) {
      pendingTeardownHosts.add(node)
      return
    }
    if (previous) {
      // Evacuate any active snackbar portal before React removes `<m-dialog>`
      // (covering `open={false}` where ref cleanup runs before layout cleanup).
      syncToastModalHost(previous)
      if (!previous.isConnected) {
        pendingTeardownHosts.delete(previous)
      }
      scheduleDialogBodyScrollLockReconcile()
    }
  }, [])

  useIsomorphicLayoutEffect(() => {
    const token = dialogTokenRef.current!
    if (!open) {
      if (openDialogTokens.delete(token)) {
        scheduleDialogBodyScrollLockReconcile()
      }
      return
    }
    pruneDisconnectedDialogHosts()
    if (savedBodyOverflow === null) {
      savedBodyOverflow = readBodyOverflow()
    }
    const host = dialogHostRef.current
    if (host) {
      pendingTeardownHosts.add(host)
      if (typeof host.show === 'function' && !host.component?.isOpen?.()) {
        // Present the true pre-dialog value before opening so upstream
        // `inertBackground()` captures an unpoisoned `scrollLock`.
        if (savedBodyOverflow.value) {
          document.body.style.setProperty('overflow', savedBodyOverflow.value)
        } else {
          document.body.style.removeProperty('overflow')
        }
        host.show()
      }
    }
    openDialogTokens.add(token)
    scheduleDialogBodyScrollLockReconcile()
    registerToastModalHost(host)
    syncToastModalHost()
    return () => {
      // Evacuate any active snackbar portal before React detaches `<m-dialog>`
      // so `<m-snackbar>` never loses `isConnected` and never tears down.
      syncToastModalHost(host)
      openDialogTokens.delete(token)
      scheduleDialogBodyScrollLockReconcile()
    }
  }, [open])

  useEffect(() => {
    if (!open) return
    const frame = window.requestAnimationFrame(() => syncToastModalHost())
    return () => {
      window.cancelAnimationFrame(frame)
      // Passive effect cleanup runs on actual unmount (including when React
      // Suspense unmounts a previously hidden subtree after a lazy chunk loads).
      scheduleDialogBodyScrollLockReconcile()
      window.requestAnimationFrame(() => syncToastModalHost())
    }
  }, [open])

  if (!open) return null

  const classes = ['m3-dialog', `m3-dialog-${size}`, fullscreen ? 'm3-dialog-fullscreen' : '', className || '']
    .filter(Boolean)
    .join(' ')
  const style = zIndex ? ({ '--z-index': zIndex } as CSSProperties) : undefined
  const materialSize = fullscreen
    ? 'fullscreen'
    : size === 'sm'
      ? 'small'
      : size === 'xl'
        ? 'fullwidth'
        : 'medium'

  return (
    <Dialog
      ref={handleDialogHostRef}
      {...(typeof window === 'undefined' ? { open } : {})}
      size={materialSize}
      fullscreen={fullscreen || undefined}
      subtitle={typeof description === 'string' ? description : undefined}
      noCloseOnEscape={!closeOnEsc || undefined}
      noCloseOnScrimClick={!closeOnOverlayClick || undefined}
      headline={headline != null ? <span className="m3-dialog-headline">{headline}</span> : undefined}
      actions={actions ? <div className="m3-dialog-actions">{actions}</div> : undefined}
      className={classes}
      style={style}
      onOpen={event => {
        if (event.target !== event.currentTarget) return
        if (openRef.current && dialogTokenRef.current) {
          if (dialogHostRef.current) {
            pendingTeardownHosts.add(dialogHostRef.current)
          }
          if (savedBodyOverflow === null) {
            savedBodyOverflow = readBodyOverflow()
          }
          openDialogTokens.add(dialogTokenRef.current)
          scheduleDialogBodyScrollLockReconcile()
        }
        registerToastModalHost(dialogHostRef.current)
        syncToastModalHost()
      }}
      onClose={event => {
        // Ignore bubbled `close` events from nested overlays (e.g. m-menu inside dialog).
        if (event.target !== event.currentTarget) return
        const closingHost = dialogHostRef.current
        if (closingHost) {
          pendingTeardownHosts.delete(closingHost)
        }
        if (dialogTokenRef.current) {
          openDialogTokens.delete(dialogTokenRef.current)
        }
        pruneDisconnectedDialogHosts()
        if (openDialogTokens.size === 0 && pendingTeardownHosts.size === 0) {
          // Every managed host captured an unpoisoned `scrollLock`, so upstream
          // `releaseBackground()` already restored `savedBodyOverflow.value`
          // before any capture or bubble `close` listener ran. Only put back a
          // stripped `!important` if unchanged, then release ownership immediately.
          applyDialogBodyScrollLock(true)
        } else {
          scheduleDialogBodyScrollLockReconcile()
        }
        syncToastModalHost(closingHost)
        onCloseRef.current()
        window.requestAnimationFrame(() => syncToastModalHost())
      }}
    >
      <div className="m3-dialog-body">
        {description && typeof description !== 'string' && (
          <div className="m3-body-sm m3-muted" style={{ marginBottom: 12 }}>{description}</div>
        )}
        {children}
      </div>
    </Dialog>
  )
}

export interface M3DrawerProps {
  open: boolean
  onClose: () => void
  placement?: 'left' | 'right'
  headline?: ReactNode
  'aria-label'?: string
  className?: string
  style?: CSSProperties
  children: ReactNode
}

export function M3Drawer({
  open,
  onClose,
  placement = 'right',
  headline,
  'aria-label': ariaLabel,
  className,
  style,
  children,
}: M3DrawerProps) {
  const sideSheetRef = useRef<HTMLElement | null>(null)
  const triggerFocusRef = useRef<HTMLElement | null>(null)
  const openRef = useRef(open)
  openRef.current = open
  const onCloseRef = useRef(onClose)
  onCloseRef.current = onClose

  useIsomorphicLayoutEffect(() => {
    if (!open) return undefined
    const host = sideSheetRef.current
    registerToastModalHost(host)
    syncToastModalHost()
    return () => {
      syncToastModalHost(host)
    }
  }, [open])

  useEffect(() => {
    if (open) {
      if (!triggerFocusRef.current) {
        const active = document.activeElement
        if (active instanceof HTMLElement && active !== document.body) {
          triggerFocusRef.current = active
        }
      }
      const raf = window.requestAnimationFrame(() => syncToastModalHost())
      return () => {
        window.cancelAnimationFrame(raf)
        window.requestAnimationFrame(() => syncToastModalHost())
        const prev = triggerFocusRef.current
        triggerFocusRef.current = null
        if (prev && prev.isConnected) {
          window.requestAnimationFrame(() => {
            if (prev.isConnected && document.activeElement !== prev) {
              prev.focus()
            }
          })
        }
      }
    }
    return undefined
  }, [open])

  return (
    <SideSheet
      ref={node => {
        sideSheetRef.current = node as HTMLElement | null
      }}
      open={open}
      modal
      position={placement === 'left' ? 'start' : 'end'}
      width={360}
      headline={headline}
      noCloseButton={!headline || undefined}
      aria-label={ariaLabel ?? (typeof headline === 'string' ? headline : '侧边栏')}
      className={['m3-side-sheet', className || ''].filter(Boolean).join(' ')}
      style={style}
      onClose={event => {
        event.stopPropagation()
        syncToastModalHost(sideSheetRef.current)
        if (openRef.current) onCloseRef.current()
      }}
    >
      {open ? children : null}
    </SideSheet>
  )
}

export interface M3TabItem {
  value: string
  label: string
  icon?: ReactNode
  badge?: number
}

export interface M3TabsProps {
  value: string
  onChange?: (value: string) => void
  tabs: M3TabItem[]
  variant?: 'primary' | 'secondary'
  fullWidth?: boolean
  className?: string
  children?: ReactNode
}

export function M3Tabs({
  value,
  onChange,
  tabs,
  variant = 'primary',
  fullWidth = false,
  className,
  children,
}: M3TabsProps) {
  const onChangeRef = useRef(onChange)
  onChangeRef.current = onChange

  return (
    <div className={['m3-tabs-wrap', className || ''].filter(Boolean).join(' ')}>
      <Tabs
        variant={variant}
        value={value}
        scrollable={!fullWidth || undefined}
        className="m3-tabs"
        onChange={event => {
          const next = (event as CustomEvent<{ value: string | null }>).detail?.value
          if (next) onChangeRef.current?.(next)
        }}
      >
        {tabs.map(tab => (
          <Tab
            key={tab.value}
            value={tab.value}
            label={tab.label}
            icon={renderIconHtml(tab.icon)}
            badge={typeof tab.badge === 'number' && tab.badge > 0 ? (tab.badge > 99 ? '99+' : String(tab.badge)) : undefined}
          />
        ))}
      </Tabs>
      {children}
    </div>
  )
}

export interface M3SegmentedOption<T extends string = string> {
  value: T
  label: string
  icon?: ReactNode
  disabled?: boolean
}

export interface M3SegmentedProps<T extends string = string> {
  value: T
  onChange: (value: T) => void
  options: M3SegmentedOption<T>[]
  size?: 'xs' | 's' | 'm'
  required?: boolean
  fullWidth?: boolean
  className?: string
  'aria-label'?: string
}

/**
 * Material 3 Expressive Connected Button Group (replaces deprecated SegmentedButton).
 */
export function M3Segmented<T extends string = string>({
  value,
  onChange,
  options,
  size = 's',
  required = false,
  fullWidth = false,
  className,
  'aria-label': ariaLabel,
}: M3SegmentedProps<T>) {
  const onChangeRef = useRef(onChange)
  onChangeRef.current = onChange

  return (
    <ButtonGroup
      kind="connected"
      variant="tonal"
      selection="single"
      size={size}
      shape="round"
      required={required}
      equalWidth={fullWidth || undefined}
      value={value}
      aria-label={ariaLabel}
      className={['m3-connected-group', fullWidth ? 'm3-connected-group-full' : '', className || ''].filter(Boolean).join(' ')}
      onChange={event => {
        const raw = (event as CustomEvent<{ value: string | string[] | null }>).detail?.value
        const next = Array.isArray(raw) ? raw[0] : raw
        if (next && next !== value) onChangeRef.current(next as T)
      }}
    >
      {options.map(opt => (
        <ButtonGroupItem
          key={opt.value}
          value={opt.value}
          label={opt.label}
          icon={renderIconHtml(opt.icon)}
          disabled={opt.disabled || undefined}
          selected={opt.value === value}
        />
      ))}
    </ButtonGroup>
  )
}

function flattenChipLabel(node: ReactNode): string {
  if (node === null || node === undefined || typeof node === 'boolean') return ''
  if (typeof node === 'string' || typeof node === 'number') return String(node)
  if (Array.isArray(node)) return node.map(flattenChipLabel).join('')
  if (React.isValidElement<{ children?: ReactNode }>(node)) {
    return flattenChipLabel(node.props.children)
  }
  return ''
}

function findChipDataValueFromEvent(event: React.MouseEvent<HTMLElement>): { value: string; disabled: boolean; isRemove: boolean } | null {
  const path = event.nativeEvent.composedPath()
  let isRemove = false
  for (let i = 0; i < path.length; i += 1) {
    const node = path[i]
    if (!(node instanceof HTMLElement)) continue
    if (node.classList.contains('mtrl-chip__remove')) {
      isRemove = true
    }
    if (node.classList.contains('mtrl-chip')) {
      const value = node.getAttribute('data-value')
      if (value !== null) {
        return { value, disabled: node.classList.contains('mtrl-chip--disabled'), isRemove }
      }
    }
  }
  return null
}

export interface M3ChipSetItem {
  key: string
  label: ReactNode
  variant?: 'assist' | 'filter' | 'input' | 'suggestion'
  selected?: boolean
  selectable?: boolean
  deletable?: boolean
  elevated?: boolean
  disabled?: boolean
  icon?: ReactNode
  endIcon?: ReactNode
  title?: string
  onClick?: () => void
  onDelete?: () => void
}

export interface M3ChipSetProps {
  items: M3ChipSetItem[]
  selection?: 'single' | 'multiple' | 'none'
  selectionRequired?: boolean
  scrollable?: boolean
  'aria-label'?: string
  className?: string
  style?: CSSProperties
}

export function M3ChipSet({
  items,
  selection = 'single',
  selectionRequired = false,
  scrollable = false,
  'aria-label': ariaLabel,
  className,
  style,
}: M3ChipSetProps) {
  const chipsRef = useRef<(HTMLElement & { value?: string | string[] }) | null>(null)
  const seenKeys = new Map<string, number>()
  const encodedItems = items.map(item => {
    const base = `k_${encodeURIComponent(item.key)}`
    const count = seenKeys.get(base) ?? 0
    seenKeys.set(base, count + 1)
    const internalValue = count === 0 ? base : `${base}~${count}`
    const requestedVariant = item.deletable ? 'input' as const : (item.variant ?? 'filter')
    const effectiveSelectable = item.deletable
      ? (item.selectable ?? false)
      : (item.selectable ?? (requestedVariant === 'filter'))
    // Native `filter` chips always toggle selection and emit `change`. Map
    // non-selectable filter chips to `assist` so they act as a single-fire action
    // without retaining a selected state or double-invoking `onClick`.
    const effectiveVariant = requestedVariant === 'filter' && !effectiveSelectable
      ? 'assist' as const
      : requestedVariant
    return {
      ...item,
      internalValue,
      effectiveVariant,
      effectiveSelectable,
    }
  })

  const isMulti = selection === 'multiple'
  const selectedEncoded = encodedItems
    .filter(item => item.effectiveSelectable && item.selected)
    .map(item => item.internalValue)

  const latestRef = useRef({ encodedItems, selectedEncoded, isMulti })
  latestRef.current = { encodedItems, selectedEncoded, isMulti }

  const controlledValue = selection === 'none'
    ? ''
    : isMulti
      ? selectedEncoded
      : (selectedEncoded[0] ?? '')

  const itemKeysSignature = encodedItems.map(item => item.internalValue).join('\u0000')
  const selectedSignature = selectedEncoded.join('\u0000')

  // Sync controlled selection after MutationObserver adds dynamically appended
  // `<m-chip>` children (upstream `addChip` initializes newly added chips unselected),
  // and keep scrollable `.mtrl-chips__container` out of Firefox's Tab order so the
  // chip set occupies a single Tab stop per MD3 Chips accessibility guidelines.
  useIsomorphicLayoutEffect(() => {
    const host = chipsRef.current
    if (!host) return
    let cancelled = false
    const syncScrollContainerTabIndex = () => {
      if (!scrollable) return
      const container = host.shadowRoot?.querySelector<HTMLElement>('.mtrl-chips__container')
      if (container && container.getAttribute('tabindex') !== '-1') {
        container.setAttribute('tabindex', '-1')
      }
    }
    const syncValue = () => {
      if (cancelled || !host.isConnected) return
      host.value = controlledValue
      syncScrollContainerTabIndex()
    }
    syncValue()
    queueMicrotask(syncValue)
    let observer: MutationObserver | null = null
    if (scrollable && host.shadowRoot && typeof MutationObserver !== 'undefined') {
      observer = new MutationObserver(() => {
        syncScrollContainerTabIndex()
      })
      observer.observe(host.shadowRoot, { childList: true, subtree: true })
    }
    return () => {
      cancelled = true
      observer?.disconnect()
    }
  }, [itemKeysSignature, selectedSignature, isMulti, selection, scrollable])

  return (
    <Chips
      ref={node => {
        chipsRef.current = node as (HTMLElement & { value?: string | string[] }) | null
      }}
      selection={isMulti ? 'multiple' : 'single'}
      selectionRequired={selectionRequired || undefined}
      scrollable={scrollable || undefined}
      aria-label={ariaLabel}
      value={controlledValue as string}
      className={['m3-chips-set', className || ''].filter(Boolean).join(' ')}
      style={style}
      onChange={event => {
        const { encodedItems: currentItems, selectedEncoded: prevSelected, isMulti: multi } = latestRef.current
        const raw = (event as CustomEvent<{ value: string | string[] | null }>).detail?.value
        if (multi) {
          const nextArr = Array.isArray(raw) ? raw : (raw ? [raw] : [])
          const prevSet = new Set(prevSelected)
          const nextSet = new Set(nextArr)
          let changedKey: string | undefined
          for (const key of nextSet) {
            if (!prevSet.has(key)) {
              changedKey = key
              break
            }
          }
          if (!changedKey) {
            for (const key of prevSet) {
              if (!nextSet.has(key)) {
                changedKey = key
                break
              }
            }
          }
          if (changedKey) {
            const target = currentItems.find(item => item.internalValue === changedKey)
            if (target && !target.disabled && target.effectiveSelectable) target.onClick?.()
          }
        } else {
          const nextKey = Array.isArray(raw) ? (raw[0] ?? null) : raw
          const prevKey = prevSelected[0] ?? null
          const targetKey = nextKey ?? prevKey
          if (targetKey) {
            const target = currentItems.find(item => item.internalValue === targetKey)
            if (target && !target.disabled && target.effectiveSelectable) target.onClick?.()
          }
        }
      }}
      onClick={event => {
        const hit = findChipDataValueFromEvent(event)
        if (!hit || hit.disabled || hit.isRemove) return
        const target = latestRef.current.encodedItems.find(item => item.internalValue === hit.value)
        if (!target || target.disabled) return
        // Non-selectable chips (assist, suggestion, or non-selectable input) do
        // not emit `change`, so dispatch their action from the composed click.
        if (!target.effectiveSelectable || target.effectiveVariant === 'assist' || target.effectiveVariant === 'suggestion') {
          target.onClick?.()
        }
      }}
      onRemove={event => {
        const chipValue = (event as CustomEvent<{ chipValue?: string }>).detail?.chipValue
        if (!chipValue) return
        const target = latestRef.current.encodedItems.find(item => item.internalValue === chipValue)
        if (target && !target.disabled) target.onDelete?.()
      }}
    >
      {encodedItems.map(item => (
        <Chip
          key={item.key}
          value={item.internalValue}
          label={flattenChipLabel(item.label)}
          variant={item.effectiveVariant}
          selectable={item.effectiveVariant === 'input' ? (item.effectiveSelectable ? 'true' : 'false') : undefined}
          removeLabel={item.effectiveVariant === 'input' ? '删除' : undefined}
          icon={renderIconHtml(item.icon)}
          trailingIcon={renderIconHtml(item.endIcon)}
          elevated={item.elevated || undefined}
          disabled={item.disabled || undefined}
          title={item.title}
        />
      ))}
    </Chips>
  )
}

export interface M3ChipProps {
  value?: string
  variant?: 'assist' | 'filter' | 'input' | 'suggestion'
  selected?: boolean
  selectable?: boolean
  deletable?: boolean
  elevated?: boolean
  disabled?: boolean
  icon?: ReactNode
  endIcon?: ReactNode
  onClick?: () => void
  onDelete?: () => void
  className?: string
  style?: CSSProperties
  title?: string
  children: ReactNode
}

export function M3Chip({
  value,
  variant = 'filter',
  selected = false,
  selectable,
  deletable = false,
  elevated = false,
  disabled = false,
  icon,
  endIcon,
  onClick,
  onDelete,
  className,
  style,
  title,
  children,
}: M3ChipProps) {
  const itemKey = value ?? (flattenChipLabel(children) || 'item')
  return (
    <M3ChipSet
      selection="single"
      className={['m3-chips-single', className || ''].filter(Boolean).join(' ')}
      style={style}
      items={[
        {
          key: itemKey,
          label: children,
          variant,
          selected,
          selectable,
          deletable,
          elevated,
          disabled,
          icon,
          endIcon,
          title,
          onClick,
          onDelete,
        },
      ]}
    />
  )
}

export interface M3SwitchProps {
  checked: boolean
  onChange: (checked: boolean) => void
  disabled?: boolean
  label?: string
  'aria-label'?: string
  className?: string
}

export function M3Switch({ checked, onChange, disabled, label, 'aria-label': ariaLabel, className }: M3SwitchProps) {
  const control = (
    <Switch
      checked={checked}
      disabled={disabled || undefined}
      aria-label={ariaLabel ?? label}
      className={className}
      onChange={event => {
        const next = (event as CustomEvent<{ checked: boolean }>).detail?.checked ?? !checked
        onChange(Boolean(next))
      }}
    />
  )

  if (!label) return control
  return (
    <label className="m3-control-label">
      {control}
      <span>{label}</span>
    </label>
  )
}

export interface M3CheckboxProps {
  checked: boolean
  indeterminate?: boolean
  onChange: (checked: boolean) => void
  disabled?: boolean
  label?: ReactNode
  'aria-label'?: string
  className?: string
  onClick?: MouseEventHandler<HTMLElement>
}

export function M3Checkbox({
  checked,
  indeterminate = false,
  onChange,
  disabled,
  label,
  'aria-label': ariaLabel,
  className,
  onClick,
}: M3CheckboxProps) {
  const labelText = typeof label === 'string' || typeof label === 'number' ? String(label) : undefined

  const checkbox = (
    <Checkbox
      checked={checked}
      indeterminate={Boolean(indeterminate)}
      disabled={disabled || undefined}
      aria-label={ariaLabel ?? labelText}
      className={className}
      onClick={onClick}
      onChange={event => {
        const next = (event as CustomEvent<{ checked: boolean }>).detail?.checked ?? !checked
        onChange(Boolean(next))
      }}
    >
      {labelText}
    </Checkbox>
  )

  if (label && labelText === undefined) {
    return (
      <label className="m3-control-label" onClick={onClick}>
        {checkbox}
        <span>{label}</span>
      </label>
    )
  }

  return checkbox
}

export interface M3SliderProps {
  value: number
  min: number
  max: number
  step?: number
  onChange: (value: number) => void
  disabled?: boolean
  nolabel?: boolean
  'aria-label'?: string
  className?: string
}

export function M3Slider({
  value,
  min,
  max,
  step = 1,
  onChange,
  disabled,
  nolabel,
  'aria-label': ariaLabel,
  className,
}: M3SliderProps) {
  return (
    <Slider
      value={value}
      min={min}
      max={max}
      step={step}
      ticks={step > 0 && (max - min) / step <= 16 ? true : undefined}
      showValue={!nolabel || undefined}
      disabled={disabled || undefined}
      aria-label={ariaLabel}
      className={className}
      onInput={event => {
        const next = (event as CustomEvent<{ value: number }>).detail?.value
        if (typeof next === 'number' && Number.isFinite(next)) {
          onChange(next)
        }
      }}
      onChange={event => {
        const next = (event as CustomEvent<{ value: number }>).detail?.value
        if (typeof next === 'number' && Number.isFinite(next)) {
          onChange(next)
        }
      }}
    />
  )
}

export interface M3MenuItemDef {
  key: string
  label: string
  icon?: ReactNode
  danger?: boolean
  disabled?: boolean
  dividerBefore?: boolean
  onClick: () => void
}

export interface M3DropdownMenuProps {
  trigger: ReactNode
  items: M3MenuItemDef[]
  placement?: 'auto' | 'bottom-start' | 'bottom-end' | 'top-start' | 'top-end'
  className?: string
}

export function M3DropdownMenu({
  trigger,
  items,
  placement = 'bottom-end',
  className,
}: M3DropdownMenuProps) {
  const triggerRef = useRef<HTMLSpanElement | null>(null)
  const menuRef = useRef<HTMLElement | null>(null)
  const escapeDismissRef = useRef(false)
  const [open, setOpen] = useState(false)
  const [anchorEl, setAnchorEl] = useState<HTMLElement | null>(null)

  useIsomorphicLayoutEffect(() => {
    const host = menuRef.current
    if (!host) return
    host.inert = !open
  }, [open])

  useIsomorphicLayoutEffect(() => {
    if (!open || typeof document === 'undefined') {
      escapeDismissRef.current = false
      return
    }
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        escapeDismissRef.current = true
      } else if (event.key === 'Tab') {
        escapeDismissRef.current = false
      }
    }
    const handlePointerDown = () => {
      escapeDismissRef.current = false
    }
    document.addEventListener('keydown', handleKeyDown, true)
    document.addEventListener('pointerdown', handlePointerDown, true)
    return () => {
      document.removeEventListener('keydown', handleKeyDown, true)
      document.removeEventListener('pointerdown', handlePointerDown, true)
    }
  }, [open])

  const toggle = useCallback((event: React.MouseEvent<HTMLElement>) => {
    event.stopPropagation()
    setAnchorEl(triggerRef.current)
    setOpen(prev => !prev)
  }, [])

  return (
    <span className={['m3-dropdown-root', className || ''].filter(Boolean).join(' ')}>
      <span
        ref={triggerRef}
        className="m3-dropdown-trigger"
        onClick={toggle}
      >
        {trigger}
      </span>
      <Menu
        ref={menuRef as never}
        open={open}
        anchor={anchorEl ?? undefined}
        position={placement === 'auto' ? 'bottom-end' : placement}
        variant="vertical"
        color="standard"
        dense
        onOpen={event => {
          event.stopPropagation()
          escapeDismissRef.current = false
          if (menuRef.current) menuRef.current.inert = false
          setOpen(true)
        }}
        onClose={event => {
          event.stopPropagation()
          const closedByEscape = escapeDismissRef.current
          escapeDismissRef.current = false
          const menuHost = menuRef.current
          if (menuHost) menuHost.inert = true
          setOpen(false)
          if (closedByEscape) {
            const triggerControl = triggerRef.current?.querySelector<HTMLElement>(
              'm-icon-button:not([disabled]), m-button:not([disabled]), button:not([disabled]), [tabindex]:not([tabindex="-1"])',
            )
            window.requestAnimationFrame(() => {
              const now = document.activeElement
              if (!now || now === document.body || now === document.documentElement || now === menuHost) {
                triggerControl?.focus({ preventScroll: true })
              }
            })
          }
        }}
        onSelect={event => {
          event.stopPropagation()
          escapeDismissRef.current = false
          const key = (event as CustomEvent<{ value: string }>).detail?.value
          const matched = items.find(item => item.key === key)
          if (menuRef.current) menuRef.current.inert = true
          setOpen(false)
          const triggerControl = triggerRef.current?.querySelector<HTMLElement>(
            'm-icon-button:not([disabled]), m-button:not([disabled]), button:not([disabled]), [tabindex]:not([tabindex="-1"])',
          )
          triggerControl?.focus()
          if (matched && !matched.disabled) {
            matched.onClick()
          }
        }}
      >
        {items.map(item => (
          <React.Fragment key={item.key}>
            {item.dividerBefore && <MenuItem divider />}
            <MenuItem
              value={item.key}
              label={item.label}
              icon={renderIconHtml(item.icon)}
              disabled={item.disabled || undefined}
              className={item.danger ? 'm3-menu-item-danger' : undefined}
            />
          </React.Fragment>
        ))}
      </Menu>
    </span>
  )
}

export type M3BadgeColor = 'error' | 'primary' | 'secondary' | 'tertiary' | 'success' | 'warning' | 'info'

export interface M3BadgeProps {
  label?: string | number
  max?: number
  variant?: 'small' | 'large'
  color?: M3BadgeColor
  visible?: boolean
  className?: string
  style?: CSSProperties
  'aria-label'?: string
}

export function M3Badge({
  label,
  max,
  variant = 'large',
  color = 'primary',
  visible = true,
  className,
  style,
  'aria-label': ariaLabel,
}: M3BadgeProps) {
  const text = label === undefined || label === null ? '' : String(label)
  return (
    <Badge
      label={text}
      max={max}
      variant={variant}
      color={color}
      visible={visible}
      aria-label={ariaLabel}
      className={['m3-badge', className || ''].filter(Boolean).join(' ')}
      style={style}
    />
  )
}

export type M3TagTone = 'primary' | 'secondary' | 'tertiary' | 'success' | 'warning' | 'error' | 'neutral' | 'comic' | 'audio'

export interface M3TagProps {
  tone?: M3TagTone
  variant?: 'tonal' | 'filled' | 'outlined'
  size?: 'xs' | 'sm'
  icon?: ReactNode
  className?: string
  style?: CSSProperties
  title?: string
  children: ReactNode
}

export function M3Tag({
  tone = 'neutral',
  variant = 'tonal',
  size = 'sm',
  icon,
  className,
  style,
  title,
  children,
}: M3TagProps) {
  const classes = ['m3-tag', `m3-tag-${variant}`, `m3-tag-${tone}`, size === 'xs' ? 'm3-tag-xs' : '', className || '']
    .filter(Boolean)
    .join(' ')
  return (
    <span className={classes} style={style} title={title}>
      {icon && <span className="m3-tag-icon">{icon}</span>}
      <span className="m3-tag-label">{children}</span>
    </span>
  )
}

export interface M3AlertProps {
  tone?: 'error' | 'warning' | 'info' | 'success'
  icon?: ReactNode
  title?: ReactNode
  action?: ReactNode
  className?: string
  style?: CSSProperties
  children?: ReactNode
}

export function M3Alert({
  tone = 'info',
  icon,
  title,
  action,
  className,
  style,
  children,
}: M3AlertProps) {
  return (
    <Card
      variant="filled"
      fullWidth
      noRipple
      className={['m3-card', 'm3-alert-card', `m3-alert-${tone}`, className || ''].filter(Boolean).join(' ')}
      style={style}
    >
      <div role={tone === 'error' ? 'alert' : 'status'} className="m3-alert">
        {icon && <span className="m3-alert-icon">{icon}</span>}
        <div className="m3-alert-body">
          {title && <div className="m3-alert-title">{title}</div>}
          {children && <div className="m3-alert-content">{children}</div>}
        </div>
        {action && <div className="m3-alert-action">{action}</div>}
      </div>
    </Card>
  )
}

export interface M3CardProps {
  variant?: 'outlined' | 'filled' | 'elevated'
  clickable?: boolean
  onClick?: MouseEventHandler<HTMLElement>
  className?: string
  style?: CSSProperties
  children: ReactNode
}

function normalizeCssLength(value: string | number | undefined): string | undefined {
  if (value === undefined) return undefined
  return typeof value === 'number' ? `${value}px` : value
}

export function M3Card({
  variant = 'outlined',
  clickable = false,
  onClick,
  className,
  style,
  children,
}: M3CardProps) {
  let hostStyle: (CSSProperties & Record<string, string | number | undefined>) | undefined
  if (style) {
    const {
      padding,
      paddingTop,
      paddingRight,
      paddingBottom,
      paddingLeft,
      paddingInline,
      paddingBlock,
      borderColor,
      backgroundColor,
      color,
      ...rest
    } = style
    hostStyle = { ...rest }
    const normPadding = normalizeCssLength(padding)
    if (normPadding !== undefined) hostStyle['--legado-card-padding'] = normPadding
    if (paddingTop !== undefined) hostStyle['--legado-card-padding-top'] = normalizeCssLength(paddingTop)
    if (paddingRight !== undefined) hostStyle['--legado-card-padding-right'] = normalizeCssLength(paddingRight)
    if (paddingBottom !== undefined) hostStyle['--legado-card-padding-bottom'] = normalizeCssLength(paddingBottom)
    if (paddingLeft !== undefined) hostStyle['--legado-card-padding-left'] = normalizeCssLength(paddingLeft)
    if (paddingInline !== undefined) hostStyle['--legado-card-padding-inline'] = normalizeCssLength(paddingInline)
    if (paddingBlock !== undefined) hostStyle['--legado-card-padding-block'] = normalizeCssLength(paddingBlock)
    if (borderColor !== undefined) hostStyle['--legado-card-border-color'] = borderColor
    if (backgroundColor !== undefined) hostStyle['--legado-card-bg'] = backgroundColor
    if (color !== undefined) hostStyle['--legado-card-color'] = color
  }

  return (
    <Card
      variant={variant}
      clickable={clickable || undefined}
      fullWidth
      className={['m3-card', `m3-card-${variant}`, className || ''].filter(Boolean).join(' ')}
      style={hostStyle}
      onClick={onClick}
    >
      {children}
    </Card>
  )
}

export function M3Divider({
  orientation = 'horizontal',
  className,
  style,
}: {
  orientation?: 'horizontal' | 'vertical'
  className?: string
  style?: CSSProperties
}) {
  return <Divider orientation={orientation} className={className} style={style} />
}

export function M3Avatar({
  children,
  size = 40,
  className,
  style,
}: {
  children: ReactNode
  size?: number
  className?: string
  style?: CSSProperties
}) {
  return (
    <span
      className={['m3-avatar', className || ''].filter(Boolean).join(' ')}
      style={{ width: size, height: size, fontSize: Math.max(12, Math.round(size * 0.4)), ...style }}
    >
      {children}
    </span>
  )
}

export function M3List({
  className,
  style,
  children,
}: {
  className?: string
  style?: CSSProperties
  children: ReactNode
}) {
  return (
    <div role="list" className={['m3-list', className || ''].filter(Boolean).join(' ')} style={style}>
      {children}
    </div>
  )
}

export function M3ListItem({
  active = false,
  clickable = false,
  rounded = false,
  icon,
  endIcon,
  description,
  onClick,
  className,
  style,
  children,
}: {
  active?: boolean
  clickable?: boolean
  rounded?: boolean
  icon?: ReactNode
  endIcon?: ReactNode
  description?: ReactNode
  onClick?: MouseEventHandler<HTMLElement>
  className?: string
  style?: CSSProperties
  children: ReactNode
}) {
  const isInteractive = Boolean(clickable || onClick)
  return (
    <div
      role="listitem"
      className={[
        'm3-list-item',
        active ? 'm3-list-item-active' : '',
        rounded ? 'm3-list-item-rounded' : '',
        isInteractive ? 'm3-list-item-clickable' : '',
        className || '',
      ].filter(Boolean).join(' ')}
      style={style}
    >
      {icon && <span className="m3-list-item-icon">{icon}</span>}
      {isInteractive ? (
        <button type="button" className="m3-list-item-trigger" onClick={onClick}>
          <span className="m3-list-item-content">
            <span className="m3-list-item-headline">{children}</span>
            {description && <span className="m3-list-item-desc">{description}</span>}
          </span>
        </button>
      ) : (
        <span className="m3-list-item-content">
          <span className="m3-list-item-headline">{children}</span>
          {description && <span className="m3-list-item-desc">{description}</span>}
        </span>
      )}
      {endIcon && <span className="m3-list-item-end">{endIcon}</span>}
    </div>
  )
}

export interface M3SegmentedListItem {
  value: string
  headline: string
  supportingText?: string
  leadingIcon?: ReactNode
  trailingText?: string
  trailingIcon?: ReactNode
  disabled?: boolean
}

export interface M3SegmentedListProps {
  items: M3SegmentedListItem[]
  value?: string
  disabled?: boolean
  tone?: 'surface' | 'surface-container'
  danger?: boolean
  onActivate?: (value: string) => void
  className?: string
  style?: CSSProperties
  'aria-label'?: string
}

export function M3SegmentedList({
  items,
  value,
  disabled = false,
  tone = 'surface-container',
  danger = false,
  onActivate,
  className,
  style,
  'aria-label': ariaLabel,
}: M3SegmentedListProps) {
  const listRef = useRef<(HTMLElement & { value?: string | null }) | null>(null)

  return (
    <List
      ref={listRef as never}
      variant="segmented"
      tone={tone}
      selection="single"
      value={value ?? ''}
      disabled={disabled || undefined}
      aria-label={ariaLabel}
      className={[
        'm3-segmented-list',
        danger ? 'm3-segmented-list-danger' : '',
        className || '',
      ].filter(Boolean).join(' ')}
      style={style}
      onActivate={event => {
        if (disabled) return
        const activated = (event as CustomEvent<{ value?: string }>).detail?.value
        if (value === undefined && listRef.current) {
          listRef.current.value = ''
        }
        if (typeof activated === 'string') {
          onActivate?.(activated)
        }
      }}
    >
      {items.map(item => (
        <ListItem
          key={item.value}
          value={item.value}
          headline={item.headline}
          supportingText={item.supportingText}
          leadingIcon={renderIconHtml(item.leadingIcon)}
          trailingText={item.trailingText}
          trailingIcon={renderIconHtml(item.trailingIcon)}
          disabled={disabled || item.disabled || undefined}
        />
      ))}
    </List>
  )
}

export function M3Collapse({
  summary,
  defaultOpen = false,
  className,
  style,
  children,
}: {
  summary: ReactNode
  defaultOpen?: boolean
  className?: string
  style?: CSSProperties
  children: ReactNode
}) {
  return (
    <Card
      variant="outlined"
      fullWidth
      noRipple
      className={['m3-card', 'm3-collapse-card', className || ''].filter(Boolean).join(' ')}
      style={style}
    >
      <details open={defaultOpen || undefined} className="m3-collapse">
        <summary className="m3-collapse-summary">
          <span className="m3-collapse-label">{summary}</span>
          <span className="m3-collapse-chevron" aria-hidden="true">
            <Icon name="chevronDown" size={18} />
          </span>
        </summary>
        <Divider />
        <div className="m3-collapse-body">{children}</div>
      </details>
    </Card>
  )
}

export function M3Progress({
  value,
  max = 100,
  indeterminate = false,
  shape = 'wavy',
  className,
  style,
  'aria-label': ariaLabel,
}: {
  value?: number
  max?: number
  indeterminate?: boolean
  shape?: 'flat' | 'wavy'
  className?: string
  style?: CSSProperties
  'aria-label'?: string
}) {
  return (
    <Progress
      variant="linear"
      shape={shape}
      thickness="thin"
      value={indeterminate ? undefined : value}
      max={indeterminate ? undefined : max}
      indeterminate={Boolean(indeterminate)}
      aria-label={ariaLabel}
      className={className}
      style={{ width: '100%', ...style }}
    />
  )
}

export function M3Spinner({
  size = 24,
  label = 'Loading',
  contained = false,
  className,
}: {
  size?: number
  label?: string
  contained?: boolean
  className?: string
}) {
  return (
    <LoadingIndicator
      size={size}
      contained={contained || undefined}
      aria-label={label}
      className={['m3-loading-indicator', className || ''].filter(Boolean).join(' ')}
      style={{ flexShrink: 0 }}
    />
  )
}

export function M3EmptyState({
  icon,
  title,
  action,
  className,
}: {
  icon: ReactNode
  title: ReactNode
  action?: ReactNode
  className?: string
}) {
  return (
    <Card
      variant="filled"
      fullWidth
      noRipple
      className={['m3-card', 'm3-empty-card', className || ''].filter(Boolean).join(' ')}
    >
      <div className="m3-empty">
        <div className="m3-empty-icon">{icon}</div>
        <div className="m3-empty-title">{title}</div>
        {action && <div className="m3-empty-action">{action}</div>}
      </div>
    </Card>
  )
}
