import { useEffect, useLayoutEffect, useRef, useSyncExternalStore } from 'react'
import { createPortal } from 'react-dom'
import { Snackbar } from 'material/react'

export type ToastType = 'success' | 'info' | 'error' | 'warning'

type QueuedToast = {
  id: string
  message: string
  type: ToastType
  duration: number
}

type MaterialSnackbarElement = HTMLElement & {
  show?: () => void
  hide?: () => void
  component?: {
    element?: HTMLElement & {
      showPopover?: () => void
      hidePopover?: () => void
    }
    isOpen?: () => boolean
  }
}

const SNACKBAR_EXIT_MS = 260
const SNACKBAR_QUEUE_GAP_MS = 120

// Adopted onto `<m-snackbar>`'s ShadowRoot so multiline errors stay readable
// and scrollable while keeping native MD3e Snackbar geometry, 48x48 close target,
// spring motion, and hover/focus pause timer.
const SNACKBAR_OVERRIDE_CSS = `
.mtrl-snackbar:where([popover]) {
  bottom: var(--legado-snackbar-bottom, max(18px, env(safe-area-inset-bottom, 0px)));
}
.mtrl-snackbar {
  align-items: flex-start;
  max-width: min(528px, calc(100vw - 32px));
}
.mtrl-snackbar__text {
  display: block;
  -webkit-line-clamp: unset;
  -webkit-box-orient: initial;
  white-space: pre-wrap;
  word-break: break-word;
  overflow-wrap: anywhere;
  max-height: min(45dvh, max(120px, calc(100dvh - var(--legado-snackbar-bottom, 18px) - 32px)));
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-width: thin;
  scrollbar-color: color-mix(in srgb, var(--mtrl-sys-color-inverse-on-surface) 75%, transparent) transparent;
}
@media (forced-colors: active) {
  .mtrl-snackbar__text {
    scrollbar-color: auto;
  }
}
.mtrl-snackbar .mtrl-icon-button.mtrl-snackbar__close {
  margin-top: 2px;
}
`

let sharedOverrideSheet: CSSStyleSheet | null = null

function getOverrideSheet(): CSSStyleSheet | null {
  if (typeof CSSStyleSheet === 'undefined') return null
  if (!sharedOverrideSheet) {
    try {
      const sheet = new CSSStyleSheet()
      sheet.replaceSync(SNACKBAR_OVERRIDE_CSS)
      sharedOverrideSheet = sheet
    } catch {
      return null
    }
  }
  return sharedOverrideSheet
}

let seq = 0
let activeToast: QueuedToast | null = null
let exitingToastId: string | null = null
let advanceTimer: number | null = null
const queue: QueuedToast[] = []
const listeners = new Set<() => void>()
let activeHost: MaterialSnackbarElement | null = null
let portalContainer: HTMLDivElement | null = null
let boundModalDialog: HTMLDialogElement | null = null
let onBoundModalClose: (() => void) | null = null
let snackbarTimerFocused = false

function emitChange(): void {
  for (const listener of listeners) {
    listener()
  }
}

function clearAdvanceTimer(): void {
  if (advanceTimer !== null && typeof window !== 'undefined') {
    window.clearTimeout(advanceTimer)
    advanceTimer = null
  }
}

function deepActiveElement(root: Document | ShadowRoot = document): HTMLElement | null {
  let active = root.activeElement
  while (active && active instanceof HTMLElement && active.shadowRoot?.activeElement) {
    active = active.shadowRoot.activeElement
  }
  return active instanceof HTMLElement ? active : null
}

function isComposedDescendant(node: Node | null, ancestor: Node | null): boolean {
  let cur: Node | null = node
  while (cur) {
    if (cur === ancestor) return true
    if (cur instanceof ShadowRoot) {
      cur = cur.host
    } else if (cur instanceof Element && cur.assignedSlot) {
      cur = cur.assignedSlot
    } else {
      cur = cur.parentNode
    }
  }
  return false
}

function releaseSnackbarFocusBeforeMove(ancestor: Node | null): void {
  if (!ancestor || typeof document === 'undefined') return
  const active = deepActiveElement(document)
  const el = activeHost?.component?.element
  if (active && isComposedDescendant(active, ancestor)) {
    active.blur()
  }
  // Guarantee `withDismissTimer` releases `focused = true` even if Firefox
  // dropped focus silently when an enclosing modal was detached (`open=false`
  // or unmount) before `syncToastModalHost` ran.
  if (el && snackbarTimerFocused) {
    snackbarTimerFocused = false
    el.dispatchEvent(new FocusEvent('focusout', { bubbles: false, relatedTarget: null }))
  }
}

let modalOpenSeq = 0
const modalOpenOrder = new WeakMap<HTMLDialogElement, number>()

function findModalDialogInHost(host: Node | null | undefined): HTMLDialogElement | null {
  if (!host) return null
  if (host instanceof HTMLDialogElement && host.open) {
    try {
      return host.matches(':modal') ? host : null
    } catch {
      return host
    }
  }
  if (host instanceof Element && host.shadowRoot) {
    const d = host.shadowRoot.querySelector('dialog[open]')
    if (d instanceof HTMLDialogElement) {
      try {
        return d.matches(':modal') ? d : null
      } catch {
        return d
      }
    }
  }
  return null
}

export function registerToastModalHost(host?: Node | null): void {
  if (typeof document === 'undefined') return
  const dlg = findModalDialogInHost(host)
  if (dlg) {
    modalOpenOrder.set(dlg, ++modalOpenSeq)
  }
}

function findTopmostModalDialog(excludingHost?: Node | null): HTMLDialogElement | null {
  if (typeof document === 'undefined') return null
  const candidates: HTMLDialogElement[] = []
  const visit = (root: Document | ShadowRoot) => {
    const dialogs = root.querySelectorAll('dialog[open]')
    for (const d of dialogs) {
      if (d instanceof HTMLDialogElement) {
        if (excludingHost && d === excludingHost) continue
        try {
          if (d.matches(':modal')) candidates.push(d)
        } catch {
          candidates.push(d)
        }
      }
    }
    const all = root.querySelectorAll('*')
    for (const el of all) {
      if (excludingHost && el === excludingHost) continue
      if (el.shadowRoot) visit(el.shadowRoot)
    }
  }
  visit(document)
  if (candidates.length === 0) return null
  for (const d of candidates) {
    if (!modalOpenOrder.has(d)) {
      modalOpenOrder.set(d, ++modalOpenSeq)
    }
  }
  const active = deepActiveElement(document)
  let best = candidates[0]
  let bestOrder = modalOpenOrder.get(best) ?? 0
  let bestHasFocus = active ? isComposedDescendant(active, best) : false
  for (let i = 1; i < candidates.length; i++) {
    const cand = candidates[i]
    const order = modalOpenOrder.get(cand) ?? 0
    const hasFocus = active ? isComposedDescendant(active, cand) : false
    if (order > bestOrder || (order === bestOrder && (hasFocus || !bestHasFocus))) {
      best = cand
      bestOrder = order
      bestHasFocus = hasFocus
    }
  }
  return best
}

function unbindModalDialog(): void {
  if (boundModalDialog && onBoundModalClose) {
    boundModalDialog.removeEventListener('close', onBoundModalClose)
  }
  boundModalDialog = null
  onBoundModalClose = null
}

function ensurePortalContainer(): HTMLDivElement {
  if (!portalContainer) {
    const div = document.createElement('div')
    div.className = 'm3-snackbar-portal'
    div.style.display = 'contents'
    // Stop composed custom events (`open`, `close`, `cancel`) and pointer/mouse
    // events from bubbling out of `<m-snackbar>` into an enclosing `<dialog>`
    // (where `<m-dialog>`'s native `close` / backdrop listeners would otherwise
    // mistake the snackbar's events for the modal closing).
    const stop = (event: Event) => {
      event.stopPropagation()
    }
    for (const name of ['open', 'close', 'cancel', 'pointerdown', 'mousedown', 'mouseup', 'click'] as const) {
      div.addEventListener(name, stop)
    }
    portalContainer = div
  }
  return portalContainer
}

function promoteActiveSnackbarTopLayer(): void {
  const el = activeHost?.component?.element
  if (!el || !activeHost?.component?.isOpen?.()) return
  try {
    if (el.matches(':popover-open')) {
      el.hidePopover?.()
    }
    el.showPopover?.()
  } catch {
    // Fallback for environments without Popover API.
  }
}

function mountPortalInActiveLayer(excludingHost?: Node | null): HTMLDivElement {
  const container = ensurePortalContainer()
  const modal = findTopmostModalDialog(excludingHost)
  const targetParent: Node = modal ?? document.body
  // Moving `container` synchronously preserves `<m-snackbar>` without triggering
  // `disconnectedCallback` teardown (define.js guards teardown with `isConnected`
  // inside a microtask), keeping timer state and styles intact across modal swaps.
  if (container.parentNode !== targetParent) {
    // Release focus inside the snackbar before moving it across layers so
    // Firefox fires `focusout` and never leaves `withDismissTimer` paused.
    releaseSnackbarFocusBeforeMove(container)
    targetParent.appendChild(container)
  }
  if (boundModalDialog !== modal) {
    if (boundModalDialog && !boundModalDialog.open) {
      modalOpenOrder.delete(boundModalDialog)
    }
    unbindModalDialog()
    if (modal) {
      const handleClose = () => {
        modalOpenOrder.delete(modal)
        syncToastModalHost()
      }
      boundModalDialog = modal
      onBoundModalClose = handleClose
      modal.addEventListener('close', handleClose)
    }
  }
  promoteActiveSnackbarTopLayer()
  return container
}

function promoteNextToast(): void {
  clearAdvanceTimer()
  exitingToastId = null
  if (queue.length > 0) {
    activeToast = queue.shift()!
  } else {
    activeToast = null
    unbindModalDialog()
    if (portalContainer && portalContainer.parentNode && portalContainer.parentNode !== document.body) {
      document.body.appendChild(portalContainer)
    }
  }
  emitChange()
}

function scheduleAfterClose(closedId: string): void {
  if (activeToast?.id !== closedId) return
  exitingToastId = closedId
  clearAdvanceTimer()
  const delay = queue.length > 0 ? SNACKBAR_QUEUE_GAP_MS : SNACKBAR_EXIT_MS
  advanceTimer = window.setTimeout(() => {
    advanceTimer = null
    if (activeToast?.id === closedId) {
      promoteNextToast()
    }
  }, delay)
}

function subscribe(listener: () => void): () => void {
  listeners.add(listener)
  return () => {
    listeners.delete(listener)
  }
}

function getSnapshot(): QueuedToast | null {
  return activeToast
}

function getServerSnapshot(): QueuedToast | null {
  return null
}

/**
 * Re-parents the active native `<m-snackbar>` portal into the currently topmost
 * open modal `<dialog>` (or back to `document.body` when none is open), keeping
 * message, remaining timer, and FIFO queue intact.
 */
export function syncToastModalHost(excludingHost?: Node | null): void {
  if (typeof document === 'undefined' || !activeToast || !portalContainer) return
  mountPortalInActiveLayer(excludingHost)
}

export const toast = {
  show(message: string, type: ToastType = 'info', duration = 3000) {
    if (typeof document === 'undefined' || !message) return ''
    const id = `toast-${++seq}`
    const item: QueuedToast = { id, message, type, duration }
    if (activeToast === null) {
      clearAdvanceTimer()
      exitingToastId = null
      activeToast = item
      emitChange()
    } else if (exitingToastId === activeToast.id && queue.length === 0) {
      clearAdvanceTimer()
      exitingToastId = null
      activeToast = item
      emitChange()
    } else {
      queue.push(item)
    }
    return id
  },
  dismiss(id: string) {
    if (activeToast?.id === id) {
      if (activeHost?.component?.isOpen?.()) {
        activeHost.hide?.()
      } else {
        promoteNextToast()
      }
      return
    }
    const idx = queue.findIndex(q => q.id === id)
    if (idx !== -1) {
      queue.splice(idx, 1)
    }
  },
  success(message: string, duration = 2600) {
    return this.show(message, 'success', duration)
  },
  info(message: string, duration = 2600) {
    return this.show(message, 'info', duration)
  },
  error(message: string, duration = 4000) {
    return this.show(message, 'error', duration)
  },
  warning(message: string, duration = 3200) {
    return this.show(message, 'warning', duration)
  },
}

const useIsomorphicLayoutEffect = typeof window !== 'undefined' ? useLayoutEffect : useEffect

function applyToneAndGuards(
  host: MaterialSnackbarElement,
  type: ToastType,
  focusStateRef: { hadFocus: boolean; lastOutsideFocus: HTMLElement | null; returnTarget: HTMLElement | null },
): () => void {
  const shadow = host.shadowRoot
  const sheet = getOverrideSheet()
  if (shadow && sheet && !shadow.adoptedStyleSheets.includes(sheet)) {
    shadow.adoptedStyleSheets = [...shadow.adoptedStyleSheets, sheet]
  }
  const el = host.component?.element
  if (!el) return () => undefined

  // Wrap `.mtrl-snackbar` in a light element inside the ShadowRoot before `show()`
  // so upstream `layer.js`'s `within(home, blocking)` traverses `home.parentNode`
  // (the ShadowRoot) via `shadowHost()` up to `<m-snackbar>` and its `<dialog>`
  // ancestor instead of terminating at `ShadowRoot.parentNode === null` and
  // reparenting mid-click on `focusin`.
  if (shadow && el.parentNode === shadow) {
    const homeWrap = document.createElement('div')
    homeWrap.className = 'm3-snackbar-home'
    homeWrap.style.display = 'contents'
    shadow.insertBefore(homeWrap, el)
    homeWrap.appendChild(el)
  }

  el.setAttribute('role', type === 'error' ? 'alert' : 'status')
  if (type === 'error') {
    el.style.setProperty('--mtrl-sys-color-inverse-surface', 'var(--mtrl-sys-color-error-container)')
    el.style.setProperty('--mtrl-sys-color-inverse-on-surface', 'var(--mtrl-sys-color-on-error-container)')
    el.style.setProperty('--mtrl-sys-color-inverse-primary', 'var(--mtrl-sys-color-on-error-container)')
  } else if (type === 'warning') {
    el.style.setProperty('--mtrl-sys-color-inverse-surface', 'var(--mtrl-sys-color-warning-container)')
    el.style.setProperty('--mtrl-sys-color-inverse-on-surface', 'var(--mtrl-sys-color-on-warning-container)')
    el.style.setProperty('--mtrl-sys-color-inverse-primary', 'var(--mtrl-sys-color-on-warning-container)')
  } else {
    el.style.removeProperty('--mtrl-sys-color-inverse-surface')
    el.style.removeProperty('--mtrl-sys-color-inverse-on-surface')
    el.style.removeProperty('--mtrl-sys-color-inverse-primary')
  }

  // Stop bubble-phase mouse/pointer events on the snackbar surface so clicking
  // its close button or scrolling long text never leaks to an underlying modal scrim.
  const stop = (event: Event) => {
    event.stopPropagation()
  }
  const events = ['pointerdown', 'mousedown', 'mouseup', 'click'] as const
  for (const name of events) {
    el.addEventListener(name, stop)
  }

  // Prevent browser's native Escape close-watcher from cancelling an enclosing
  // `:modal` `<dialog>` or `<m-side-sheet>` when Escape is pressed inside the
  // snackbar itself (upstream `api.js` only calls `stopPropagation()`).
  const onKeyDownCapture = (event: KeyboardEvent) => {
    if (event.key === 'Escape' && host.component?.isOpen?.()) {
      event.preventDefault()
    }
  }
  el.addEventListener('keydown', onKeyDownCapture, true)

  // Track the exact deepest focused control outside the snackbar (avoiding
  // Shadow DOM `relatedTarget` retargeting) so keyboard dismissal after
  // cross-modal migration restores focus when upstream's initial
  // `previouslyFocused` element was already unmounted with an older modal.
  const initialOutside = deepActiveElement(document)
  if (
    initialOutside
    && initialOutside !== document.body
    && initialOutside !== document.documentElement
    && !isComposedDescendant(initialOutside, host)
  ) {
    focusStateRef.lastOutsideFocus = initialOutside
  }
  const onDocFocusIn = () => {
    const active = deepActiveElement(document)
    if (
      active
      && active !== document.body
      && active !== document.documentElement
      && !isComposedDescendant(active, host)
    ) {
      focusStateRef.lastOutsideFocus = active
    }
  }
  document.addEventListener('focusin', onDocFocusIn, true)

  const onFocusIn = (event: FocusEvent) => {
    snackbarTimerFocused = true
    focusStateRef.hadFocus = true
    if (focusStateRef.lastOutsideFocus && focusStateRef.lastOutsideFocus.isConnected) {
      focusStateRef.returnTarget = focusStateRef.lastOutsideFocus
      return
    }
    const related = event.relatedTarget
    if (
      related instanceof HTMLElement
      && related.isConnected
      && !isComposedDescendant(related, host)
    ) {
      focusStateRef.returnTarget = related
    }
  }
  const onFocusOut = (event: FocusEvent) => {
    const next = event.relatedTarget
    if (!(next instanceof Node && el.contains(next))) {
      snackbarTimerFocused = false
    }
    if (next instanceof Node && !isComposedDescendant(next, host)) {
      focusStateRef.hadFocus = false
      focusStateRef.returnTarget = null
    }
  }
  el.addEventListener('focusin', onFocusIn)
  el.addEventListener('focusout', onFocusOut)

  return () => {
    for (const name of events) {
      el.removeEventListener(name, stop)
    }
    el.removeEventListener('keydown', onKeyDownCapture, true)
    document.removeEventListener('focusin', onDocFocusIn, true)
    el.removeEventListener('focusin', onFocusIn)
    el.removeEventListener('focusout', onFocusOut)
    snackbarTimerFocused = false
    focusStateRef.hadFocus = false
    focusStateRef.lastOutsideFocus = null
    focusStateRef.returnTarget = null
  }
}

export function ToastContainer() {
  const active = useSyncExternalStore(subscribe, getSnapshot, getServerSnapshot)
  const hostRef = useRef<MaterialSnackbarElement | null>(null)
  const focusStateRef = useRef<{ hadFocus: boolean; lastOutsideFocus: HTMLElement | null; returnTarget: HTMLElement | null }>({
    hadFocus: false,
    lastOutsideFocus: null,
    returnTarget: null,
  })

  useIsomorphicLayoutEffect(() => {
    const host = hostRef.current
    if (!active || !host) return
    activeHost = host
    mountPortalInActiveLayer()
    const cleanupGuards = applyToneAndGuards(host, active.type, focusStateRef.current)
    if (typeof host.show === 'function' && !host.component?.isOpen?.()) {
      host.show()
    }
    promoteActiveSnackbarTopLayer()
    return () => {
      cleanupGuards()
      if (activeHost === host) {
        activeHost = null
      }
      if (host.component?.isOpen?.()) {
        host.hide?.()
      }
    }
  }, [active?.id])

  if (!active || typeof document === 'undefined') return null

  const container = ensurePortalContainer()

  return createPortal(
    <Snackbar
      key={active.id}
      ref={node => {
        hostRef.current = node as MaterialSnackbarElement | null
      }}
      message={active.message}
      duration={active.duration > 0 ? String(active.duration) : '0'}
      dismissible
      closeLabel="关闭"
      position="center"
      queueBehavior="replace"
      onClose={event => {
        event.stopPropagation()
        if (event.target !== event.currentTarget) return
        const { hadFocus, returnTarget } = focusStateRef.current
        focusStateRef.current.hadFocus = false
        focusStateRef.current.returnTarget = null
        if (hadFocus && returnTarget && returnTarget.isConnected) {
          const currentActive = deepActiveElement(document)
          const lostFocus = !currentActive
            || currentActive === document.body
            || currentActive === document.documentElement
            || isComposedDescendant(currentActive, hostRef.current)
          const topmostModal = findTopmostModalDialog()
          const targetInActiveLayer = !topmostModal || isComposedDescendant(returnTarget, topmostModal)
          if (lostFocus && targetInActiveLayer) {
            returnTarget.focus()
          }
        }
        scheduleAfterClose(active.id)
      }}
    />,
    container,
  )
}
