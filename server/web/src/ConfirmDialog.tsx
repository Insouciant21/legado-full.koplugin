import { useEffect, useState, useSyncExternalStore } from 'react'
import { installConfirmDialogHistoryGuard } from './appHistory'
import { M3Button, M3Dialog, M3TextField } from './ui/m3'

export interface ConfirmDialogOptions {
  title?: string
  message: string
  confirmLabel?: string
  cancelLabel?: string
  tone?: 'primary' | 'danger'
}

export interface PromptDialogOptions {
  title?: string
  message?: string
  label?: string
  placeholder?: string
  defaultValue?: string
  confirmLabel?: string
  cancelLabel?: string
}

type ConfirmRequest = {
  id: number
  kind: 'confirm'
  title: string
  message: string
  confirmLabel: string
  cancelLabel: string
  tone: 'primary' | 'danger'
  returnFocusEl: HTMLElement | null
  resolve: (result: boolean) => void
  settled: boolean
}

type PromptRequest = {
  id: number
  kind: 'prompt'
  title: string
  message?: string
  label?: string
  placeholder?: string
  defaultValue: string
  confirmLabel: string
  cancelLabel: string
  returnFocusEl: HTMLElement | null
  resolve: (result: string | null) => void
  settled: boolean
}

type DialogRequest = ConfirmRequest | PromptRequest

let nextId = 0
let activeRequest: DialogRequest | null = null
const queue: DialogRequest[] = []
const listeners = new Set<() => void>()

function emitChange(): void {
  for (const listener of listeners) {
    listener()
  }
}

function subscribe(listener: () => void): () => void {
  listeners.add(listener)
  return () => {
    listeners.delete(listener)
  }
}

function getSnapshot(): DialogRequest | null {
  return activeRequest
}

function getServerSnapshot(): DialogRequest | null {
  return null
}

function captureDeepActiveElement(): HTMLElement | null {
  if (typeof document === 'undefined') return null
  let active = document.activeElement
  while (active && active instanceof HTMLElement && active.shadowRoot?.activeElement) {
    active = active.shadowRoot.activeElement
  }
  if (active instanceof HTMLElement && active !== document.body && active !== document.documentElement) {
    return active
  }
  return null
}

function restoreFocusIfLost(target: HTMLElement | null): void {
  if (!target || typeof window === 'undefined') return
  window.requestAnimationFrame(() => {
    if (!target.isConnected) return
    const current = document.activeElement
    if (!current || current === document.body || current === document.documentElement) {
      target.focus()
    }
  })
}

function enqueue(request: DialogRequest): void {
  if (!activeRequest) {
    activeRequest = request
    emitChange()
  } else {
    queue.push(request)
  }
}

function settleActive(value: boolean | string | null): void {
  const current = activeRequest
  if (!current || current.settled) return
  current.settled = true
  const returnFocusEl = current.returnFocusEl
  activeRequest = queue.shift() ?? null
  emitChange()
  if (current.kind === 'confirm') {
    current.resolve(Boolean(value))
  } else {
    current.resolve(typeof value === 'string' ? value : null)
  }
  if (!activeRequest) {
    restoreFocusIfLost(returnFocusEl)
  }
}

function cancelAllPending(restoreFocus = false): void {
  const current = activeRequest
  const remaining = queue.splice(0, queue.length)
  activeRequest = null
  emitChange()
  if (current && !current.settled) {
    current.settled = true
    if (current.kind === 'confirm') current.resolve(false)
    else current.resolve(null)
    if (restoreFocus) {
      restoreFocusIfLost(current.returnFocusEl)
    }
  }
  for (const item of remaining) {
    if (!item.settled) {
      item.settled = true
      if (item.kind === 'confirm') item.resolve(false)
      else item.resolve(null)
    }
  }
}

export function isConfirmDialogOpen(): boolean {
  return activeRequest !== null
}

/**
 * Cancels any active and queued confirm/prompt dialogs (resolving to `false` / `null`).
 * Used when navigation or history traversal must abort pending confirmation state.
 */
export function cancelAllConfirmDialogs(restoreFocus = true): void {
  if (!activeRequest && queue.length === 0) return
  cancelAllPending(restoreFocus)
}

/**
 * Opens an MD3 Expressive confirmation modal and resolves to `true` on confirm
 * or `false` on cancel / Escape / backdrop dismissal.
 */
export function confirmDialog(optionsOrMessage: string | ConfirmDialogOptions): Promise<boolean> {
  if (typeof document === 'undefined') return Promise.resolve(false)
  const opts: ConfirmDialogOptions = typeof optionsOrMessage === 'string'
    ? { message: optionsOrMessage }
    : optionsOrMessage
  return new Promise<boolean>(resolve => {
    enqueue({
      id: ++nextId,
      kind: 'confirm',
      title: opts.title ?? '确认操作',
      message: opts.message,
      confirmLabel: opts.confirmLabel ?? '确定',
      cancelLabel: opts.cancelLabel ?? '取消',
      tone: opts.tone ?? 'primary',
      returnFocusEl: captureDeepActiveElement(),
      resolve,
      settled: false,
    })
  })
}

/**
 * Opens an MD3 Expressive input prompt modal and resolves to the entered string
 * (which may be empty when allowed) or `null` on cancel / Escape / backdrop dismissal.
 */
export function promptDialog(options: PromptDialogOptions): Promise<string | null> {
  if (typeof document === 'undefined') return Promise.resolve(null)
  return new Promise<string | null>(resolve => {
    enqueue({
      id: ++nextId,
      kind: 'prompt',
      title: options.title ?? '输入内容',
      message: options.message,
      label: options.label,
      placeholder: options.placeholder,
      defaultValue: options.defaultValue ?? '',
      confirmLabel: options.confirmLabel ?? '确定',
      cancelLabel: options.cancelLabel ?? '取消',
      returnFocusEl: captureDeepActiveElement(),
      resolve,
      settled: false,
    })
  })
}

function PromptDialogView({ active }: { active: PromptRequest }) {
  const [inputValue, setInputValue] = useState(active.defaultValue)

  return (
    <M3Dialog
      open
      size="sm"
      headline={active.title}
      onClose={() => settleActive(null)}
      actions={
        <>
          <M3Button variant="text" tone="neutral" onClick={() => settleActive(null)}>
            {active.cancelLabel}
          </M3Button>
          <M3Button variant="filled" tone="primary" onClick={() => settleActive(inputValue)}>
            {active.confirmLabel}
          </M3Button>
        </>
      }
    >
      <div className="m3-stack m3-gap-3">
        {active.message && (
          <div
            className="m3-body-md"
            style={{
              whiteSpace: 'pre-wrap',
              overflowWrap: 'anywhere',
              wordBreak: 'break-word',
            }}
          >
            {active.message}
          </div>
        )}
        <M3TextField
          label={active.label}
          placeholder={active.placeholder}
          value={inputValue}
          onChange={setInputValue}
          autoFocus
          onKeyDown={event => {
            if (event.key === 'Enter' && !event.nativeEvent.isComposing) {
              event.preventDefault()
              settleActive(inputValue)
            }
          }}
        />
      </div>
    </M3Dialog>
  )
}

export function ConfirmDialogHost() {
  const active = useSyncExternalStore(subscribe, getSnapshot, getServerSnapshot)

  // Block global save shortcuts (Ctrl/Cmd+S) from leaking through an open
  // confirmation or prompt modal to an underlying editor listener.
  useEffect(() => {
    if (!active) return undefined
    const blockSaveShortcut = (event: KeyboardEvent) => {
      if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 's') {
        event.preventDefault()
        event.stopImmediatePropagation()
      }
    }
    window.addEventListener('keydown', blockSaveShortcut, true)
    return () => {
      window.removeEventListener('keydown', blockSaveShortcut, true)
    }
  }, [Boolean(active)])

  useEffect(() => {
    return installConfirmDialogHistoryGuard(isConfirmDialogOpen, () => cancelAllConfirmDialogs(true))
  }, [])

  useEffect(() => {
    return () => {
      cancelAllPending(false)
    }
  }, [])

  if (!active) return null

  if (active.kind === 'confirm') {
    return (
      <M3Dialog
        key={active.id}
        open
        size="sm"
        headline={active.title}
        onClose={() => settleActive(false)}
        actions={
          <>
            <M3Button variant="text" tone="neutral" onClick={() => settleActive(false)}>
              {active.cancelLabel}
            </M3Button>
            <M3Button variant="filled" tone={active.tone} onClick={() => settleActive(true)}>
              {active.confirmLabel}
            </M3Button>
          </>
        }
      >
        <div
          className="m3-body-md"
          style={{
            whiteSpace: 'pre-wrap',
            overflowWrap: 'anywhere',
            wordBreak: 'break-word',
          }}
        >
          {active.message}
        </div>
      </M3Dialog>
    )
  }

  return <PromptDialogView key={active.id} active={active} />
}
