import { useEffect, useState } from 'react'
import type { DevinOptionsState } from '../../hooks/useDevinOptions'
import type { PicksState } from '../../hooks/usePicks'
import { devinApi } from '../../lib/devinApi'
import { devinClones, roleOf } from '../../lib/devinRequest'
import type { DeployEnvironment, Playbook, PlaybookMode } from '../../types/devin'
import type { ClusterStatus, WorkspaceStatus } from '../../types/triage'
import { clusterKey } from '../../hooks/usePicks'
import { MenuNote } from '../prompt/parts'
import { Check, Field, INPUT } from './fields'

const SINCE = ['', '30m', '1h', '2h', '6h', '24h']

const environmentLabel = (environment: DeployEnvironment) => `${environment.group} / ${environment.env} / ${environment.infra}`

const PLAYBOOK: Array<{ mode: PlaybookMode; label: string }> = [
  { mode: 'GENERATE', label: 'Written for these repositories' },
  { mode: 'EXISTING', label: 'One of yours' },
  { mode: 'NONE', label: 'None' },
]

interface Props {
  state: DevinOptionsState
  picks: PicksState
  workspace: WorkspaceStatus | null
  clusters: ClusterStatus | null
  playbooks: Playbook[]
  playbooksError: string | null
}

/**
 * What only a session with Devin needs, in the prompt box's Options menu: where the app collects
 * evidence, how each picked repository reaches Devin, the playbook, and what happens before
 * anything is sent.
 */
export function DevinOptions({ state, picks, workspace, clusters, playbooks, playbooksError }: Props) {
  const { options, change } = state
  const [environments, setEnvironments] = useState<DeployEnvironment[]>([])

  // a picked deploy repository says which environments exist, and each one's namespace and cluster
  const deployRepos = picks.picks.repos.filter((repo) => roleOf(repo.name) === 'DEPLOY').map((repo) => repo.name)
  const deployKey = deployRepos.join(',') + (workspace?.repos ?? []).map((repo) => repo.commit ?? '').join('')
  useEffect(() => {
    if (deployRepos.length === 0) {
      setEnvironments([])
      return
    }
    let live = true
    Promise.all(deployRepos.map((name) => devinApi.environments(name).catch(() => [] as DeployEnvironment[])))
      .then((found) => live && setEnvironments(found.flat()))
      .catch(() => live && setEnvironments([]))
    return () => {
      live = false
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [deployKey])

  const pickEnvironment = (label: string) => {
    const found = environments.find((item) => environmentLabel(item) === label)
    if (!found) {
      change({ environment: '', valuesFile: '', environmentContext: '', environmentCluster: '' })
      return
    }
    change({
      environment: label,
      valuesFile: found.valuesFile,
      namespace: found.namespace ?? options.namespace,
      environmentContext: found.context ?? '',
      environmentCluster: found.clusterUrl ?? '',
    })
    // the cluster of that environment is picked too, so the box shows where the evidence comes from
    const cluster = found.context ? clusters?.clusters.find((candidate) => candidate.context === found.context) : undefined
    if (cluster) picks.pickCluster(clusterKey(cluster))
  }

  const suggestions = Array.from(
    new Set([
      ...environments.flatMap((item) => (item.namespace ? [item.namespace] : [])),
      ...(clusters?.clusters ?? []).filter((cluster) => picks.clusterKeys.includes(clusterKey(cluster))).flatMap((cluster) => cluster.namespaces),
    ]),
  )
  const first = picks.picks.clusters[0]
  // an environment whose cluster has no oc login on this Mac: its namespace would be looked for on another cluster
  const noLogin = !!options.environment && !!options.environmentCluster && !options.environmentContext
  const where = options.environment && options.environmentContext ? options.environmentContext : first?.name

  return (
    <div className="max-h-[min(34rem,40vh)] min-h-48 overflow-y-auto">
      <div className="space-y-3 px-3.5 py-3">
        <p className="text-caption text-secondary">
          Devin works in its own machines and cannot reach your clusters. The app collects the evidence here with your oc login and sends it.
        </p>
        {environments.length > 0 && (
          <Field label="Environment" hint="Read from the picked deploy repository. It fills in the namespace and the cluster.">
            <select value={options.environment} onChange={(e) => pickEnvironment(e.target.value)} className={INPUT}>
              <option value="">Not from the list</option>
              {environments.map((item) => (
                <option key={environmentLabel(item) + item.valuesFile} value={environmentLabel(item)}>
                  {environmentLabel(item)}
                  {item.namespace ? ` · ${item.namespace}` : ''}
                </option>
              ))}
            </select>
          </Field>
        )}
        <Field
          label="Namespace"
          hint={
            options.namespace.trim()
              ? noLogin
                ? `There is no oc login on this Mac for ${options.environmentCluster}. Sign in under Clusters first; until then it is looked for on ${where ?? 'the current oc login'}.`
                : where
                  ? `Collected from ${where}.`
                  : 'No cluster is picked, so the current oc login is used.'
              : 'Leave empty to send no cluster evidence.'
          }
        >
          <input
            value={options.namespace}
            list="devin-namespaces"
            spellCheck={false}
            placeholder="checkout-uat"
            // a namespace typed by hand is no longer the one the environment gave
            onChange={(e) => change({ namespace: e.target.value, environment: '', valuesFile: '', environmentContext: '', environmentCluster: '' })}
            className={`${INPUT} font-mono`}
          />
          <datalist id="devin-namespaces">
            {suggestions.map((name) => (
              <option key={name} value={name} />
            ))}
          </datalist>
        </Field>
        <div className="flex gap-3">
          <Field label="What to look at" hint="A deployment, kind/name, a pod or a label selector. Empty: the deployments the deploy repositories name. Logs come from their pods only." className="min-w-0 flex-1">
            <input
              value={options.workload}
              spellCheck={false}
              placeholder="checkout app=worker"
              onChange={(e) => change({ workload: e.target.value })}
              className={`${INPUT} font-mono`}
            />
          </Field>
          <Field label="Logs from the last" className="w-28 shrink-0">
            <select value={options.since} onChange={(e) => change({ since: e.target.value })} className={INPUT}>
              {SINCE.map((value) => (
                <option key={value} value={value}>
                  {value || 'last lines'}
                </option>
              ))}
            </select>
          </Field>
        </div>
      </div>

      {picks.picks.repos.length > 0 && (
        <div className="space-y-2 border-t border-stroke-light px-3.5 py-3">
          <div className="text-caption font-medium text-secondary">How each repository reaches Devin</div>
          {picks.picks.repos.map((pick) => {
            const repo = workspace?.repos.find((candidate) => candidate.name === pick.name)
            const clones = devinClones(repo, pick.name, options)
            const can = !!repo?.origin
            return (
              <Check key={pick.name} checked={clones} onChange={(next) => can && change({ synced: { ...options.synced, [pick.name]: next } })}>
                <span className="font-medium text-primary">{pick.name}</span>
                <span className="text-tertiary">
                  {clones ? ' · Devin clones it itself' : ' · sent from this Mac, without credentials'}
                  {roleOf(pick.name) === 'DEPLOY' ? ' · deploy repository' : ''}
                </span>
              </Check>
            )
          })}
        </div>
      )}

      <div className="space-y-2 border-t border-stroke-light px-3.5 py-3">
        <div className="text-caption font-medium text-secondary">Playbook</div>
        <div className="flex flex-wrap gap-1.5" role="radiogroup" aria-label="Playbook">
          {PLAYBOOK.map(({ mode, label }) => (
            <button
              key={mode}
              type="button"
              role="radio"
              aria-checked={options.playbookMode === mode}
              onClick={() => change({ playbookMode: mode })}
              className={
                options.playbookMode === mode
                  ? 'rounded-full bg-accent px-3 py-1 text-caption font-medium text-white'
                  : 'rounded-full border border-stroke-light px-3 py-1 text-caption text-secondary hover:bg-surface-secondary hover:text-primary'
              }
            >
              {label}
            </button>
          ))}
        </div>
        {options.playbookMode === 'EXISTING' &&
          (playbooks.length > 0 ? (
            <select value={options.playbookId} onChange={(e) => change({ playbookId: e.target.value })} className={INPUT} aria-label="Which playbook">
              <option value="">Choose a playbook</option>
              {playbooks.map((playbook) => (
                <option key={playbook.playbookId} value={playbook.playbookId}>
                  {playbook.title ?? playbook.playbookId}
                </option>
              ))}
            </select>
          ) : (
            <input
              value={options.playbookId}
              spellCheck={false}
              placeholder="playbook id"
              aria-label="Playbook id"
              onChange={(e) => change({ playbookId: e.target.value })}
              className={`${INPUT} font-mono`}
            />
          ))}
        {options.playbookMode === 'EXISTING' && playbooksError && <p className="text-caption2 text-warning">The playbooks could not be listed: {playbooksError}</p>}
        <p className="text-caption2 text-tertiary">A skill attached with ! is sent as well, whichever playbook is used.</p>
      </div>

      <div className="space-y-2 border-t border-stroke-light px-3.5 py-3">
        <Check checked={options.review} onChange={(next) => change({ review: next })}>
          <span className="font-medium text-primary">Show me the evidence before it is sent</span>
          <span className="text-tertiary"> · nothing leaves this Mac until you press Send to Devin</span>
        </Check>
        <Check checked={options.autoCollect} onChange={(next) => change({ autoCollect: next })}>
          <span className="font-medium text-primary">Run Devin's read-only requests without asking</span>
          <span className="text-tertiary"> · only inside the namespace above</span>
        </Check>
        <Field label="Spending cap (ACUs)" className="w-40" hint="Empty for the configured cap.">
          <input
            value={options.maxAcuLimit}
            inputMode="numeric"
            placeholder="20"
            onChange={(e) => change({ maxAcuLimit: e.target.value.replace(/[^0-9]/g, '') })}
            className={INPUT}
          />
        </Field>
      </div>
      <MenuNote>Something that looks like production always stops for your review and always asks, whatever is ticked here.</MenuNote>
    </div>
  )
}
