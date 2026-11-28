import { useId, useState } from 'react'
import { api } from '../../lib/api'
import { cx } from '../../lib/cx'
import { clusterKey } from '../../hooks/usePicks'
import type { ClusterLogin, ClusterStatus, LoginResult } from '../../types/triage'
import { Button } from '../ui/Button'
import { Icon } from '../ui/Icons'
import { StatusDot, type DotKind } from '../ui/StatusDot'
import { MenuNote, Spinner, Tick } from './parts'

interface Props {
  clusters: ClusterStatus | null
  /** the logins are being checked against their clusters right now */
  checking: boolean
  /** keys of the picked clusters, see clusterKey */
  picked: string[]
  onToggle: (key: string) => void
  /** picks a cluster the person just signed in to */
  onPick: (key: string) => void
  /** reads the logins again and resolves to what was found */
  onRefresh: () => Promise<ClusterStatus | null>
}

/** More expired logins than this are folded away: a kubeconfig collects them over the years. */
const EXPIRED_SHOWN = 2

const DOT: Record<ClusterLogin['login'], DotKind> = { ok: 'ok', expired: 'error', unreachable: 'warning', unknown: 'muted' }

function detail(cluster: ClusterLogin, checking: boolean): string {
  if (cluster.login === 'expired') return 'Login expired'
  if (cluster.login === 'unreachable') return 'Cannot reach it from here'
  if (cluster.login === 'unknown') return checking ? 'Checking the login…' : 'Login not checked'
  const projects = cluster.namespaces.length
  const where = projects === 0 ? '' : projects <= 2 ? ` · ${cluster.namespaces.join(', ')}` : ` · ${projects} projects`
  return `${cluster.user ? `Signed in as ${cluster.user}` : 'Signed in'}${where}`
}

/**
 * The person's clusters, one row each however many oc contexts point at one, to pick for a
 * session. An expired login is signed in again from here, and a new cluster is added from here:
 * the app runs `oc login`, the person signs in in their browser, and oc keeps the login as it
 * always does. The app never sees a password or a token.
 */
export function ClusterPicker({ clusters, checking, picked, onToggle, onPick, onRefresh }: Props) {
  const [adding, setAdding] = useState(false)
  const [input, setInput] = useState('')
  /** what is being signed in to, in the person's words */
  const [signingIn, setSigningIn] = useState<string | null>(null)
  const [result, setResult] = useState<LoginResult | null>(null)
  const [showExpired, setShowExpired] = useState(false)
  const fieldId = useId()

  const all = clusters?.clusters ?? []
  const usable = all.filter((cluster) => cluster.login !== 'expired')
  const expired = all.filter((cluster) => cluster.login === 'expired')
  const folded = expired.length > EXPIRED_SHOWN && !showExpired

  const signIn = async (request: { server: string } | { command: string }, label: string) => {
    if (signingIn) return
    setSigningIn(label)
    setResult(null)
    try {
      const outcome = await api.login(request)
      setResult(outcome)
      if (!outcome.ok) return
      const status = await onRefresh()
      const cluster = status?.clusters.find((candidate) => candidate.server === outcome.server)
      if (cluster) onPick(clusterKey(cluster))
      setAdding(false)
      setInput('')
    } catch (failure) {
      setResult({ ok: false, message: failure instanceof Error ? failure.message : String(failure) })
    } finally {
      setSigningIn(null)
    }
  }

  const typed = input.trim()
  // the web console's "Copy login command" gives a whole line; anything else is taken as the API URL
  const submit = () => typed && void signIn(/^oc\s/.test(typed) ? { command: typed } : { server: typed }, /^oc\s/.test(typed) ? 'the cluster' : typed)

  const row = (cluster: ClusterLogin) => {
    const key = clusterKey(cluster)
    const on = picked.includes(key)
    const isExpired = cluster.login === 'expired'
    return (
      <li key={key} className="flex items-center gap-1 rounded-md pr-1.5 transition-colors hover:bg-surface-secondary">
        <button
          type="button"
          role="menuitemcheckbox"
          aria-checked={on}
          disabled={isExpired}
          onClick={() => onToggle(key)}
          title={cluster.server}
          className="flex min-w-0 flex-1 items-center gap-2.5 rounded-md px-2 py-2 text-left disabled:cursor-default disabled:opacity-100"
        >
          {isExpired ? <span className="flex h-[18px] w-[18px] shrink-0 items-center justify-center"><StatusDot kind="error" /></span> : <Tick on={on} />}
          <span className="min-w-0 flex-1">
            <span className="flex items-center gap-1.5">
              <span className={cx('truncate text-sm font-medium', isExpired ? 'text-secondary' : 'text-primary')}>{cluster.name}</span>
              {!isExpired && <StatusDot kind={DOT[cluster.login]} pulse={checking && cluster.login === 'unknown'} className="h-1.5 w-1.5" />}
            </span>
            <span className="block truncate text-caption2 text-tertiary">{detail(cluster, checking)}</span>
          </span>
        </button>
        {isExpired && cluster.server && (
          <Button
            variant="capsule"
            size="sm"
            disabled={!!signingIn}
            onClick={() => void signIn({ server: cluster.server! }, cluster.name)}
            className="shrink-0 bg-surface"
          >
            Log in again
          </Button>
        )}
      </li>
    )
  }

  return (
    <div>
      <div className="flex items-center justify-between gap-3 border-b border-stroke-light px-3.5 py-2.5">
        <span className="text-caption font-semibold uppercase tracking-wide text-tertiary">Clusters</span>
        <button
          type="button"
          onClick={() => void onRefresh()}
          disabled={checking}
          className="flex items-center gap-1 text-caption text-tertiary transition-colors hover:text-primary disabled:hover:text-tertiary"
        >
          <Icon name="refresh" size={12} className={cx(checking && 'animate-spin')} />
          {checking ? 'Checking' : 'Check again'}
        </button>
      </div>

      {!clusters ? (
        <p className="px-3.5 py-4 text-caption text-tertiary">Looking for oc…</p>
      ) : (
        <>
          {clusters.problem && <p className="px-3.5 pt-3 text-caption text-primary">{clusters.problem}</p>}
          <ul className="max-h-72 overflow-y-auto p-1.5" aria-label="Clusters">
            {usable.map(row)}
            {!folded && expired.map(row)}
            {folded && (
              <li>
                <button
                  type="button"
                  onClick={() => setShowExpired(true)}
                  aria-expanded={false}
                  className="flex w-full items-center gap-2.5 rounded-md px-2 py-2 text-left text-caption text-secondary transition-colors hover:bg-surface-secondary hover:text-primary"
                >
                  <span className="flex h-[18px] w-[18px] shrink-0 items-center justify-center">
                    <Icon name="chevron-down" size={12} className="-rotate-90" />
                  </span>
                  {expired.length} expired logins
                </button>
              </li>
            )}
            {all.length === 0 && !clusters.problem && (
              <li className="px-2 py-3 text-caption text-tertiary">You are not signed in to any cluster yet. Add one below.</li>
            )}
          </ul>
        </>
      )}

      {signingIn && (
        <p className="flex items-start gap-2 border-t border-stroke-light bg-accent-tint px-3.5 py-2.5 text-caption text-primary">
          <Spinner className="mt-px" />
          <span>Signing in to {signingIn}. If a browser window opened, finish signing in there.</span>
        </p>
      )}
      {result && !signingIn && (
        <p className={cx('border-t border-stroke-light px-3.5 py-2.5 text-caption text-primary', result.ok ? 'bg-healthy-tint' : 'bg-critical-tint')}>
          {result.message}
        </p>
      )}

      {clusters?.ocAvailable !== false && (
        <div className="border-t border-stroke-light p-1.5">
          {adding ? (
            <form
              className="space-y-2 p-2"
              onSubmit={(e) => {
                e.preventDefault()
                submit()
              }}
            >
              <label htmlFor={fieldId} className="block text-caption font-medium text-primary">
                Add a cluster
              </label>
              <div className="flex gap-2">
                <input
                  id={fieldId}
                  autoFocus
                  value={input}
                  onChange={(e) => setInput(e.target.value)}
                  placeholder="https://api.cluster.example:6443"
                  autoComplete="off"
                  spellCheck={false}
                  className="min-w-0 flex-1 rounded-sm border border-stroke-light bg-surface px-2.5 py-1.5 font-mono text-caption text-primary placeholder:text-tertiary"
                />
                <Button type="submit" variant="primary" size="sm" disabled={!typed || !!signingIn}>
                  Sign in
                </Button>
              </div>
              <p className="text-caption2 text-tertiary">
                Paste the API URL and your browser opens to sign in. Or paste the whole line from the web console's "Copy login
                command": it is run once and not kept.
              </p>
            </form>
          ) : (
            <button
              type="button"
              onClick={() => setAdding(true)}
              className="flex w-full items-center gap-2.5 rounded-md px-2 py-2 text-left text-sm text-accent transition-colors hover:bg-accent-tint"
            >
              <Icon name="plus" size={16} />
              Add cluster
            </button>
          )}
        </div>
      )}

      <MenuNote>
        {picked.length === 0
          ? 'With none picked, the agent can look at every cluster you are signed in to. It only ever reads.'
          : 'The agent is told to look at the picked clusters only. It only ever reads.'}
      </MenuNote>
    </div>
  )
}
