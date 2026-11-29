import { useCallback, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import { api } from '../../lib/api'
import { cx } from '../../lib/cx'
import { branchFor, commitCount, fileCount, messageFor, requestWord, stageOf, type Stage } from '../../lib/pullRequest'
import { STATUS_WORD } from '../../lib/work'
import type { RepoChanges } from '../../types/changes'
import type { PullRequestCommit, PullRequestPlan, PullRequestStep } from '../../types/pullRequest'
import type { Session } from '../../types/triage'
import { INPUT } from '../devin/fields'
import { Lines } from '../Lines'
import { Spinner } from '../prompt/parts'
import { Button } from '../ui/Button'
import { CopyButton } from '../ui/CopyButton'
import { Icon } from '../ui/Icons'
import { Note, Path, STATUS_TONE, Tally } from './parts'

/**
 * A repository's changes on their way to a pull request, in three steps the person takes one at a
 * time: commit to a branch of its own, push, and make the pull request in the browser. The app
 * holds no token, and nothing leaves this machine before the click on Push.
 *
 * What a check can hold on to:
 * - the sheet: `[role="dialog"][aria-label="Pull request for <repo>"]`, closed by Escape or `button[aria-label="Close"]`
 * - where it stands: `[data-stage]` on the sheet is `loading`, `problem`, `commit`, `move`, `push`, `open` or `nothing`;
 *   the three steps are `ol[aria-label="Steps"] > li[data-state]` (`done`, `now`, `later`)
 * - step 1: `input[name="branch"]`, `textarea[name="message"]`, `input[type="checkbox"][data-file="<path>"]`,
 *   and `[data-step="commit"]` (which also moves commits the agent made, when that is the step)
 * - step 2: `[data-step="push"]`
 * - step 3: `a[data-step="open"]`, and `[data-copy="description"]`, `[data-copy="branch"]`
 * - beside a step: `[data-step="commit-first"]` (files changed since the last commit) and
 *   `[data-step="push-without"]` (push what is committed and leave the changed files)
 * - what went wrong, in words: `[role="alert"][data-failure]` with git's lines under it;
 *   why a button did nothing: `[role="alert"][data-why-not]`; who commits: `[data-identity]`
 */

interface Props {
  /** the repository's folder name in the workspace */
  name: string
  /** what git says is changed in it right now, as the Changes tab has it */
  repo?: RepoChanges
  /** the session the changes were made in: its title and its report start the branch and the message */
  session: Session
  /** something was committed or pushed: what is changed is read again */
  onChanged: () => void
  onClose: () => void
}

const STEPS = ['Commit', 'Push', 'Pull request']
const AT: Record<Stage, number> = { commit: 0, move: 0, push: 1, open: 2, nothing: -1 }
const LABEL = 'mb-1 block text-caption font-medium text-secondary'
const CODE = 'font-mono text-code [overflow-wrap:anywhere]'

/** Where the person is among the three steps. */
function Steps({ stage }: { stage: Stage }) {
  const at = AT[stage]
  return (
    <ol aria-label="Steps" className="flex shrink-0 items-center gap-2 border-b border-stroke-light px-4 py-2.5 text-caption font-medium">
      {STEPS.map((label, index) => {
        const state = at < 0 || index > at ? 'later' : index < at ? 'done' : 'now'
        return (
          <li key={label} data-state={state} aria-current={state === 'now' ? 'step' : undefined} className="flex min-w-0 items-center gap-1.5">
            {index > 0 && <span aria-hidden="true" className="mr-0.5 h-px w-3 shrink-0 bg-stroke sm:w-5" />}
            <span
              aria-hidden="true"
              className={cx(
                'flex h-[18px] w-[18px] shrink-0 items-center justify-center rounded-full font-semibold tabular-nums',
                state === 'done' ? 'bg-healthy text-white' : state === 'now' ? 'bg-accent text-white' : 'border border-stroke text-tertiary',
              )}
            >
              {state === 'done' ? <Icon name="check" size={11} strokeWidth={2.6} /> : index + 1}
            </span>
            <span className={cx('truncate', state === 'now' ? 'text-primary' : state === 'done' ? 'text-secondary' : 'text-tertiary')}>
              {label}
              {state === 'done' && <span className="sr-only"> (done)</span>}
            </span>
          </li>
        )
      })}
    </ol>
  )
}

/** A button with words on it that copies a text, and says for a moment that it did. */
function CopyText({ text, what, children }: { text: string; what: string; children: ReactNode }) {
  const [copied, setCopied] = useState(false)
  useEffect(() => {
    if (!copied) return
    const timer = window.setTimeout(() => setCopied(false), 1500)
    return () => window.clearTimeout(timer)
  }, [copied])
  return (
    <Button
      type="button"
      size="sm"
      variant="capsule"
      data-copy={what}
      onClick={() => {
        void navigator.clipboard?.writeText(text)
        setCopied(true)
      }}
    >
      <Icon name={copied ? 'check' : 'copy'} size={13} className={copied ? 'text-healthy' : undefined} />
      {copied ? 'Copied' : children}
    </Button>
  )
}

/** A line to run in Terminal, with a button that copies it. */
function Command({ line }: { line: string }) {
  return (
    <div className="flex items-start gap-1 rounded-sm bg-surface px-2.5 py-1.5">
      <code className={cx(CODE, 'min-w-0 flex-1 text-primary')}>{line}</code>
      <CopyButton text={line} label={`Copy ${line}`} className="-my-0.5" />
    </div>
  )
}

/** The commits a push would send, newest first. */
function Commits({ commits, count }: { commits: PullRequestCommit[]; count: number }) {
  if (commits.length === 0) return null
  return (
    <ul aria-label="Commits" className="space-y-1">
      {commits.map((commit) => (
        <li key={commit.id} className="flex items-baseline gap-2.5">
          <code className="shrink-0 font-mono text-code text-tertiary">{commit.id}</code>
          <span className="min-w-0 text-footnote text-primary [overflow-wrap:anywhere]">{commit.subject || 'No message'}</span>
        </li>
      ))}
      {count > commits.length && <li className="text-caption text-tertiary">and {count - commits.length} more</li>}
    </ul>
  )
}

/** The one thing to do next. It is never disabled: grey means "not yet", and a click on it says why. */
function Primary({ step, ready, busy, onClick, children }: { step: string; ready: boolean; busy: boolean; onClick: () => void; children: ReactNode }) {
  return (
    <button
      type="button"
      data-step={step}
      aria-disabled={!ready || busy}
      aria-busy={busy || undefined}
      onClick={onClick}
      className={cx(
        'flex min-h-10 w-full select-none items-center justify-center gap-2 rounded-md px-4 py-2 text-footnote font-medium transition-all duration-150 active:scale-[0.99]',
        ready || busy ? 'bg-accent text-white shadow-sm hover:brightness-110' : 'bg-surface-secondary text-tertiary hover:text-secondary',
        busy && 'cursor-progress',
      )}
    >
      {busy && <Spinner size={13} className="border-white/40 border-t-white" />}
      <span className="min-w-0 [overflow-wrap:anywhere]">{children}</span>
    </button>
  )
}

/** A second thing that can be done, said quietly under the first. */
function Quiet({ step, onClick, children }: { step: string; onClick: () => void; children: ReactNode }) {
  return (
    <button type="button" data-step={step} onClick={onClick} className="rounded-sm text-left text-caption font-medium text-accent hover:underline">
      {children}
    </button>
  )
}

export function PullRequestSheet({ name, repo, session, onChanged, onClose }: Props) {
  const [plan, setPlan] = useState<PullRequestPlan | null>(null)
  /** why the repository could not be asked about at all */
  const [unread, setUnread] = useState<string | null>(null)
  const [busy, setBusy] = useState<'plan' | 'commit' | 'push' | null>('plan')
  const [branch, setBranch] = useState('')
  const [message, setMessage] = useState('')
  /** the changed files the person took out of the commit; one that changes later starts in it */
  const [left, setLeft] = useState<Set<string>>(() => new Set())
  /** what git or the app said about the last step that did not work */
  const [failure, setFailure] = useState<{ problem: string; output: string | null } | null>(null)
  /** why the button that was just clicked did nothing */
  const [whyNot, setWhyNot] = useState<string | null>(null)
  /** with commits waiting and files changed again, which of the two the person turned to */
  const [prefer, setPrefer] = useState<'commit' | null>(null)

  const sheet = useRef<HTMLDivElement>(null)
  const branchField = useRef<HTMLInputElement>(null)
  const messageField = useRef<HTMLTextAreaElement>(null)
  const alive = useRef(true)
  const working = useRef(false)
  const named = useRef(false)
  const owed = useRef(false)
  useEffect(() => {
    alive.current = true
    return () => {
      alive.current = false
    }
  }, [])

  // read when the first answer is in, not while the session goes on behind the sheet
  const about = useRef(session)
  about.current = session
  const onChangedNow = useRef(onChanged)
  onChangedNow.current = onChanged
  const listed = useRef(0)
  listed.current = repo?.files.length ?? 0

  /**
   * What an answer about the repository means for the fields. The branch and the message start
   * as the session's, once: a branch of its own is not the person's to name, and a commit that
   * follows others on it is about something the session's title does not say.
   */
  const take = useCallback((next: PullRequestPlan) => {
    setPlan(next)
    const started = next.ownBranch && (next.pushed || next.unpushed > 0)
    if (next.ownBranch && next.branch) {
      setBranch(next.branch)
    } else if (!named.current) {
      setBranch(branchFor(about.current.title))
    }
    if (!named.current && !started) setMessage(messageFor(about.current))
    // a commit with nothing written yet: the cursor is owed to where the words are missing
    if (!named.current && started && stageOf(next) === 'commit') owed.current = true
    named.current = true
    // the tab under the sheet may be a moment behind what git says now
    if (!next.problem && next.changedFiles > 0 !== listed.current > 0) onChangedNow.current()
  }, [])

  /** @param quiet without a spinner in place of the step: something may have changed behind the sheet */
  const read = useCallback(
    async (quiet: boolean): Promise<PullRequestPlan | null> => {
      if (working.current) return null
      if (!quiet) setBusy('plan')
      try {
        const next = await api.pullRequest(name)
        if (!alive.current) return null
        setUnread(null)
        take(next)
        return next
      } catch (reason) {
        if (!alive.current) return null
        // an answer that did not come says nothing new about a repository that was read before
        if (!quiet) setUnread(reason instanceof TypeError ? 'The app is not answering.' : reason instanceof Error ? reason.message : String(reason))
        return null
      } finally {
        if (alive.current && !quiet) setBusy(null)
      }
    },
    [name, take],
  )

  useEffect(() => {
    void read(false)
  }, [read])

  // the agent may change a file or commit while the sheet is open: what git says in the tab is the cue to ask again
  const seen = repo ? `${repo.branch ?? ''}|${repo.commit ?? ''}|${repo.files.length}|${repo.unpushed}|${repo.ownBranch}` : ''
  const first = useRef(true)
  useEffect(() => {
    if (first.current) {
      first.current = false
      return
    }
    void read(true)
  }, [seen, read])

  // the sheet takes the keyboard when it opens, so Escape closes it and Tab starts at its first field
  useEffect(() => {
    sheet.current?.focus()
  }, [])

  // paid once the field is on the page, and only while the person has not gone anywhere else
  useEffect(() => {
    if (!owed.current || !messageField.current) return
    owed.current = false
    if (document.activeElement === sheet.current) messageField.current.focus()
  })

  // the message is as tall as what is written in it: nothing scrolls inside the sheet but the sheet
  useLayoutEffect(() => {
    const field = messageField.current
    if (!field) return
    field.style.height = 'auto'
    field.style.height = `${field.scrollHeight + 2}px`
  })

  const stage: Stage = plan ? stageOf(plan, prefer) : 'nothing'
  // a step that is done takes its button away, and the keyboard with it: the sheet takes it back,
  // so Escape still closes it and Tab starts at the next step
  useEffect(() => {
    const active = document.activeElement
    if (!active || active === document.body) sheet.current?.focus()
  }, [stage, busy])
  const files = repo?.files ?? []
  const chosen = files.filter((file) => !left.has(file.path))
  // the list is what the person sees; the count alone is all there is until the list is read
  const changed = files.length || (plan?.changedFiles ?? 0)
  const noun = requestWord(plan?.remote.kind ?? 'unknown')
  const host = plan?.remote.host ?? null
  const target = plan?.ownBranch && plan.branch ? plan.branch : branch.trim()
  const missing = plan ? [!plan.identity.name && 'name', !plan.identity.email && 'email'].filter((part): part is string => !!part) : []

  /** What an answer to a step means for the sheet. */
  const settle = (answer: PullRequestStep, fallback: string): boolean => {
    take(answer.plan)
    if (answer.done && !answer.problem) {
      setFailure(null)
      return true
    }
    setFailure({ problem: answer.problem ?? fallback, output: answer.output })
    return false
  }
  const failed = (reason: unknown) => {
    setFailure({ problem: reason instanceof TypeError ? 'The app is not answering, so nothing was done.' : reason instanceof Error ? reason.message : String(reason), output: null })
  }
  const refuse = (why: string, field?: HTMLElement | null) => {
    setWhyNot(why)
    field?.focus()
  }

  /** Why the branch as typed cannot be used, or null. Git and the app know the rest, and say it when asked. */
  const branchTrouble = (): string | null => {
    if (plan?.ownBranch) return null
    if (!branch.trim()) return 'Name the branch first.'
    if (/\s/.test(branch.trim())) return 'A branch name cannot have spaces. Use dashes instead.'
    return null
  }

  const commit = async () => {
    if (!plan || working.current) return
    const moving = stage === 'move'
    const trouble = branchTrouble()
    if (trouble) return refuse(trouble, branchField.current)
    if (!moving) {
      if (!message.trim()) return refuse(`Write a message first. Its first line becomes the title of the ${noun}.`, messageField.current)
      if (files.length === 0) return refuse('The list of changed files is still being read. Try again in a moment.')
      if (chosen.length === 0) return refuse('Tick at least one file to commit.')
    }
    setWhyNot(null)
    working.current = true
    setBusy('commit')
    try {
      if (!moving && missing.length > 0) {
        // the person may have told git who they are in Terminal a moment ago
        const now = await api.pullRequest(name)
        if (!alive.current) return
        take(now)
        if (!now.identity.name || !now.identity.email) {
          return refuse('Git does not know who you are yet, and a commit needs that. Run what is shown above in Terminal, then try again.')
        }
      }
      const answer = await api.commitChanges(name, { branch: target, message: moving ? '' : message.trim(), files: moving ? [] : chosen.map((file) => file.path) })
      if (!alive.current) return
      if (settle(answer, moving ? 'The commits could not be moved, and git gave no reason.' : 'The commit was not made, and git gave no reason.')) {
        // the next commit on this branch is about something else
        if (!moving) setMessage('')
        setLeft(new Set())
        setPrefer(null)
      }
    } catch (reason) {
      if (alive.current) failed(reason)
    } finally {
      working.current = false
      if (alive.current) setBusy(null)
      onChanged()
    }
  }

  const push = async () => {
    if (!plan || working.current) return
    setWhyNot(null)
    working.current = true
    setBusy('push')
    try {
      const answer = await api.pushBranch(name)
      if (!alive.current) return
      settle(answer, 'The push did not go through, and git gave no reason.')
    } catch (reason) {
      if (alive.current) failed(reason)
    } finally {
      working.current = false
      if (alive.current) setBusy(null)
      onChanged()
    }
  }

  const trouble = (failure || whyNot) && (
    <div className="space-y-2.5">
      {failure && (
        <div role="alert" data-failure className="rounded-md bg-critical-tint px-3 py-2.5">
          <p className="flex items-start gap-2 text-caption text-primary">
            <Icon name="warning" size={14} className="mt-px shrink-0 text-critical" />
            <span className="min-w-0 break-words">{failure.problem}</span>
          </p>
          {failure.output && (
            <div className="min-w-0 pl-[22px]">
              <Lines text={failure.output} columns={false} ends="both" className="text-secondary" />
            </div>
          )}
        </div>
      )}
      {whyNot && (
        <p role="alert" data-why-not className="flex items-start gap-1.5 text-caption text-primary">
          <Icon name="info" size={13} className="mt-px shrink-0 text-accent" />
          <span>{whyNot}</span>
        </p>
      )}
    </div>
  )

  const into = plan?.base && (
    <p className="mt-1.5 text-caption text-secondary">
      The {noun} will ask to merge into <code className={cx(CODE, 'text-primary')}>{plan.base}</code>.
    </p>
  )

  const branchPart = plan && (
    <div>
      {plan.ownBranch && plan.branch ? (
        <p className="text-footnote text-primary">
          This commit goes onto <code className={CODE}>{plan.branch}</code>.
        </p>
      ) : (
        <label className="block">
          <span className={LABEL}>New branch</span>
          <input
            ref={branchField}
            name="branch"
            value={branch}
            onChange={(event) => {
              setBranch(event.target.value)
              setWhyNot(null)
            }}
            spellCheck={false}
            autoComplete="off"
            autoCorrect="off"
            autoCapitalize="off"
            className={cx(INPUT, 'font-mono')}
          />
        </label>
      )}
      {into}
      {/* commits made earlier on the started branch come along, and that must not be a surprise */}
      {stage === 'commit' && !plan.ownBranch && plan.unpushed > 0 && plan.branch && (
        <p data-carried className="mt-1.5 text-caption text-secondary">
          {plan.unpushed === 1 ? '1 commit that is' : `${plan.unpushed} commits that are`} on <code className={cx(CODE, 'text-primary')}>{plan.branch}</code> and not pushed{' '}
          {plan.unpushed === 1 ? 'goes' : 'go'} to the new branch too. <code className={cx(CODE, 'text-primary')}>{plan.branch}</code> is then set back to where the server has it, and nothing is
          lost.
        </p>
      )}
    </div>
  )

  let body: ReactNode
  if (!plan) {
    body = unread ? (
      <div className="space-y-3">
        <Note tone="warning">Where {name} stands could not be read: {unread}</Note>
        <Button size="sm" variant="capsule" onClick={() => void read(false)}>
          Try again
        </Button>
      </div>
    ) : (
      <p role="status" className="flex items-center gap-2 py-6 text-footnote text-secondary">
        <Spinner size={12} />
        Reading where {name} stands…
      </p>
    )
  } else if (plan.problem) {
    body = (
      <div className="space-y-3">
        <Note tone="warning">{plan.problem}</Note>
        <Button size="sm" variant="capsule" onClick={() => void read(false)}>
          {busy === 'plan' ? <Spinner size={11} /> : <Icon name="refresh" size={13} />}
          Check again
        </Button>
      </div>
    )
  } else if (stage === 'commit') {
    const ready = !branchTrouble() && !!message.trim() && chosen.length > 0 && missing.length === 0
    body = (
      <div className="space-y-5">
        {plan.ownBranch && plan.pushed && <p className="text-footnote text-secondary">This branch is on {host ?? 'the server'} already. Its {noun} gets this commit after the next push.</p>}
        {branchPart}
        <label className="block">
          <span className={LABEL}>Message</span>
          <textarea
            ref={messageField}
            name="message"
            value={message}
            rows={3}
            onChange={(event) => {
              setMessage(event.target.value)
              setWhyNot(null)
            }}
            placeholder="What this commit changes, in a line"
            className={cx(INPUT, 'block resize-none overflow-hidden text-footnote leading-[1.5]')}
          />
          <span className="mt-1 block text-caption text-tertiary">The first line becomes the title of the {noun}.</span>
        </label>
        <fieldset className="min-w-0">
          <legend className="sr-only">Files to commit</legend>
          <div className="mb-1 flex items-baseline justify-between gap-3">
            <span className="text-caption font-medium text-secondary">{chosen.length === files.length ? `Files (${files.length})` : `Files (${chosen.length} of ${files.length})`}</span>
            {files.length > 3 && (
              <button
                type="button"
                data-all-files
                onClick={() => {
                  setLeft(chosen.length === 0 ? new Set() : new Set(files.map((file) => file.path)))
                  setWhyNot(null)
                }}
                className="rounded-sm text-caption font-medium text-accent hover:underline"
              >
                {chosen.length === 0 ? 'Tick all' : 'Untick all'}
              </button>
            )}
          </div>
          {files.length === 0 ? (
            <p role="status" className="flex items-center gap-2 text-caption text-tertiary">
              <Spinner size={11} />
              Reading the changed files…
            </p>
          ) : (
            <ul>
              {files.map((file) => (
                <li key={file.path} className="min-w-0">
                  <label className="flex cursor-pointer items-baseline gap-2 rounded-sm py-1">
                    <input
                      type="checkbox"
                      data-file={file.path}
                      checked={!left.has(file.path)}
                      onChange={(event) => {
                        setLeft((current) => {
                          const next = new Set(current)
                          if (event.target.checked) next.delete(file.path)
                          else next.add(file.path)
                          return next
                        })
                        setWhyNot(null)
                      }}
                      className="h-3.5 w-3.5 shrink-0 translate-y-0.5 accent-(--color-neutral)"
                    />
                    <span className={cx('w-[3.75rem] shrink-0 text-caption font-medium', STATUS_TONE[file.status])}>{STATUS_WORD[file.status]}</span>
                    <Path path={file.path} className="min-w-0 flex-1 text-code text-primary" />
                    <Tally additions={file.additions} deletions={file.deletions} />
                  </label>
                </li>
              ))}
            </ul>
          )}
          {repo?.truncated && <p className="mt-1.5 text-caption text-tertiary">More files are changed than are listed. The ones that are not listed stay uncommitted.</p>}
        </fieldset>
        {missing.length === 0 ? (
          <p data-identity className="text-caption text-secondary">
            Commits as <span className="font-medium text-primary">{plan.identity.name}</span> <span className="[overflow-wrap:anywhere]">&lt;{plan.identity.email}&gt;</span>
          </p>
        ) : (
          <div data-identity role="alert" className="space-y-2 rounded-md bg-warning-tint px-3 py-2.5">
            <p className="flex items-start gap-2 text-caption text-primary">
              <Icon name="warning" size={14} className="mt-px shrink-0 text-warning" />
              <span>
                Git does not know your {missing.join(' and ')} yet, and a commit is signed with {missing.length === 2 ? 'both' : 'it'}. Run {missing.length === 2 ? 'these' : 'this'} in Terminal, with your
                own {missing.join(' and ')}:
              </span>
            </p>
            <div className="space-y-1.5 pl-[22px]">
              {!plan.identity.name && <Command line={'git config --global user.name "Your Name"'} />}
              {!plan.identity.email && <Command line={'git config --global user.email "you@example.com"'} />}
              <Button size="sm" variant="capsule" className="bg-surface" onClick={() => void read(true)}>
                <Icon name="refresh" size={13} />
                Check again
              </Button>
            </div>
          </div>
        )}
        {trouble}
        <div className="space-y-2.5">
          <Primary step="commit" ready={ready} busy={busy === 'commit'} onClick={() => void commit()}>
            {busy === 'commit' ? 'Committing…' : chosen.length > 0 ? `Commit ${fileCount(chosen.length)}${target ? ` to ${target}` : ''}` : `Commit${target ? ` to ${target}` : ''}`}
          </Primary>
          <p className="text-caption text-tertiary">A commit stays on this Mac. Nothing is sent anywhere yet.</p>
          {plan.ownBranch && plan.unpushed > 0 && (
            <Quiet
              step="push-without"
              onClick={() => {
                setPrefer(null)
                setWhyNot(null)
              }}
            >
              Push the {commitCount(plan.unpushed)} already made, without these changes
            </Quiet>
          )}
        </div>
      </div>
    )
  } else if (stage === 'move') {
    const ready = !branchTrouble()
    body = (
      <div className="space-y-5">
        <p className="text-footnote text-primary">
          {plan.unpushed === 1 ? '1 commit is' : `${plan.unpushed} commits are`} on <code className={CODE}>{plan.branch ?? 'this branch'}</code> and not pushed. A {noun} needs a branch of its own.
        </p>
        <Commits commits={plan.commits} count={plan.unpushed} />
        {branchPart}
        {trouble}
        <div className="space-y-2.5">
          <Primary step="commit" ready={ready} busy={busy === 'commit'} onClick={() => void commit()}>
            {busy === 'commit' ? 'Moving…' : `Move ${plan.unpushed === 1 ? 'it' : 'them'}${target ? ` to ${target}` : ' to a new branch'}`}
          </Primary>
          <p className="text-caption text-tertiary">This happens on this Mac. Nothing is sent anywhere yet.</p>
        </div>
      </div>
    )
  } else if (stage === 'push') {
    const where = host ?? 'origin'
    body = (
      <div className="space-y-5">
        <div className="space-y-3">
          <p className="text-footnote text-primary">
            {plan.pushed ? (
              <>
                {plan.unpushed === 1 ? '1 new commit is' : `${plan.unpushed} new commits are`} on <code className={CODE}>{plan.branch}</code> and {plan.unpushed === 1 ? 'has' : 'have'} not left this Mac
                yet. The {noun} gets {plan.unpushed === 1 ? 'it' : 'them'} with this push.
              </>
            ) : (
              <>
                {plan.unpushed === 1 ? '1 commit is' : `${plan.unpushed} commits are`} ready on <code className={CODE}>{plan.branch}</code>. Nothing has left this Mac yet.
              </>
            )}
          </p>
          <Commits commits={plan.commits} count={plan.unpushed} />
        </div>
        <p className="text-caption text-secondary">
          A push sends <code className={cx(CODE, 'text-primary')}>{plan.branch}</code> to <span className="font-medium text-primary [overflow-wrap:anywhere]">{where}</span> with your own git login. The app holds no
          password and no token.{plan.base && !plan.pushed ? (
            <>
              {' '}
              Nothing is merged: <code className={cx(CODE, 'text-primary')}>{plan.base}</code> stays as it is until the {noun} is accepted there.
            </>
          ) : null}
        </p>
        {changed > 0 && (
          <p className="flex flex-wrap items-baseline gap-x-2 gap-y-1 rounded-md bg-surface-secondary px-3 py-2 text-caption text-secondary">
            <span>
              {changed === 1 ? '1 file is' : `${changed} files are`} changed and not committed. {changed === 1 ? 'It stays' : 'They stay'} out of this push.
            </span>
            <Quiet
              step="commit-first"
              onClick={() => {
                setPrefer('commit')
                setWhyNot(null)
              }}
            >
              Commit {changed === 1 ? 'it' : 'them'} first
            </Quiet>
          </p>
        )}
        {trouble}
        <div className="space-y-2.5">
          <Primary step="push" ready busy={busy === 'push'} onClick={() => void push()}>
            {busy === 'push' ? 'Pushing…' : `Push ${plan.branch ?? 'the branch'}`}
          </Primary>
          {busy === 'push' && (
            <p role="status" className="text-caption text-tertiary">
              A push over a VPN can take a while. The chat stays open beside this.
            </p>
          )}
        </div>
      </div>
    )
  } else if (stage === 'open') {
    body = (
      <div className="space-y-5">
        <p className="flex items-start gap-2 text-footnote text-primary">
          <Icon name="check" size={15} strokeWidth={2.2} className="mt-px shrink-0 text-healthy" />
          <span className="min-w-0">
            <code className={CODE}>{plan.branch}</code> is on {host ?? 'the server'}.
          </span>
        </p>
        {plan.title && (
          <div className="rounded-md border border-stroke-light px-3 py-2.5">
            <p className="text-footnote font-medium text-primary [overflow-wrap:anywhere]">{plan.title}</p>
            {plan.base && (
              <p className="mt-0.5 text-caption text-secondary">
                into <code className={CODE}>{plan.base}</code>
              </p>
            )}
          </div>
        )}
        {trouble}
        {plan.url ? (
          <div className="space-y-2.5">
            <a
              data-step="open"
              href={plan.url}
              target="_blank"
              rel="noreferrer"
              className="flex min-h-10 w-full select-none items-center justify-center gap-2 rounded-md bg-accent px-4 py-2 text-footnote font-medium text-white shadow-sm transition-all duration-150 hover:brightness-110 active:scale-[0.99]"
            >
              <span className="min-w-0 text-center [overflow-wrap:anywhere]">
                Create the {noun}
                {host ? ` on ${host}` : ''}
              </span>
              <Icon name="external" size={14} className="shrink-0" />
            </a>
            <p className="text-caption text-secondary">
              The page opens in your browser with the title and the description filled in. Creating the {noun} is your click there. If it exists already, the same page shows it.
            </p>
          </div>
        ) : (
          <div className="space-y-2 rounded-md bg-surface-secondary px-3 py-2.5">
            <p className="text-caption text-primary">
              The app does not know the pages of {host ?? 'this server'}, so it cannot open the {noun} page for you. Open one there by hand for this branch{plan.base ? (
                <>
                  , into <code className={CODE}>{plan.base}</code>
                </>
              ) : null}
              :
            </p>
            <div className="flex items-start gap-1 rounded-sm bg-surface px-2.5 py-1.5">
              <code className={cx(CODE, 'min-w-0 flex-1 text-primary')}>{plan.branch}</code>
              <span data-copy="branch">
                <CopyButton text={plan.branch ?? ''} label="Copy the branch name" className="-my-0.5" />
              </span>
            </div>
          </div>
        )}
        {plan.description && (
          <div className="flex flex-wrap items-center gap-x-3 gap-y-1.5">
            <CopyText text={plan.description} what="description">
              Copy the description
            </CopyText>
            <span className="text-caption text-tertiary">{plan.url ? 'In case the page did not take it.' : 'To paste into the page.'}</span>
          </div>
        )}
      </div>
    )
  } else {
    body = (
      <div className="space-y-4">
        <p className="text-footnote text-secondary">
          Nothing is changed in {name}
          {plan.branch ? (
            <>
              {' '}
              on <code className={CODE}>{plan.branch}</code>
            </>
          ) : null}
          , and nothing waits to be pushed. When the agent changes a file here, this is where it becomes a {noun}.
        </p>
        <Button size="sm" variant="capsule" onClick={onClose}>
          Back to the changes
        </Button>
      </div>
    )
  }

  return (
    <div
      ref={sheet}
      role="dialog"
      aria-label={`Pull request for ${name}`}
      data-stage={!plan ? (unread ? 'problem' : 'loading') : plan.problem ? 'problem' : stage}
      tabIndex={-1}
      onKeyDown={(event) => {
        if (event.key !== 'Escape' || event.defaultPrevented) return
        // the pane under it stays open
        event.preventDefault()
        event.stopPropagation()
        onClose()
      }}
      className="no-focus-ring animate-fade-in absolute inset-0 z-10 flex min-h-0 flex-col bg-surface"
    >
      <div className="flex h-12 shrink-0 items-center gap-2 border-b border-stroke-light pl-4 pr-2.5">
        <h2 className="flex min-w-0 items-baseline gap-2 text-footnote font-semibold text-primary">
          <span className="shrink-0">Pull request</span>
          <code className="truncate font-mono text-caption font-normal text-secondary">{name}</code>
        </h2>
        <button
          type="button"
          aria-label="Close"
          title="Close"
          onClick={onClose}
          className="ml-auto flex h-8 w-8 shrink-0 items-center justify-center rounded-full text-tertiary transition-colors hover:bg-surface-secondary hover:text-primary"
        >
          <Icon name="close" size={15} />
        </button>
      </div>
      {plan && !plan.problem && <Steps stage={stage} />}
      {/* the sheet scrolls as one; nothing inside it scrolls up and down by itself */}
      <div className="min-h-0 flex-1 overflow-y-auto overflow-x-hidden px-4 pb-10 pt-4">
        <div className="mx-auto w-full max-w-[38rem]">{body}</div>
      </div>
    </div>
  )
}
