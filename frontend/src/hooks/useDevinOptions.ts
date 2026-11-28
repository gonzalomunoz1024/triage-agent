import { useCallback } from 'react'
import type { PlaybookMode } from '../types/devin'
import { useStored } from './useStored'

/**
 * What a session with Devin needs on top of what every agent takes from the prompt box. An agent in
 * VS Code looks at the cluster by itself; Devin cannot reach it, so the app has to be told where to
 * collect evidence before the session starts.
 */
export interface DevinOptions {
  /** the namespace evidence is collected from; with none, no cluster evidence is sent */
  namespace: string
  /** one or more, separated by spaces: a deployment, kind/name, a pod, or a label selector */
  workload: string
  /** how far back logs go */
  since: string
  /** the environment picked from a deploy repository, as its label; only told to Devin */
  environment: string
  valuesFile: string
  /** the oc login that environment's cluster has on this Mac; empty when there is none */
  environmentContext: string
  /** that environment's cluster, as the deploy repository names it */
  environmentCluster: string
  playbookMode: PlaybookMode
  playbookId: string
  /** the spending cap, as typed */
  maxAcuLimit: string
  /** stop after gathering so the person sees what will be sent */
  review: boolean
  /** run Devin's read-only requests inside the namespace without asking */
  autoCollect: boolean
  /** by repository folder: whether Devin can clone it itself. Absent means "by its kind": code yes, deploy no. */
  synced: Record<string, boolean>
}

const DEFAULTS: DevinOptions = {
  namespace: '',
  workload: '',
  since: '1h',
  environment: '',
  valuesFile: '',
  environmentContext: '',
  environmentCluster: '',
  playbookMode: 'GENERATE',
  playbookId: '',
  maxAcuLimit: '',
  review: true,
  autoCollect: false,
  synced: {},
}

/** The Devin options, remembered in this browser so the next session starts where the last one did. */
export function useDevinOptions() {
  const [stored, setStored] = useStored<Partial<DevinOptions>>('triage-devin-options', DEFAULTS)
  // an option added later is missing from what an older page stored
  const options: DevinOptions = { ...DEFAULTS, ...stored, synced: { ...(stored.synced ?? {}) } }
  const change = useCallback((patch: Partial<DevinOptions>) => setStored({ ...options, ...patch }), [options, setStored])
  return { options, change }
}

export type DevinOptionsState = ReturnType<typeof useDevinOptions>
