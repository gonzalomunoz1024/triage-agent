import { useCallback, useEffect, useState } from 'react'
import { devinApi } from '../lib/devinApi'
import type { DevinStatus, DevinTriage, Playbook } from '../types/devin'

/** Whether Devin is set up and reachable, and the organization's playbooks. */
export function useDevinSetup(enabled: boolean) {
  const [status, setStatus] = useState<DevinStatus | null>(null)
  const [playbooks, setPlaybooks] = useState<Playbook[]>([])
  const [playbooksError, setPlaybooksError] = useState<string | null>(null)
  const [checking, setChecking] = useState(false)

  const check = useCallback(async () => {
    setChecking(true)
    try {
      const quick = await devinApi.status(false)
      setStatus(quick)
      if (!quick.configured) return
      setStatus(await devinApi.status(true))
      try {
        setPlaybooks(await devinApi.playbooks())
        setPlaybooksError(null)
      } catch (error) {
        setPlaybooksError((error as Error).message)
      }
    } catch {
      setStatus(null)
    } finally {
      setChecking(false)
    }
  }, [])

  useEffect(() => {
    if (enabled) void check()
  }, [enabled, check])

  return { status, playbooks, playbooksError, checking, check }
}

/** Every triage, kept current: the list loads once, the selected one streams its changes. */
export function useDevinTriages(enabled: boolean) {
  const [triages, setTriages] = useState<DevinTriage[]>([])
  const [selectedId, setSelectedId] = useState<string | null>(null)

  const upsert = useCallback((next: DevinTriage) => {
    setTriages((list) => {
      const known = list.find((item) => item.id === next.id)
      // a reply to an action and the live stream can arrive out of order: keep the newest
      if (known && Date.parse(known.updatedAt) > Date.parse(next.updatedAt)) return list
      const others = list.filter((item) => item.id !== next.id)
      return [next, ...others].sort((a, b) => b.createdAt.localeCompare(a.createdAt))
    })
  }, [])

  useEffect(() => {
    if (!enabled) return
    devinApi
      .list()
      .then((list) => setTriages(list))
      .catch(() => {
        /* the header reports an unreachable backend */
      })
  }, [enabled])

  useEffect(() => {
    if (!enabled || !selectedId) return
    return devinApi.follow(selectedId, upsert)
  }, [enabled, selectedId, upsert])

  const selected = triages.find((item) => item.id === selectedId) ?? null
  return { triages, selected, select: setSelectedId, upsert }
}
