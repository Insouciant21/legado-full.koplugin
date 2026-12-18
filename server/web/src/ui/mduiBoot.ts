import 'mdui/mdui.css'
import 'mdui'

let booted = false

export function ensureMduiBooted(): void {
  booted = true
}

export function isMduiBooted(): boolean {
  return booted
}
