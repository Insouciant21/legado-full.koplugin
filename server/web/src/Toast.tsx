import 'material/styles/snackbar'
import { createSnackbar, type SnackbarComponent } from 'material'

export type ToastType = 'success' | 'info' | 'error' | 'warning'

const activeSnackbars = new Map<string, SnackbarComponent>()
let seq = 0

export const toast = {
  show(message: string, type: ToastType = 'info', duration = 3000) {
    const id = `toast-${++seq}`
    const snackbar = createSnackbar({
      message,
      position: 'center',
      dismissible: true,
      compactClose: true,
      duration: duration > 0 ? duration : 0,
      queueBehavior: 'queue',
      layer: 'top',
      closeLabel: '关闭',
      onClose: () => {
        activeSnackbars.delete(id)
        snackbar.destroy()
      },
    })
    const el = snackbar.element
    el.classList.add('m3-snackbar', `m3-snackbar-${type}`)
    if (type === 'error') {
      el.style.setProperty('--mtrl-sys-color-inverse-surface', 'var(--mtrl-sys-color-error-container)')
      el.style.setProperty('--mtrl-sys-color-inverse-on-surface', 'var(--mtrl-sys-color-on-error-container)')
      el.style.setProperty('--mtrl-sys-color-inverse-primary', 'var(--mtrl-sys-color-error)')
    } else if (type === 'warning') {
      el.style.setProperty('--mtrl-sys-color-inverse-surface', 'var(--mtrl-sys-color-warning-container)')
      el.style.setProperty('--mtrl-sys-color-inverse-on-surface', 'var(--mtrl-sys-color-on-warning-container)')
    }
    activeSnackbars.set(id, snackbar)
    snackbar.show()
    return id
  },
  dismiss(id: string) {
    const snackbar = activeSnackbars.get(id)
    if (snackbar) {
      snackbar.hide()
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
