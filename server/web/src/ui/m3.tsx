import React, {
  forwardRef,
  useEffect,
  useImperativeHandle,
  useRef,
  useState,
  type CSSProperties,
  type KeyboardEventHandler,
  type MouseEventHandler,
  type ReactNode,
} from 'react'
import type { Checkbox as MduiCheckboxEl } from 'mdui/components/checkbox.js'
import type { Chip as MduiChipEl } from 'mdui/components/chip.js'
import type { Dialog as MduiDialogEl } from 'mdui/components/dialog.js'
import type { Dropdown as MduiDropdownEl } from 'mdui/components/dropdown.js'
import type { NavigationDrawer as MduiDrawerEl } from 'mdui/components/navigation-drawer.js'
import type { SegmentedButtonGroup as MduiSegmentedGroupEl } from 'mdui/components/segmented-button-group.js'
import type { Select as MduiSelectEl } from 'mdui/components/select.js'
import type { Slider as MduiSliderEl } from 'mdui/components/slider.js'
import type { Switch as MduiSwitchEl } from 'mdui/components/switch.js'
import type { Tabs as MduiTabsEl } from 'mdui/components/tabs.js'
import type { TextField as MduiTextFieldEl } from 'mdui/components/text-field.js'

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
        '--mdui-color-primary': 'var(--mdui-color-error)',
        '--mdui-color-on-primary': 'var(--mdui-color-on-error)',
      } as CSSProperties
    }
    if (variant === 'tonal') {
      return {
        '--mdui-color-secondary-container': 'var(--mdui-color-error-container)',
        '--mdui-color-on-secondary-container': 'var(--mdui-color-on-error-container)',
      } as CSSProperties
    }
    return {
      '--mdui-color-primary': 'var(--mdui-color-error)',
    } as CSSProperties
  }
  if (tone === 'neutral') {
    if (variant === 'outlined' || variant === 'text') {
      return {
        '--mdui-color-primary': 'var(--mdui-color-on-surface)',
      } as CSSProperties
    }
    if (variant === 'tonal') {
      return {
        '--mdui-color-secondary-container': 'var(--mdui-color-surface-container-high)',
        '--mdui-color-on-secondary-container': 'var(--mdui-color-on-surface)',
      } as CSSProperties
    }
  }
  return undefined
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
  const mergedStyle = toneStyle || style ? { ...toneStyle, ...style } : undefined
  const classes = ['m3-btn', size !== 'md' ? `m3-btn-${size}` : '', className || ''].filter(Boolean).join(' ')
  const isDisabled = disabled || loading

  return (
    <mdui-button
      variant={variant}
      type={type}
      href={href}
      target={target}
      loading={loading || undefined}
      disabled={isDisabled || undefined}
      full-width={fullWidth || undefined}
      className={classes}
      style={mergedStyle}
      title={title}
      aria-label={ariaLabel}
      slot={slot}
      onClick={event => {
        if (isDisabled) return
        onClick?.(event)
      }}
    >
      {icon && <span slot="icon" className="m3-slot-icon">{icon}</span>}
      {children}
      {endIcon && <span slot="end-icon" className="m3-slot-icon">{endIcon}</span>}
    </mdui-button>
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
      ? ({ '--mdui-color-primary': 'var(--mdui-color-error)', '--mdui-color-on-primary': 'var(--mdui-color-on-error)' } as CSSProperties)
      : variant === 'tonal'
        ? ({ '--mdui-color-secondary-container': 'var(--mdui-color-error-container)', '--mdui-color-on-secondary-container': 'var(--mdui-color-on-error-container)' } as CSSProperties)
        : ({ color: 'rgb(var(--mdui-color-error))' } as CSSProperties)
  } else if (tone === 'primary' && variant === 'standard') {
    toneStyle = { color: 'rgb(var(--mdui-color-primary))' }
  }
  const mergedStyle = toneStyle || style ? { ...toneStyle, ...style } : undefined
  const classes = ['m3-icon-btn', size === 'sm' ? 'm3-icon-btn-sm' : '', className || ''].filter(Boolean).join(' ')
  const isDisabled = disabled || loading

  return (
    <mdui-button-icon
      variant={variant}
      selected={selected || undefined}
      loading={loading || undefined}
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
    >
      <span className="m3-slot-icon">{children}</span>
    </mdui-button-icon>
  )
}

export interface M3TextFieldHandle {
  focus: () => void
  blur: () => void
  select: () => void
  element: MduiTextFieldEl | null
}

export interface M3TextFieldProps {
  value: string
  onChange?: (value: string) => void
  label?: string
  placeholder?: string
  helper?: string
  variant?: 'outlined' | 'filled'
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
  const elRef = useRef<MduiTextFieldEl | null>(null)
  const onChangeRef = useRef(onChange)
  onChangeRef.current = onChange

  useImperativeHandle(forwardedRef, () => ({
    focus: () => elRef.current?.focus(),
    blur: () => elRef.current?.blur(),
    select: () => elRef.current?.select(),
    get element() {
      return elRef.current
    },
  }))

  useEffect(() => {
    const el = elRef.current
    if (!el) return
    if (el.value !== value) {
      el.value = value
    }
  }, [value])

  useEffect(() => {
    const el = elRef.current
    if (!el) return
    const handleInput = () => {
      onChangeRef.current?.(el.value)
    }
    const handleClear = () => {
      onChangeRef.current?.('')
    }
    el.addEventListener('input', handleInput)
    el.addEventListener('clear', handleClear)
    return () => {
      el.removeEventListener('input', handleInput)
      el.removeEventListener('clear', handleClear)
    }
  }, [])

  useEffect(() => {
    if (!autoFocus) return
    const timer = window.setTimeout(() => elRef.current?.focus(), 60)
    return () => window.clearTimeout(timer)
  }, [autoFocus])

  return (
    <mdui-text-field
      ref={elRef as unknown as React.Ref<HTMLElement>}
      variant={variant}
      type={type}
      name={name}
      label={label}
      placeholder={placeholder}
      helper={helper}
      rows={rows}
      autosize={autosize || undefined}
      min-rows={minRows}
      max-rows={maxRows}
      clearable={clearable || undefined}
      toggle-password={togglePassword || undefined}
      disabled={disabled || undefined}
      required={required || undefined}
      readonly={readonly || undefined}
      min={min}
      max={max}
      step={step}
      enterkeyhint={enterKeyHint}
      autocomplete={autoComplete}
      spellcheck={spellCheck}
      aria-label={ariaLabel ?? label ?? placeholder}
      className={className}
      style={style}
      onKeyDown={onKeyDown}
    >
      {icon && <span slot="icon" className="m3-slot-icon">{icon}</span>}
      {endIcon && <span slot="end-icon" className="m3-slot-icon">{endIcon}</span>}
    </mdui-text-field>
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
  clearable,
  disabled,
  placement = 'auto',
  className,
  style,
  'aria-label': ariaLabel,
}: M3SelectProps) {
  const elRef = useRef<MduiSelectEl | null>(null)
  const onChangeRef = useRef(onChange)
  onChangeRef.current = onChange
  const placementPropRef = useRef(placement)
  placementPropRef.current = placement
  const [resolvedPlacement, setResolvedPlacement] = useState<'bottom' | 'top'>('bottom')
  const hasEmptyOption = options.some(opt => opt.value === '')
  const encodeValue = (v: string) => (v === '' && hasEmptyOption ? M3_SELECT_EMPTY_SENTINEL : v)
  const decodeValue = (v: string) => (v === M3_SELECT_EMPTY_SENTINEL ? '' : v)

  const stateRef = useRef({ value, hasEmptyOption, clearable: Boolean(clearable) })
  stateRef.current = { value, hasEmptyOption, clearable: Boolean(clearable) }

  const encodedValue = encodeValue(value)

  useEffect(() => {
    const el = elRef.current
    if (!el) return
    if (el.value !== encodedValue) {
      el.value = encodedValue
    }
  }, [encodedValue, options])

  useEffect(() => {
    const el = elRef.current as (MduiSelectEl & { updateComplete?: Promise<boolean> }) | null
    if (!el) return

    type MduiDropdownEl = HTMLElement & {
      open?: boolean
      updateComplete?: Promise<boolean>
      updatePositioner?: () => void
    }

    let isMenuOpen = false
    let listenersAttached = false
    let relayoutRaf = 0
    let attachedScrollTargets: EventTarget[] = []
    let activeClipContainers: HTMLElement[] = []

    const getMenu = () => el.shadowRoot?.querySelector('mdui-menu') as HTMLElement | null
    const getDropdown = () =>
      el.shadowRoot?.querySelector('mdui-dropdown') as MduiDropdownEl | null

    const blurActiveInsideSelect = () => {
      const shadowActive = el.shadowRoot?.activeElement as HTMLElement | null
      if (shadowActive && typeof shadowActive.blur === 'function') {
        shadowActive.blur()
      }
      const active = document.activeElement as HTMLElement | null
      if (
        active &&
        (active === el ||
          el.contains(active) ||
          (active.assignedSlot != null && el.contains(active.assignedSlot))) &&
        typeof active.blur === 'function'
      ) {
        active.blur()
      }
    }

    const closeDropdown = (blurTrigger = false) => {
      if (blurTrigger) {
        blurActiveInsideSelect()
      }
      const dropdown = getDropdown()
      if (dropdown?.open) {
        dropdown.open = false
      }
    }

    const collectScrollAncestors = () => {
      const targets: EventTarget[] = []
      const clipContainers: HTMLElement[] = []
      const seenTargets = new Set<EventTarget>()
      const visitedNodes = new Set<Node>([el])
      const queue: Node[] = []

      const enqueue = (node: Node | null | undefined) => {
        if (node && !visitedNodes.has(node)) {
          visitedNodes.add(node)
          queue.push(node)
        }
      }

      const addTarget = (target: EventTarget | null | undefined) => {
        if (target && !seenTargets.has(target)) {
          seenTargets.add(target)
          targets.push(target)
        }
      }

      if (el.assignedSlot) enqueue(el.assignedSlot)
      enqueue(el.parentNode)

      while (queue.length > 0) {
        const node = queue.shift()!
        if (
          node instanceof HTMLElement &&
          node !== document.documentElement &&
          node !== document.body
        ) {
          const { overflowY, overflowX } = window.getComputedStyle(node)
          const hasScrollableOverflow =
            /(auto|scroll|overlay)/.test(overflowY) || /(auto|scroll|overlay)/.test(overflowX)
          if (hasScrollableOverflow) {
            addTarget(node)
            clipContainers.push(node)
          }
          if (node.assignedSlot) enqueue(node.assignedSlot)
        }
        if (node instanceof ShadowRoot) {
          addTarget(node)
          enqueue(node.host)
        } else {
          enqueue(node.parentNode)
        }
      }

      return { targets, clipContainers }
    }

    const syncMenuConstraints = () => {
      const rect = el.getBoundingClientRect()
      const viewportH = window.innerHeight || document.documentElement.clientHeight || 800
      const viewportW = window.innerWidth || document.documentElement.clientWidth || 1200
      const margin = 12
      const spaceBelow = Math.max(0, viewportH - rect.bottom - margin)
      const spaceAbove = Math.max(0, rect.top - margin)
      const requested = placementPropRef.current

      // Always keep select menus anchored directly above or below the trigger; never let
      // mdui-dropdown's "auto" fallback jump sideways to right/left when lists are long.
      const nextPlacement: 'bottom' | 'top' =
        requested === 'bottom' || requested === 'top'
          ? requested
          : spaceBelow >= 220 || spaceBelow >= spaceAbove
            ? 'bottom'
            : 'top'

      const available = nextPlacement === 'bottom' ? spaceBelow : spaceAbove
      const maxMenuHeight = Math.max(0, Math.min(360, Math.floor(available)))
      const outOfViewport =
        rect.width === 0 && rect.height === 0
          ? false
          : rect.bottom <= 0 || rect.top >= viewportH || rect.right <= 0 || rect.left >= viewportW

      el.style.setProperty('--m3-select-menu-max-height', `${maxMenuHeight}px`)
      el.style.setProperty('--m3-select-menu-padding-y', available < 48 ? '0px' : '0.5rem')
      if (el.placement !== nextPlacement) {
        el.placement = nextPlacement
      }
      setResolvedPlacement(prev => (prev === nextPlacement ? prev : nextPlacement))

      return { available, outOfViewport, rect }
    }

    const isClippedByScrollContainers = (rect: DOMRect) => {
      if (rect.width === 0 && rect.height === 0) return false
      return activeClipContainers.some(container => {
        if (!container.isConnected) return false
        const cRect = container.getBoundingClientRect()
        if (cRect.width === 0 && cRect.height === 0) return false
        const { overflowY, overflowX } = window.getComputedStyle(container)
        const clipsY =
          /(auto|scroll|overlay)/.test(overflowY) &&
          (rect.bottom <= cRect.top || rect.top >= cRect.bottom)
        const clipsX =
          /(auto|scroll|overlay)/.test(overflowX) &&
          (rect.right <= cRect.left || rect.left >= cRect.right)
        return clipsY || clipsX
      })
    }

    const schedulePositionSync = () => {
      if (relayoutRaf) {
        window.cancelAnimationFrame(relayoutRaf)
      }
      relayoutRaf = window.requestAnimationFrame(() => {
        relayoutRaf = 0
        void (async () => {
          if (!isMenuOpen || !el.isConnected) return
          const dropdown = getDropdown()
          if (!dropdown?.open) return
          await el.updateComplete
          await dropdown.updateComplete
          if (!isMenuOpen || !el.isConnected || !dropdown.open) return
          dropdown.updatePositioner?.()
        })()
      })
    }

    const scrollSelectedIntoView = () => {
      if (!isMenuOpen || !el.isConnected) return
      const dropdown = getDropdown()
      if (dropdown && !dropdown.open) return
      const menu = getMenu()
      if (!menu || menu.scrollHeight <= menu.clientHeight) return
      const selectedItem = Array.from(el.querySelectorAll('mdui-menu-item')).find(
        item => item.hasAttribute('selected'),
      ) as HTMLElement | undefined
      if (!selectedItem) return

      const menuRect = menu.getBoundingClientRect()
      const itemRect = selectedItem.getBoundingClientRect()
      if (menuRect.height <= 0 || itemRect.height <= 0) return

      const edgePad = 4
      if (itemRect.top < menuRect.top + edgePad || itemRect.bottom > menuRect.bottom - edgePad) {
        const itemCenter = itemRect.top + itemRect.height / 2
        const menuCenter = menuRect.top + menuRect.height / 2
        const maxScroll = Math.max(0, menu.scrollHeight - menu.clientHeight)
        menu.scrollTop = Math.max(
          0,
          Math.min(maxScroll, menu.scrollTop + (itemCenter - menuCenter)),
        )
      }
    }

    const handleOpenLayoutChange = (event: Event) => {
      if (!isMenuOpen || !el.isConnected) return
      if (event.type === 'scroll') {
        const menu = getMenu()
        const target = event.target
        if (menu && (target === menu || (target instanceof Node && menu.contains(target)))) {
          return
        }
      }

      const { available, outOfViewport, rect } = syncMenuConstraints()
      if (outOfViewport || isClippedByScrollContainers(rect) || available < 16) {
        isMenuOpen = false
        detachOpenListeners()
        closeDropdown(true)
        return
      }
      schedulePositionSync()
    }

    const attachOpenListeners = () => {
      if (listenersAttached) return
      listenersAttached = true
      const { targets, clipContainers } = collectScrollAncestors()
      activeClipContainers = clipContainers
      attachedScrollTargets = targets
      window.addEventListener('resize', handleOpenLayoutChange)
      window.addEventListener('scroll', handleOpenLayoutChange, { capture: true, passive: true })
      for (const target of attachedScrollTargets) {
        target.addEventListener('scroll', handleOpenLayoutChange, { capture: true, passive: true })
      }
    }

    const detachOpenListeners = () => {
      if (relayoutRaf) {
        window.cancelAnimationFrame(relayoutRaf)
        relayoutRaf = 0
      }
      if (!listenersAttached) return
      listenersAttached = false
      window.removeEventListener('resize', handleOpenLayoutChange)
      window.removeEventListener('scroll', handleOpenLayoutChange, { capture: true })
      for (const target of attachedScrollTargets) {
        target.removeEventListener('scroll', handleOpenLayoutChange, { capture: true })
      }
      attachedScrollTargets = []
      activeClipContainers = []
    }

    const handleOpen = (event: Event) => {
      const { available, outOfViewport } = syncMenuConstraints()
      if (outOfViewport || available < 16) {
        event.preventDefault()
        isMenuOpen = false
        detachOpenListeners()
        queueMicrotask(() => closeDropdown(true))
        return
      }
      isMenuOpen = true
      attachOpenListeners()
      schedulePositionSync()
    }

    const handleClose = () => {
      isMenuOpen = false
      detachOpenListeners()
    }

    const handlePreOpenSync = () => {
      syncMenuConstraints()
    }

    const handleChange = () => {
      const raw = Array.isArray(el.value) ? (el.value[0] ?? '') : (el.value ?? '')
      const { value: curVal, hasEmptyOption: hasEmpty, clearable: isClearable } = stateRef.current
      // mdui-menu 单选模式下再次点击已选项会反选为空串：非 clearable 时保持当前值，有空值选项时回到哨兵值
      if (raw === '' && !isClearable) {
        if (hasEmpty) {
          if (el.value !== M3_SELECT_EMPTY_SENTINEL) el.value = M3_SELECT_EMPTY_SENTINEL
          if (curVal !== '') onChangeRef.current?.('')
          return
        }
        if (curVal !== '') {
          el.value = curVal
          return
        }
      }
      const next = decodeValue(raw)
      if (next !== curVal) {
        onChangeRef.current?.(next)
      }
    }

    syncMenuConstraints()
    el.addEventListener('pointerdown', handlePreOpenSync, { capture: true })
    el.addEventListener('click', handlePreOpenSync, { capture: true })
    el.addEventListener('keydown', handlePreOpenSync, { capture: true })
    el.addEventListener('focus', handlePreOpenSync)
    el.addEventListener('open', handleOpen)
    el.addEventListener('opened', scrollSelectedIntoView)
    el.addEventListener('close', handleClose)
    el.addEventListener('closed', handleClose)
    el.addEventListener('change', handleChange)
    return () => {
      isMenuOpen = false
      detachOpenListeners()
      el.removeEventListener('pointerdown', handlePreOpenSync, { capture: true })
      el.removeEventListener('click', handlePreOpenSync, { capture: true })
      el.removeEventListener('keydown', handlePreOpenSync, { capture: true })
      el.removeEventListener('focus', handlePreOpenSync)
      el.removeEventListener('open', handleOpen)
      el.removeEventListener('opened', scrollSelectedIntoView)
      el.removeEventListener('close', handleClose)
      el.removeEventListener('closed', handleClose)
      el.removeEventListener('change', handleChange)
    }
  }, [])

  const effectivePlacement = placement === 'auto' ? resolvedPlacement : placement

  return (
    <mdui-select
      ref={elRef as unknown as React.Ref<HTMLElement>}
      variant={variant}
      label={label}
      placeholder={placeholder}
      value={encodedValue}
      clearable={clearable || undefined}
      disabled={disabled || undefined}
      placement={effectivePlacement}
      aria-label={ariaLabel ?? label ?? placeholder}
      className={className}
      style={style}
    >
      {options.map(opt => {
        const itemVal = opt.value === '' ? M3_SELECT_EMPTY_SENTINEL : opt.value
        return (
          <mdui-menu-item key={itemVal} value={itemVal} disabled={opt.disabled || undefined}>
            {opt.label}
          </mdui-menu-item>
        )
      })}
    </mdui-select>
  )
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
  const elRef = useRef<MduiDialogEl | null>(null)
  const onCloseRef = useRef(onClose)
  onCloseRef.current = onClose

  useEffect(() => {
    if (!open) return
    const el = elRef.current
    if (!el) return
    const frame = window.requestAnimationFrame(() => {
      if (elRef.current) elRef.current.open = true
    })
    const handleClose = (event: Event) => {
      if (event.target !== el) return
      onCloseRef.current()
    }
    el.addEventListener('close', handleClose)
    return () => {
      window.cancelAnimationFrame(frame)
      el.removeEventListener('close', handleClose)
    }
  }, [open])

  if (!open) return null

  const classes = ['m3-dialog', `m3-dialog-${size}`, className || ''].filter(Boolean).join(' ')
  const style = zIndex ? ({ '--z-index': zIndex } as CSSProperties) : undefined

  return (
    <mdui-dialog
      ref={elRef as unknown as React.Ref<HTMLElement>}
      fullscreen={fullscreen || undefined}
      close-on-esc={closeOnEsc || undefined}
      close-on-overlay-click={closeOnOverlayClick || undefined}
      className={classes}
      style={style}
    >
      {headline && <span slot="headline">{headline}</span>}
      {description && <span slot="description">{description}</span>}
      <div className="m3-dialog-body">{children}</div>
      {actions && (
        <div slot="action" className="m3-dialog-actions">
          {actions}
        </div>
      )}
    </mdui-dialog>
  )
}

export interface M3DrawerProps {
  open: boolean
  onClose: () => void
  placement?: 'left' | 'right'
  className?: string
  style?: CSSProperties
  children: ReactNode
}

export function M3Drawer({
  open,
  onClose,
  placement = 'right',
  className,
  style,
  children,
}: M3DrawerProps) {
  const elRef = useRef<MduiDrawerEl | null>(null)
  const onCloseRef = useRef(onClose)
  onCloseRef.current = onClose

  useEffect(() => {
    if (!open) return
    const el = elRef.current
    if (!el) return
    const frame = window.requestAnimationFrame(() => {
      if (elRef.current) elRef.current.open = true
    })
    const handleClose = (event: Event) => {
      if (event.target !== el) return
      onCloseRef.current()
    }
    el.addEventListener('close', handleClose)
    return () => {
      window.cancelAnimationFrame(frame)
      el.removeEventListener('close', handleClose)
    }
  }, [open])

  if (!open) return null

  return (
    <mdui-navigation-drawer
      ref={elRef as unknown as React.Ref<HTMLElement>}
      modal
      close-on-esc
      close-on-overlay-click
      placement={placement}
      className={['m3-drawer', className || ''].filter(Boolean).join(' ')}
      style={style}
    >
      {children}
    </mdui-navigation-drawer>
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
  const elRef = useRef<MduiTabsEl | null>(null)
  const onChangeRef = useRef(onChange)
  onChangeRef.current = onChange

  useEffect(() => {
    const el = elRef.current
    if (!el) return
    if (el.value !== value) {
      el.value = value
    }
  }, [value])

  useEffect(() => {
    const el = elRef.current
    if (!el) return
    const handleChange = () => {
      if (el.value) onChangeRef.current?.(el.value)
    }
    el.addEventListener('change', handleChange)
    return () => el.removeEventListener('change', handleChange)
  }, [])

  return (
    <mdui-tabs
      ref={elRef as unknown as React.Ref<HTMLElement>}
      variant={variant}
      placement="top-start"
      value={value}
      full-width={fullWidth || undefined}
      className={['m3-tabs', className || ''].filter(Boolean).join(' ')}
    >
      {tabs.map(tab => (
        <mdui-tab key={tab.value} value={tab.value} inline>
          {tab.icon && <span slot="icon" className="m3-slot-icon">{tab.icon}</span>}
          <span>{tab.label}</span>
          {typeof tab.badge === 'number' && tab.badge > 0 && (
            <mdui-badge slot="badge">{tab.badge > 99 ? '99+' : tab.badge}</mdui-badge>
          )}
        </mdui-tab>
      ))}
      {children}
    </mdui-tabs>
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
  fullWidth?: boolean
  className?: string
  'aria-label'?: string
}

export function M3Segmented<T extends string = string>({
  value,
  onChange,
  options,
  fullWidth = false,
  className,
  'aria-label': ariaLabel,
}: M3SegmentedProps<T>) {
  const elRef = useRef<MduiSegmentedGroupEl | null>(null)
  const onChangeRef = useRef(onChange)
  onChangeRef.current = onChange

  useEffect(() => {
    const el = elRef.current
    if (!el) return
    if (el.value !== value) {
      el.value = value
    }
  }, [value])

  useEffect(() => {
    const el = elRef.current
    if (!el) return
    const handleChange = () => {
      const next = Array.isArray(el.value) ? el.value[0] : el.value
      if (next) onChangeRef.current(next as T)
    }
    el.addEventListener('change', handleChange)
    return () => el.removeEventListener('change', handleChange)
  }, [])

  return (
    <mdui-segmented-button-group
      ref={elRef as unknown as React.Ref<HTMLElement>}
      selects="single"
      value={value}
      full-width={fullWidth || undefined}
      aria-label={ariaLabel}
      className={className}
    >
      {options.map(opt => (
        <mdui-segmented-button
          key={opt.value}
          value={opt.value}
          disabled={opt.disabled || undefined}
        >
          {opt.icon && <span slot="icon" className="m3-slot-icon">{opt.icon}</span>}
          {opt.label}
        </mdui-segmented-button>
      ))}
    </mdui-segmented-button-group>
  )
}

export interface M3ChipProps {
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
  const elRef = useRef<MduiChipEl | null>(null)
  const onDeleteRef = useRef(onDelete)
  onDeleteRef.current = onDelete

  useEffect(() => {
    const el = elRef.current
    if (!el) return
    if (el.selected !== selected) {
      el.selected = selected
    }
  }, [selected])

  useEffect(() => {
    const el = elRef.current
    if (!el) return
    const handleDelete = (event: Event) => {
      event.stopPropagation()
      onDeleteRef.current?.()
    }
    el.addEventListener('delete', handleDelete)
    return () => el.removeEventListener('delete', handleDelete)
  }, [])

  return (
    <mdui-chip
      ref={elRef as unknown as React.Ref<HTMLElement>}
      variant={variant}
      selectable={selectable ? true : undefined}
      selected={selected || undefined}
      deletable={deletable || undefined}
      elevated={elevated || undefined}
      disabled={disabled || undefined}
      title={title}
      className={className}
      style={style}
      onClick={() => {
        if (!disabled) onClick?.()
      }}
    >
      {icon && <span slot="icon" className="m3-slot-icon">{icon}</span>}
      {children}
      {endIcon && <span slot="end-icon" className="m3-slot-icon">{endIcon}</span>}
    </mdui-chip>
  )
}

export interface M3SwitchProps {
  checked: boolean
  onChange: (checked: boolean) => void
  disabled?: boolean
  label?: string
  className?: string
}

export function M3Switch({ checked, onChange, disabled, label, className }: M3SwitchProps) {
  const elRef = useRef<MduiSwitchEl | null>(null)
  const onChangeRef = useRef(onChange)
  onChangeRef.current = onChange

  useEffect(() => {
    const el = elRef.current
    if (!el) return
    if (el.checked !== checked) el.checked = checked
  }, [checked])

  useEffect(() => {
    const el = elRef.current
    if (!el) return
    const handleChange = () => onChangeRef.current(el.checked)
    el.addEventListener('change', handleChange)
    return () => el.removeEventListener('change', handleChange)
  }, [])

  const control = (
    <mdui-switch
      ref={elRef as unknown as React.Ref<HTMLElement>}
      checked={checked || undefined}
      disabled={disabled || undefined}
      aria-label={label}
      className={className}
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
  const elRef = useRef<MduiCheckboxEl | null>(null)
  const onChangeRef = useRef(onChange)
  onChangeRef.current = onChange

  useEffect(() => {
    const el = elRef.current
    if (!el) return
    if (el.checked !== checked) el.checked = checked
    if (el.indeterminate !== indeterminate) el.indeterminate = indeterminate
  }, [checked, indeterminate])

  useEffect(() => {
    const el = elRef.current
    if (!el) return
    const handleChange = () => onChangeRef.current(el.checked)
    el.addEventListener('change', handleChange)
    return () => el.removeEventListener('change', handleChange)
  }, [])

  return (
    <mdui-checkbox
      ref={elRef as unknown as React.Ref<HTMLElement>}
      checked={checked || undefined}
      indeterminate={indeterminate || undefined}
      disabled={disabled || undefined}
      aria-label={ariaLabel}
      className={className}
      onClick={onClick}
    >
      {label}
    </mdui-checkbox>
  )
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
  const elRef = useRef<MduiSliderEl | null>(null)
  const onChangeRef = useRef(onChange)
  onChangeRef.current = onChange

  useEffect(() => {
    const el = elRef.current
    if (!el) return
    if (el.value !== value) el.value = value
  }, [value])

  useEffect(() => {
    const el = elRef.current
    if (!el) return
    const handleInput = () => {
      onChangeRef.current(Number(el.value))
    }
    el.addEventListener('input', handleInput)
    return () => el.removeEventListener('input', handleInput)
  }, [])

  return (
    <mdui-slider
      ref={elRef as unknown as React.Ref<HTMLElement>}
      value={value}
      min={min}
      max={max}
      step={step}
      disabled={disabled || undefined}
      nolabel={nolabel || undefined}
      aria-label={ariaLabel}
      className={className}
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
  const ref = useRef<MduiDropdownEl | null>(null)

  return (
    <mdui-dropdown
      ref={ref as unknown as React.Ref<HTMLElement>}
      placement={placement}
      className={className}
    >
      <span slot="trigger" style={{ display: 'inline-flex' }}>
        {trigger}
      </span>
      <mdui-menu dense>
        {items.map(item => (
          <React.Fragment key={item.key}>
            {item.dividerBefore && <mdui-divider />}
            <mdui-menu-item
              disabled={item.disabled || undefined}
              style={item.danger ? { color: 'rgb(var(--mdui-color-error))' } : undefined}
              onClick={event => {
                event.stopPropagation()
                if (ref.current) ref.current.open = false
                if (!item.disabled) item.onClick()
              }}
            >
              {item.icon && <span slot="icon" className="m3-slot-icon">{item.icon}</span>}
              {item.label}
            </mdui-menu-item>
          </React.Fragment>
        ))}
      </mdui-menu>
    </mdui-dropdown>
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
    <div
      role={tone === 'error' ? 'alert' : 'status'}
      className={['m3-alert', `m3-alert-${tone}`, className || ''].filter(Boolean).join(' ')}
      style={style}
    >
      {icon && <span className="m3-alert-icon">{icon}</span>}
      <div className="m3-alert-body">
        {title && <div className="m3-alert-title">{title}</div>}
        {children && <div className="m3-alert-content">{children}</div>}
      </div>
      {action && <div className="m3-alert-action">{action}</div>}
    </div>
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

export function M3Card({
  variant = 'outlined',
  clickable = false,
  onClick,
  className,
  style,
  children,
}: M3CardProps) {
  return (
    <mdui-card
      variant={variant}
      clickable={clickable || undefined}
      className={['m3-card', className || ''].filter(Boolean).join(' ')}
      style={style}
      onClick={onClick}
    >
      {children}
    </mdui-card>
  )
}

export function M3Progress({
  value,
  max = 100,
  indeterminate = false,
  className,
  style,
  'aria-label': ariaLabel,
}: {
  value?: number
  max?: number
  indeterminate?: boolean
  className?: string
  style?: CSSProperties
  'aria-label'?: string
}) {
  return (
    <mdui-linear-progress
      value={indeterminate ? undefined : value}
      max={indeterminate ? undefined : max}
      aria-label={ariaLabel}
      className={className}
      style={{ width: '100%', ...style }}
    />
  )
}

export function M3Spinner({
  size = 24,
  label = 'Loading',
  className,
}: {
  size?: number
  label?: string
  className?: string
}) {
  return (
    <mdui-circular-progress
      aria-label={label}
      className={className}
      style={{ width: size, height: size, flexShrink: 0 }}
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
    <div className={['m3-empty', className || ''].filter(Boolean).join(' ')}>
      <div className="m3-empty-icon">{icon}</div>
      <div className="m3-empty-title">{title}</div>
      {action && <div className="m3-empty-action">{action}</div>}
    </div>
  )
}
