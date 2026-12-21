const HISTORY_IDX_KEY = '__legadoIdx'

let currentHistoryIdx = 0
let expectedCompensationIdx: number | null = null
let guardInstalled = false

function readStateIdx(state: unknown): number | null {
  if (!state || typeof state !== 'object') return null
  const val = (state as Record<string, unknown>)[HISTORY_IDX_KEY]
  return typeof val === 'number' && Number.isFinite(val) ? val : null
}

function buildStateWithIdx(idx: number, preserveExisting: boolean): Record<string, unknown> {
  if (preserveExisting && typeof history !== 'undefined' && history.state && typeof history.state === 'object') {
    return { ...(history.state as Record<string, unknown>), [HISTORY_IDX_KEY]: idx }
  }
  return { [HISTORY_IDX_KEY]: idx }
}

export function initAppHistory(): void {
  if (typeof window === 'undefined' || typeof history === 'undefined') return
  const existing = readStateIdx(history.state)
  currentHistoryIdx = existing ?? 0
  if (existing === null) {
    try {
      history.replaceState(buildStateWithIdx(currentHistoryIdx, true), '', `${location.pathname}${location.search}${location.hash}`)
    } catch {
      // ignore restricted history environments
    }
  }
}

export function pushHistoryUrl(url: string): void {
  if (typeof history === 'undefined') return
  expectedCompensationIdx = null
  currentHistoryIdx += 1
  try {
    history.pushState(buildStateWithIdx(currentHistoryIdx, false), '', url)
  } catch {
    // ignore restricted history environments
  }
}

export function replaceHistoryUrl(url: string): void {
  if (typeof history === 'undefined') return
  try {
    history.replaceState(buildStateWithIdx(currentHistoryIdx, true), '', url)
  } catch {
    // ignore restricted history environments
  }
}

/**
 * Installs a single capture-phase `popstate` guard so an open confirm/prompt
 * modal consumes Back/Forward traversal before page or feature `popstate`
 * listeners run, keeping URL, mounted editor/selection, and unsaved drafts intact.
 */
export function installConfirmDialogHistoryGuard(
  isOpen: () => boolean,
  cancelAll: () => void,
): () => void {
  if (typeof window === 'undefined' || guardInstalled) return () => undefined
  guardInstalled = true
  initAppHistory()

  const onPopStateCapture = (event: PopStateEvent) => {
    const stateIdx = readStateIdx(event.state ?? history.state)

    if (expectedCompensationIdx !== null) {
      if (stateIdx === expectedCompensationIdx) {
        expectedCompensationIdx = null
        event.stopImmediatePropagation()
        return
      }
      // A real traversal landed somewhere else; do not swallow this event.
      expectedCompensationIdx = null
    }

    if (isOpen()) {
      cancelAll()
      event.stopImmediatePropagation()
      if (stateIdx !== null && stateIdx !== currentHistoryIdx) {
        const delta = currentHistoryIdx - stateIdx
        expectedCompensationIdx = currentHistoryIdx
        history.go(delta)
      } else if (stateIdx === null && currentHistoryIdx > 0) {
        expectedCompensationIdx = currentHistoryIdx
        history.go(1)
      }
      return
    }

    if (stateIdx !== null) {
      currentHistoryIdx = stateIdx
    }
  }

  window.addEventListener('popstate', onPopStateCapture, true)
  return () => {
    window.removeEventListener('popstate', onPopStateCapture, true)
    guardInstalled = false
    expectedCompensationIdx = null
  }
}
