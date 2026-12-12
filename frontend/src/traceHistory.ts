const KEY = 'gatewayRequestHistory'
const LEGACY_KEY = 'lastGatewayRequestId'
const LIMIT = 20

export function readTraceHistory(): string[] {
  try {
    const stored = localStorage.getItem(KEY)
    if (stored !== null) {
      const ids: unknown = JSON.parse(stored)
      if (Array.isArray(ids)) {
        return [...new Set(
          ids.filter((id): id is string => typeof id === 'string' && Boolean(id.trim())),
        )].slice(0, LIMIT)
      }
    }
    const legacy = localStorage.getItem(LEGACY_KEY)?.trim()
    return legacy ? [legacy] : []
  } catch {
    return []
  }
}

export function saveTraceHistory(ids: string[]) {
  try {
    localStorage.setItem(KEY, JSON.stringify(ids))
    localStorage.removeItem(LEGACY_KEY)
  } catch {
    // App state still keeps the list usable for this visit.
  }
}

export function rememberTrace(ids: string[], id: string): string[] {
  return ids[0] === id ? ids : [id, ...ids.filter((previous) => previous !== id)].slice(0, LIMIT)
}
