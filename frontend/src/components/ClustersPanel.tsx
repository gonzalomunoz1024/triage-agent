import type { ClusterContext, ClusterStatus, LoginState } from '../types/triage'
import { Card } from './ui/Card'
import { StatusDot, type DotKind } from './ui/StatusDot'

const LOGIN: Record<LoginState, { dot: DotKind; text: string }> = {
  ok: { dot: 'ok', text: 'Logged in' },
  expired: { dot: 'error', text: 'Login expired' },
  unreachable: { dot: 'warning', text: 'Cannot reach it' },
  unknown: { dot: 'muted', text: 'Not checked' },
}

function Context({ context, checking }: { context: ClusterContext; checking: boolean }) {
  const login = LOGIN[context.login]
  const pending = checking && context.login === 'unknown'
  return (
    <li className="py-2">
      <div className="flex items-start gap-2">
        <StatusDot kind={login.dot} pulse={pending} className="mt-1.5" />
        <div className="min-w-0 flex-1">
          <div className="break-all font-mono text-caption text-primary" title={context.server}>
            {context.name}
          </div>
          <div className="text-caption2 text-tertiary">
            {pending ? 'Checking…' : login.text}
            {context.user ? ` as ${context.user}` : ''}
            {context.namespace ? ` · project ${context.namespace}` : ''}
            {context.current ? ' · current' : ''}
          </div>
        </div>
      </div>
    </li>
  )
}

/**
 * The clusters the read-only oc tool can look at: the person's own oc logins. The app never
 * holds a token; it runs oc, and oc reads the kubeconfig.
 */
export function ClustersPanel({ clusters, checking, onRefresh }: { clusters: ClusterStatus | null; checking: boolean; onRefresh: () => void }) {
  const expired = clusters?.contexts.filter((context) => context.login === 'expired') ?? []
  return (
    <Card
      title="Clusters"
      action={
        clusters && (
          <button
            onClick={onRefresh}
            disabled={checking}
            className="text-caption text-tertiary underline-offset-2 hover:text-primary hover:underline disabled:opacity-50"
          >
            {checking ? 'Checking…' : 'Check again'}
          </button>
        )
      }
    >
      {!clusters ? (
        <p className="text-caption text-tertiary">Looking for oc…</p>
      ) : (
        <>
          {clusters.problem && <p className="text-caption text-primary">{clusters.problem}</p>}
          {clusters.contexts.length > 0 && (
            <ul className="-my-2 divide-y divide-stroke-light">
              {clusters.contexts.map((context) => (
                <Context key={context.name} context={context} checking={checking} />
              ))}
            </ul>
          )}
          {expired.length > 0 && (
            <p className="mt-4 rounded-md bg-critical-tint p-3 text-caption text-primary">
              {expired.length === 1 ? 'One login has' : `${expired.length} logins have`} expired. In Terminal, run{' '}
              <code className="font-mono">oc login</code> for that cluster, then check again.
            </p>
          )}
          <p className="mt-4 border-t border-stroke-light pt-3 text-caption2 text-tertiary">
            {clusters.ocAvailable ? `oc ${clusters.ocVersion ?? ''} at ${clusters.ocPath}. ` : ''}
            Commands run with your own oc login and are read-only. The app never stores a token.
          </p>
        </>
      )}
    </Card>
  )
}
