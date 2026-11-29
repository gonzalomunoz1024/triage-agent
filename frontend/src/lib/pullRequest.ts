import type { Findings, Session } from '../types/triage'
import type { PullRequestCommit, PullRequestPlan, PullRequestStep, RemoteKind } from '../types/pullRequest'

/**
 * What the pull request sheet works out for itself: the app's answers with every field in place,
 * which of the three steps a repository is at, and what the branch and the message start as.
 */

const text = (value: unknown): string | null => (typeof value === 'string' && value ? value : null)
const count = (value: unknown): number => (typeof value === 'number' && Number.isFinite(value) && value > 0 ? Math.floor(value) : 0)
const KINDS = new Set<RemoteKind>(['github', 'gitlab', 'bitbucket', 'unknown'])

/**
 * The app's answer about a repository with every field the page reads in place. A page that
 * trusts a list or an object to be there goes white when it is not.
 *
 * @param name the repository that was asked about, for an answer that does not say
 */
export function wholePlan(raw: unknown, name: string): PullRequestPlan {
  const given = (raw && typeof raw === 'object' ? raw : {}) as Record<string, unknown>
  const identity = (given.identity && typeof given.identity === 'object' ? given.identity : {}) as Record<string, unknown>
  const remote = (given.remote && typeof given.remote === 'object' ? given.remote : {}) as Record<string, unknown>
  const commits = (Array.isArray(given.commits) ? given.commits : []).flatMap((one): PullRequestCommit[] => {
    if (!one || typeof one !== 'object') return []
    const commit = one as Record<string, unknown>
    const id = text(commit.id)
    return id ? [{ id, subject: text(commit.subject) ?? '' }] : []
  })
  return {
    name: text(given.name) ?? name,
    branch: text(given.branch),
    base: text(given.base),
    ownBranch: given.ownBranch === true,
    changedFiles: count(given.changedFiles),
    // a list without its count still counts
    unpushed: count(given.unpushed) || commits.length,
    pushed: given.pushed === true,
    commits,
    identity: { name: text(identity.name), email: text(identity.email) },
    remote: { host: text(remote.host), kind: KINDS.has(remote.kind as RemoteKind) ? (remote.kind as RemoteKind) : 'unknown', web: text(remote.web) },
    url: text(given.url),
    title: text(given.title),
    description: text(given.description),
    problem: text(given.problem),
  }
}

/** The app's answer to a commit or a push, with every field in place. */
export function wholeStep(raw: unknown, name: string): PullRequestStep {
  const given = (raw && typeof raw === 'object' ? raw : {}) as Record<string, unknown>
  return { plan: wholePlan(given.plan, name), done: given.done === true, problem: text(given.problem), output: text(given.output) }
}

/**
 * Which step a repository is at:
 * - `commit`: files are changed and not committed
 * - `move`: the agent committed by itself onto the branch the session started on
 * - `push`: commits wait on a branch of their own
 * - `open`: the branch is on the server, and the pull request is made in the browser
 * - `nothing`: none of these
 */
export type Stage = 'commit' | 'move' | 'push' | 'open' | 'nothing'

/**
 * @param prefer with commits waiting on an own branch and files changed again, both a push and a
 *               commit are possible. The push comes first, as after a commit that left files out,
 *               unless the person turned to the commit.
 */
export function stageOf(plan: PullRequestPlan, prefer: 'commit' | null = null): Stage {
  if (plan.ownBranch && plan.unpushed > 0) return plan.changedFiles > 0 && prefer === 'commit' ? 'commit' : 'push'
  if (plan.changedFiles > 0) return 'commit'
  if (plan.unpushed > 0) return 'move'
  return plan.ownBranch && plan.pushed ? 'open' : 'nothing'
}

/** What a server calls it: GitLab says merge request, the others pull request. */
export const requestWord = (kind: RemoteKind): string => (kind === 'gitlab' ? 'merge request' : 'pull request')

/** One line, without the dots a shortened title ends in. */
const oneLine = (title: string): string =>
  title
    .replace(/\s+/g, ' ')
    .trim()
    .replace(/(\.{3}|…)$/, '')
    .trim()

/** The longest a branch name's second half gets. */
const SLUG_CHARS = 40

/** The branch a session's changes start on: `triage/` and the session's title as a-z, 0-9 and dashes. */
export function branchFor(title: string): string {
  const slug = oneLine(title)
    .toLowerCase()
    .normalize('NFKD')
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/^-+/, '')
    .slice(0, SLUG_CHARS)
    .replace(/-+$/, '')
  return `triage/${slug || 'changes'}`
}

/** The longest a commit's first line gets before it is cut at a word. */
const SUBJECT_CHARS = 72

/** The first line of the commit: the session's title, cut to what a commit's first line holds. */
export function subjectFor(title: string): string {
  const line = oneLine(title).replace(/\.$/, '')
  if (line.length <= SUBJECT_CHARS) return line
  const cut = line.slice(0, SUBJECT_CHARS)
  const space = cut.lastIndexOf(' ')
  return (space > SUBJECT_CHARS / 2 ? cut.slice(0, space) : cut).replace(/[\s,;:.-]+$/, '')
}

/** The newest report the agent gave in a session, when it gave one. */
export function latestFindings(session: Session): Findings | null {
  for (let run = session.runs.length - 1; run >= 0; run -= 1) {
    const events = session.runs[run].events
    for (let index = events.length - 1; index >= 0; index -= 1) {
      const event = events[index]
      if (event.type === 'findings' && event.findings) return event.findings
    }
  }
  return null
}

/**
 * What the commit message starts as: the session's title, and under it what the agent reported,
 * so a reviewer reads what was wrong, why, and what the change does about it.
 */
export function messageFor(session: Session): string {
  const subject = subjectFor(session.title) || 'Changes from a triage session'
  const findings = latestFindings(session)
  const parts = findings
    ? [
        findings.summary?.trim() ? `What was wrong: ${findings.summary.trim()}` : '',
        findings.rootCause?.trim() ? `Root cause: ${findings.rootCause.trim()}` : '',
        findings.fix?.trim() ? `Fix: ${findings.fix.trim()}` : '',
      ].filter(Boolean)
    : []
  return [subject, ...parts].join('\n\n')
}

/** "1 commit", "3 commits". */
export const commitCount = (count: number): string => `${count} ${count === 1 ? 'commit' : 'commits'}`
/** "1 file", "3 files". */
export const fileCount = (count: number): string => `${count} ${count === 1 ? 'file' : 'files'}`
