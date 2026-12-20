export type ToastType = 'success' | 'info' | 'error' | 'warning'

type QueuedToast = {
  id: string
  message: string
  type: ToastType
  duration: number
}

type ActiveToast = QueuedToast & {
  el: HTMLDivElement
  timer: number | null
  modalHost: HTMLDialogElement | null
  onModalClose: (() => void) | null
}

const TOAST_SHADOW_CSS = `
:host {
  position: fixed;
  inset: auto 0 max(18px, env(safe-area-inset-bottom, 0px)) 0;
  margin: 0 auto;
  padding: 0 16px;
  border: none;
  background: transparent;
  width: fit-content;
  max-width: min(560px, 100vw);
  overflow: visible;
  pointer-events: none;
  z-index: 2147483647;
  box-sizing: border-box;
}
:host(:not(:popover-open)) {
  display: none;
}
:host(:popover-open) {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
}
.m3-snackbar {
  pointer-events: auto;
  display: flex;
  align-items: flex-start;
  gap: 14px;
  width: fit-content;
  max-width: min(528px, calc(100vw - 32px));
  padding: 12px 12px 12px 16px;
  border-radius: var(--mtrl-sys-shape-corner-small, 8px);
  background-color: var(--mtrl-sys-color-inverse-surface, #322f35);
  color: var(--mtrl-sys-color-inverse-on-surface, #f5eff7);
  box-shadow: 0 6px 14px 4px color-mix(in srgb, var(--mtrl-sys-color-shadow, #000000) 14%, transparent), 0 2px 4px color-mix(in srgb, var(--mtrl-sys-color-shadow, #000000) 18%, transparent);
  font-family: var(--font-sans, system-ui, -apple-system, sans-serif);
  font-size: 0.875rem;
  line-height: 1.45;
  box-sizing: border-box;
}
.m3-snackbar-error {
  background-color: var(--mtrl-sys-color-error-container, #f9dedc);
  color: var(--mtrl-sys-color-on-error-container, #410e0b);
}
.m3-snackbar-warning {
  background-color: var(--mtrl-sys-color-warning-container, #fee4c3);
  color: var(--mtrl-sys-color-on-warning-container, #381e00);
}
.m3-snackbar-text {
  flex: 1 1 auto;
  min-width: 0;
  white-space: pre-wrap;
  word-break: break-word;
  overflow-wrap: anywhere;
  max-height: 55dvh;
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-width: thin;
}
.m3-snackbar-close {
  position: relative;
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  border: none;
  border-radius: 9999px;
  background: transparent;
  color: inherit;
  font-size: 1.15rem;
  line-height: 1;
  cursor: pointer;
  opacity: 0.82;
  padding: 0;
}
.m3-snackbar-close::after {
  content: "";
  position: absolute;
  width: 48px;
  height: 48px;
  top: 50%;
  left: 50%;
  transform: translate(-50%, -50%);
}
.m3-snackbar-close:hover {
  opacity: 1;
  background-color: color-mix(in srgb, currentColor 12%, transparent);
}
.m3-snackbar-close:focus-visible {
  outline: 2px solid currentColor;
  outline-offset: 2px;
}
`

let seq = 0
let currentToast: ActiveToast | null = null
const queue: QueuedToast[] = []
let hostEl: HTMLDivElement | null = null
let hostShadow: ShadowRoot | null = null

/** Find the topmost open native modal <dialog>, searching inside ShadowRoots (e.g. m-dialog). */
function findTopmostModalDialog(): HTMLDialogElement | null {
  const candidates: HTMLDialogElement[] = []
  const visit = (root: Document | ShadowRoot) => {
    const dialogs = root.querySelectorAll('dialog[open]')
    for (const d of dialogs) {
      if (d instanceof HTMLDialogElement) {
        try {
          if (d.matches(':modal')) candidates.push(d)
        } catch {
          candidates.push(d)
        }
      }
    }
    const all = root.querySelectorAll('*')
    for (const el of all) {
      if (el.shadowRoot) visit(el.shadowRoot)
    }
  }
  visit(document)
  if (candidates.length === 0) return null
  // Prefer the most recently opened / focused modal dialog.
  const active = document.activeElement
  if (active) {
    const visited = new Set<Node>()
    let node: Node | null = active
    while (node && !visited.has(node)) {
      visited.add(node)
      if (node instanceof HTMLDialogElement && candidates.includes(node)) {
        return node
      }
      if (node instanceof Element && node.shadowRoot?.activeElement && !visited.has(node.shadowRoot.activeElement)) {
        node = node.shadowRoot.activeElement
        continue
      }
      node = node instanceof ShadowRoot ? node.host : node.parentNode
    }
  }
  return candidates[candidates.length - 1]
}

function ensureHost(): { host: HTMLDivElement; shadow: ShadowRoot; mount: HTMLDialogElement | null } {
  if (!hostEl) {
    const el = document.createElement('div')
    el.className = 'm3-toast-host'
    el.setAttribute('popover', 'manual')
    el.setAttribute('aria-live', 'polite')
    el.setAttribute('aria-atomic', 'false')
    const shadow = el.attachShadow({ mode: 'open' })
    const style = document.createElement('style')
    style.textContent = TOAST_SHADOW_CSS
    shadow.appendChild(style)
    hostEl = el
    hostShadow = shadow
  }
  const modal = findTopmostModalDialog()
  const targetParent: Node = modal ?? document.body
  if (hostEl.parentNode !== targetParent) {
    targetParent.appendChild(hostEl)
  }
  return { host: hostEl, shadow: hostShadow!, mount: modal }
}

function showHostTopLayer(host: HTMLDivElement): void {
  const pop = host as HTMLDivElement & {
    showPopover?: () => void
    hidePopover?: () => void
    matches: (selector: string) => boolean
  }
  try {
    if (pop.matches(':popover-open')) {
      pop.hidePopover?.()
    }
    pop.showPopover?.()
  } catch {
    // Fallback for environments without popover API.
  }
}

function hideHostIfEmpty(): void {
  if (!hostEl || currentToast !== null) return
  const pop = hostEl as HTMLDivElement & { hidePopover?: () => void; matches: (selector: string) => boolean }
  try {
    if (pop.matches(':popover-open')) {
      pop.hidePopover?.()
    }
  } catch {
    // ignore
  }
  if (hostEl.parentNode && hostEl.parentNode !== document.body) {
    document.body.appendChild(hostEl)
  }
}

function detachModalListener(entry: ActiveToast): void {
  if (entry.modalHost && entry.onModalClose) {
    entry.modalHost.removeEventListener('close', entry.onModalClose)
  }
  entry.modalHost = null
  entry.onModalClose = null
}

function finishActive(): void {
  const entry = currentToast
  if (!entry) return
  currentToast = null
  if (entry.timer !== null) {
    window.clearTimeout(entry.timer)
  }
  detachModalListener(entry)
  entry.el.remove()
  if (queue.length > 0) {
    const next = queue.shift()!
    presentToast(next)
  } else {
    hideHostIfEmpty()
  }
}

function bindModalClose(entry: ActiveToast, mount: HTMLDialogElement | null): void {
  detachModalListener(entry)
  if (!mount) return
  const onModalClose = () => {
    if (currentToast?.id !== entry.id) return
    syncToastModalHost()
  }
  entry.modalHost = mount
  entry.onModalClose = onModalClose
  mount.addEventListener('close', onModalClose)
}

/**
 * Re-parents the active toast host into the currently topmost open modal `<dialog>`
 * (or back to `document.body` when none is open), preserving message, timer, and queue.
 */
export function syncToastModalHost(): void {
  if (typeof document === 'undefined' || !currentToast || !hostEl) return
  const nextModal = findTopmostModalDialog()
  const nextParent: Node = nextModal ?? document.body
  if (hostEl.parentNode !== nextParent) {
    nextParent.appendChild(hostEl)
  }
  if (currentToast.modalHost !== nextModal) {
    bindModalClose(currentToast, nextModal)
  }
  showHostTopLayer(hostEl)
}

function presentToast(item: QueuedToast): void {
  const { host, shadow, mount } = ensureHost()

  const el = document.createElement('div')
  el.className = `m3-snackbar m3-snackbar-${item.type}`
  el.setAttribute('role', item.type === 'error' ? 'alert' : 'status')
  el.addEventListener('pointerdown', e => e.stopPropagation())
  el.addEventListener('click', e => e.stopPropagation())

  const text = document.createElement('div')
  text.className = 'm3-snackbar-text'
  text.textContent = item.message

  const closeBtn = document.createElement('button')
  closeBtn.type = 'button'
  closeBtn.className = 'm3-snackbar-close'
  closeBtn.setAttribute('aria-label', '关闭')
  closeBtn.textContent = '×'
  closeBtn.addEventListener('click', e => {
    e.preventDefault()
    e.stopPropagation()
    if (currentToast?.id === item.id) {
      finishActive()
    }
  })

  el.appendChild(text)
  el.appendChild(closeBtn)
  shadow.appendChild(el)
  showHostTopLayer(host)

  const entry: ActiveToast = {
    ...item,
    el,
    timer: item.duration > 0
      ? window.setTimeout(() => {
          if (currentToast?.id === item.id) {
            finishActive()
          }
        }, item.duration)
      : null,
    modalHost: null,
    onModalClose: null,
  }

  // If the hosting modal closes while the toast is still visible, move the host
  // back to the next open modal or document.body so the toast remains alive.
  bindModalClose(entry, mount)
  currentToast = entry
}

export const toast = {
  show(message: string, type: ToastType = 'info', duration = 3000) {
    if (typeof document === 'undefined') return ''
    const id = `toast-${++seq}`
    const item: QueuedToast = { id, message, type, duration }
    if (currentToast !== null) {
      queue.push(item)
    } else {
      presentToast(item)
    }
    return id
  },
  dismiss(id: string) {
    if (currentToast?.id === id) {
      finishActive()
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

export function ToastContainer() {
  return null
}
