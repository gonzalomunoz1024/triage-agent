import { useCallback, useState } from 'react'

/** A value kept in localStorage, so a choice survives a reload. Unreadable storage falls back to the default. */
export function useStored<T>(key: string, fallback: T): [T, (next: T) => void] {
  const [value, setValue] = useState<T>(() => {
    try {
      const raw = localStorage.getItem(key)
      return raw === null ? fallback : (JSON.parse(raw) as T)
    } catch {
      return fallback
    }
  })
  const store = useCallback(
    (next: T) => {
      setValue(next)
      try {
        localStorage.setItem(key, JSON.stringify(next))
      } catch {
        /* private mode or a full disk: the choice lasts until the page closes */
      }
    },
    [key],
  )
  return [value, store]
}
