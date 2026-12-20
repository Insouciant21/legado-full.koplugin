let booted = false

export function ensureM3Booted(): void {
  booted = true
}

export function isM3Booted(): boolean {
  return booted
}
