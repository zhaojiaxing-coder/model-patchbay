import { act, type ReactNode } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, vi } from 'vitest'

let root: Root | undefined
let container: HTMLElement

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true)
  const storage = new Map<string, string>()
  vi.stubGlobal('localStorage', {
    getItem: (key: string) => storage.get(key) ?? null,
    setItem: (key: string, value: string) => storage.set(key, value),
    removeItem: (key: string) => storage.delete(key),
  })
  container = document.createElement('main')
  document.body.append(container)
})

afterEach(async () => {
  await act(() => root?.unmount())
  root = undefined
  container.remove()
  vi.unstubAllGlobals()
})

export async function render(page: ReactNode) {
  root ??= createRoot(container)
  await act(() => root?.render(page))
}

export function element<T extends HTMLElement>(selector: string): T {
  const node = container.querySelector<T>(selector)
  if (!node) throw new Error(`找不到元素 ${selector}`)
  return node
}

export function button(name: string): HTMLButtonElement {
  const node = [...container.querySelectorAll('button')].find(
    (button) => (button.getAttribute('aria-label') ?? button.textContent?.trim()) === name,
  )
  if (!node) throw new Error(`找不到按钮 ${name}`)
  return node
}

export async function type(input: HTMLInputElement | HTMLTextAreaElement, value: string) {
  const prototype = input instanceof HTMLTextAreaElement
    ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype
  await act(() => {
    Object.getOwnPropertyDescriptor(prototype, 'value')?.set?.call(input, value)
    input.dispatchEvent(new Event('input', { bubbles: true }))
  })
}

export function ok(data: unknown) {
  return Response.json({ success: true, data })
}

export function sse(event: string, data: unknown) {
  return `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`
}
