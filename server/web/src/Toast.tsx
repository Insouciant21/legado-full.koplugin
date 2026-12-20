export type ToastType = 'success' | 'info' | 'error' | 'warning'

type ActiveToast = {
  id: string
  el: HTMLDivElement
  timer: number | null
}

let seq = 0
const activeToasts = new Map<string, ActiveToast>()
let hostEl: HTMLDivElement | null = null

function ensureHost(): HTMLDivElement {
  if (hostEl && hostEl.isConnected) return hostEl
  const el = document.createElement('div')
  el.className = 'm3-toast-host'
  el.setAttribute('popover', 'manual')
  el.setAttribute('aria-live', 'polite')
  el.setAttribute('aria-atomic', 'false')
  document.body.appendChild(el)
  hostEl = el
  return el
}

function showHostTopLayer(host: HTMLDivElement): void {
  const pop = host as HTMLDivElement & {
    showPopover?: () => void
    hidePopover?: () => void
    matches: (selector: string) => boolean
  }
  try {
    // Re-entering popover top layer guarantees rendering above any modal <dialog>
    // opened after the previous toast, while keeping document CSS intact.
    if (pop.matches(':popover-open')) {
      pop.hidePopover?.()
    }
    pop.showPopover?.()
  } catch {
    // Fallback for browsers without popover API: CSS fixed positioning still applies.
  }
}

function hideHostIfEmpty(): void {
  if (!hostEl || activeToasts.size > 0) return
  const pop = hostEl as HTMLDivElement & { hidePopover?: () => void; matches: (selector: string) => boolean }
  try {
    if (pop.matches(':popover-open')) {
      pop.hidePopover?.()
    }
  } catch {
    // ignore
  }
}

function removeToast(id: string): void {
  const entry = activeToasts.get(id)
  if (!entry) return
  if (entry.timer !== null) {
    window.clearTimeout(entry.timer)
  }
  entry.el.remove()
  activeToasts.delete(id)
  hideHostIfEmpty()
}

export const toast = {
  show(message: string, type: ToastType = 'info', duration = 3000) {
    if (typeof document === 'undefined') return ''
    const id = `toast-${++seq}`
    const host = ensureHost()

    // Keep single visible toast like Material snackbar queue semantics (replace oldest).
    for (const prevId of Array.from(activeToasts.keys())) {
      removeToast(prevId)
    }

    const el = document.createElement('div')
    el.className = `m3-snackbar m3-snackbar-${type}`
    el.setAttribute('role', type === 'error' ? 'alert' : 'status')

    const text = document.createElement('div')
    text.className = 'm3-snackbar-text'
    text.textContent = message

    const closeBtn = document.createElement('button')
    closeBtn.type = 'button'
    closeBtn.className = 'm3-snackbar-close'
    closeBtn.setAttribute('aria-label', '关闭')
    closeBtn.textContent = '×'
    closeBtn.addEventListener('click', () => removeToast(id))

    el.appendChild(text)
    el.appendChild(closeBtn)
    host.appendChild(el)
    showHostTopLayer(host)

    const timer = duration > 0 ? window.setTimeout(() => removeToast(id), duration) : null
    activeToasts.set(id, { id, el, timer })
    return id
  },
  dismiss(id: string) {
    removeToast(id)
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
