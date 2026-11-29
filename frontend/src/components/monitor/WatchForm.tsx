import { useEffect, useId, useState } from 'react'
import { clusterKey } from '../../hooks/usePicks'
import type { ClusterStatus } from '../../types/triage'
import type { WatchRequest } from '../../types/watch'
import { Field, INPUT } from '../devin/fields'
import { Button } from '../ui/Button'
import { Icon } from '../ui/Icons'

interface Props {
  clusters: ClusterStatus | null
  pollSeconds: number
  /** rejects with the reason, in words for the person, when it cannot be watched */
  onAdd: (request: WatchRequest) => Promise<unknown>
  onClose: () => void
}

/** Names a namespace to watch: which cluster, which namespace, and optionally which workloads and which words. */
export function WatchForm({ clusters, pollSeconds, onAdd, onClose }: Props) {
  const logins = clusters?.clusters ?? []
  const [key, setKey] = useState('')
  const [namespace, setNamespace] = useState('')
  const [selector, setSelector] = useState('')
  const [patterns, setPatterns] = useState('')
  const [more, setMore] = useState(false)
  const [busy, setBusy] = useState(false)
  const [problem, setProblem] = useState<string | null>(null)
  const listId = useId()

  // the cluster the person is on, or the first whose login works, once the logins are known
  useEffect(() => {
    if (key || logins.length === 0) return
    const first = logins.find((login) => login.current && login.login !== 'expired') ?? logins.find((login) => login.login === 'ok') ?? logins[0]
    setKey(clusterKey(first))
  }, [key, logins])

  const cluster = logins.find((login) => clusterKey(login) === key)
  const ready = !!cluster && namespace.trim() !== '' && !busy

  const submit = async () => {
    if (!cluster || !ready) return
    setBusy(true)
    setProblem(null)
    try {
      await onAdd({
        context: cluster.context,
        cluster: cluster.name,
        namespace: namespace.trim(),
        selector: selector.trim() || undefined,
        patterns: patterns
          .split('\n')
          .map((line) => line.trim())
          .filter(Boolean),
      })
      onClose()
    } catch (failure) {
      setProblem(failure instanceof Error ? failure.message : String(failure))
    } finally {
      setBusy(false)
    }
  }

  return (
    <form
      aria-label="Add a watch"
      onSubmit={(event) => {
        event.preventDefault()
        void submit()
      }}
      className="animate-fade-in rounded-lg border border-stroke-light bg-surface p-4 shadow-card sm:p-5"
    >
      <h2 className="text-footnote font-semibold text-primary">Watch a namespace</h2>
      <p className="mt-1 text-caption text-tertiary">
        The app looks at it every {pollSeconds} seconds with your own oc login: pods that crash, restart or cannot start, warning events, and errors in the logs. It only reads.
      </p>

      {clusters && !clusters.ocAvailable && (
        <p role="alert" className="mt-3 rounded-sm bg-warning-tint px-3 py-2 text-caption text-primary">
          {clusters.problem ?? 'The oc command was not found on this Mac.'}
        </p>
      )}
      {clusters?.ocAvailable && logins.length === 0 && (
        <p role="alert" className="mt-3 rounded-sm bg-warning-tint px-3 py-2 text-caption text-primary">
          There is no cluster login yet. Sign in to one from the Clusters menu of the prompt box, then come back.
        </p>
      )}

      <div className="mt-4 grid gap-3 sm:grid-cols-2">
        <Field label="Cluster">
          <select value={key} onChange={(event) => setKey(event.target.value)} className={INPUT} disabled={logins.length === 0}>
            {logins.length === 0 && <option value="">No cluster</option>}
            {logins.map((login) => (
              <option key={clusterKey(login)} value={clusterKey(login)}>
                {login.name}
                {login.login === 'expired' ? ' (login expired)' : login.login === 'unreachable' ? ' (not reachable)' : ''}
              </option>
            ))}
          </select>
        </Field>
        <Field label="Namespace">
          <input
            value={namespace}
            onChange={(event) => setNamespace(event.target.value)}
            list={listId}
            placeholder="payments"
            autoComplete="off"
            spellCheck={false}
            autoFocus
            className={INPUT}
          />
          <datalist id={listId}>
            {(cluster?.namespaces ?? []).map((name) => (
              <option key={name} value={name} />
            ))}
          </datalist>
        </Field>
      </div>

      {cluster?.login === 'expired' && (
        <p className="mt-2 flex items-start gap-1.5 text-caption text-warning">
          <Icon name="warning" size={13} className="mt-px shrink-0" />
          The login for {cluster.name} has expired. The watch is kept, and starts looking once you have signed in again.
        </p>
      )}

      {!more ? (
        <button type="button" onClick={() => setMore(true)} className="mt-3 text-caption font-medium text-accent hover:underline">
          Only some workloads, or words of your own
        </button>
      ) : (
        <div className="mt-3 grid gap-3">
          <Field label="Only these workloads" hint="A label selector, as after “oc get pods -l”. Empty watches the whole namespace.">
            <input value={selector} onChange={(event) => setSelector(event.target.value)} placeholder="app=checkout" autoComplete="off" spellCheck={false} className={INPUT} />
          </Field>
          <Field label="Also raise a signal for" hint="One regular expression per line. A log line that matches becomes a signal even when it is not an error.">
            <textarea
              value={patterns}
              onChange={(event) => setPatterns(event.target.value)}
              rows={2}
              placeholder="circuit breaker OPEN"
              spellCheck={false}
              className={`${INPUT} resize-y font-mono`}
            />
          </Field>
        </div>
      )}

      {problem && (
        <p role="alert" className="mt-3 flex items-start gap-2 rounded-sm bg-critical-tint px-3 py-2 text-caption text-primary">
          <Icon name="warning" size={14} className="mt-px shrink-0 text-critical" />
          <span className="min-w-0 break-words">{problem}</span>
        </p>
      )}

      <div className="mt-4 flex items-center justify-end gap-2">
        <Button type="button" size="sm" variant="ghost" onClick={onClose}>
          Cancel
        </Button>
        <Button type="submit" size="sm" variant="primary" disabled={!ready} className="disabled:opacity-40">
          {busy ? 'Looking once…' : 'Start watching'}
        </Button>
      </div>
    </form>
  )
}
