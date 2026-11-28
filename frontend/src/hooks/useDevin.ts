import { useCallback, useEffect, useState } from 'react'
import { devinApi } from '../lib/devinApi'
import type { DevinCheck, DevinStatus, DevinTriage, Playbook } from '../types/devin'

/** What the last run of the set-up checks found, and when. */
export interface DevinChecks {
  items: DevinCheck[]
  at: string
  /** the run also sent a test file */
  uploads: boolean
}

/**
 * Whether Devin is set up and reachable, the organization's playbooks, and the set-up checks.
 * Whether it is set up at all is read as soon as the app answers, because the agent menu says so.
 * Everything that calls Devin waits until `active`: until Devin is the chosen agent or its checks
 * are on screen.
 */
export function useDevinSetup(enabled: boolean, active: boolean) {
  const [status, setStatus] = useState<DevinStatus | null>(null)
  const [playbooks, setPlaybooks] = useState<Playbook[]>([])
  const [playbooksError, setPlaybooksError] = useState<string | null>(null)
  const [checking, setChecking] = useState(false)
  const [checks, setChecks] = useState<DevinChecks | null>(null)
  const [checksError, setChecksError] = useState<string | null>(null)

  const runChecks = useCallback(async (uploads: boolean) => {
    setChecking(true)
    setChecksError(null)
    try {
      const items = await devinApi.checks(uploads)
      setChecks({ items, at: new Date().toISOString(), uploads })
      const connect = items.find((item) => item.id === 'connect')
      if (connect) setStatus((current) => (current ? { ...current, reachable: connect.state !== 'failed' } : current))
    } catch (error) {
      setChecksError((error as Error).message)
    } finally {
      setChecking(false)
    }
  }, [])

  const check = useCallback(async () => {
    setChecking(true)
    try {
      const quick = await devinApi.status(false)
      setStatus(quick)
      if (!quick.configured) {
        await runChecks(false)
        return
      }
      setStatus(await devinApi.status(true))
      try {
        setPlaybooks(await devinApi.playbooks())
        setPlaybooksError(null)
      } catch (error) {
        setPlaybooksError((error as Error).message)
      }
      await runChecks(false)
    } catch {
      setStatus(null)
    } finally {
      setChecking(false)
    }
  }, [runChecks])

  useEffect(() => {
    if (!enabled) return
    let live = true
    devinApi
      .status(false)
      // a fuller answer that arrived first is kept
      .then((quick) => live && setStatus((current) => current ?? quick))
      .catch(() => undefined)
    return () => {
      live = false
    }
  }, [enabled])

  useEffect(() => {
    if (enabled && active) void check()
  }, [enabled, active, check])

  return { status, playbooks, playbooksError, checking, check, checks, checksError, runChecks }
}

export type DevinSetup = ReturnType<typeof useDevinSetup>

/** Stages in which the app or Devin is still doing something, so the triage can change by itself. */
const MOVING = new Set(['GATHERING', 'UPLOADING', 'STARTING', 'RUNNING', 'NEEDS_YOU'])
const LIST_EVERY_MS = 10_000

/** How many triages are waiting on the person: evidence to review, or a question from Devin. */
export function devinWaiting(triages: DevinTriage[]): number {
  return triages.filter((triage) => triage.stage === 'NEEDS_YOU' || triage.stage === 'REVIEW').length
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
        /* the sidebar reports an unreachable backend */
      })
  }, [enabled])

  useEffect(() => {
    if (!enabled || !selectedId) return
    return devinApi.follow(selectedId, upsert)
  }, [enabled, selectedId, upsert])

  // only the open triage streams; the others are read again now and then while any can still change,
  // so the list and the tab title notice when Devin needs the person
  const moving = triages.some((item) => MOVING.has(item.stage))
  useEffect(() => {
    if (!enabled || !moving) return
    const timer = window.setInterval(() => {
      devinApi
        .list()
        .then((list) => list.forEach(upsert))
        .catch(() => {
          /* the sidebar reports an unreachable backend */
        })
    }, LIST_EVERY_MS)
    return () => window.clearInterval(timer)
  }, [enabled, moving, upsert])

  const selected = triages.find((item) => item.id === selectedId) ?? null
  return { triages, selected, select: setSelectedId, upsert }
}
