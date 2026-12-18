import { snackbar } from 'mdui/functions/snackbar.js'
import type { Snackbar } from 'mdui/components/snackbar.js'

export type ToastType = 'success' | 'info' | 'error' | 'warning'

const activeSnackbars = new Map<string, Snackbar>()
let seq = 0

export const toast = {
  show(message: string, type: ToastType = 'info', duration = 3000) {
    const id = `toast-${++seq}`
    const el = snackbar({
      message,
      placement: 'bottom',
      closeable: true,
      autoCloseDelay: duration > 0 ? duration : 0,
      queue: 'legado-global',
      onClosed: () => {
        activeSnackbars.delete(id)
      },
    })
    el.style.setProperty('--z-index', '3200')
    if (type === 'error') {
      el.style.setProperty('--mdui-color-inverse-surface', 'var(--mdui-color-error-container)')
      el.style.setProperty('--mdui-color-inverse-on-surface', 'var(--mdui-color-on-error-container)')
      el.style.setProperty('--mdui-color-inverse-primary', 'var(--mdui-color-error)')
    } else if (type === 'warning') {
      el.style.setProperty('--mdui-color-inverse-surface', 'var(--mdui-color-warning-container)')
      el.style.setProperty('--mdui-color-inverse-on-surface', 'var(--mdui-color-on-warning-container)')
    }
    activeSnackbars.set(id, el)
    return id
  },
  dismiss(id: string) {
    const el = activeSnackbars.get(id)
    if (el) {
      el.open = false
      activeSnackbars.delete(id)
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
