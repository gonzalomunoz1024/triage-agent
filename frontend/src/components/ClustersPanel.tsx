import type { ClusterStatus } from '../types/triage'
import { ClusterPicker } from './prompt/ClusterPicker'

interface Props {
  clusters: ClusterStatus | null
  checking: boolean
  /** keys of the clusters picked for the next session */
  picked: string[]
  onToggle: (key: string) => void
  onPick: (key: string) => void
  onRefresh: () => Promise<ClusterStatus | null>
}

/**
 * The clusters the read-only oc tool can look at: the person's own oc logins, one row per
 * cluster. It is the list the prompt box shows, with the same picks, plus where oc was found.
 * The app never holds a token; it runs oc, and oc reads the kubeconfig.
 */
export function ClustersPanel({ clusters, checking, picked, onToggle, onPick, onRefresh }: Props) {
  return (
    <section className="overflow-hidden rounded-lg border border-stroke-light bg-surface shadow-card" aria-label="Clusters">
      <ClusterPicker clusters={clusters} checking={checking} picked={picked} onToggle={onToggle} onPick={onPick} onRefresh={onRefresh} />
      {clusters?.ocAvailable && (
        <p className="border-t border-stroke-light px-3.5 py-2.5 text-caption2 text-tertiary">
          oc {clusters.ocVersion ?? ''} at <span className="break-all font-mono">{clusters.ocPath}</span>. Commands run with your own oc login
          and are read-only. The app never stores a token.
        </p>
      )}
    </section>
  )
}
