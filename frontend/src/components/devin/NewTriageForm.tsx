import { useEffect, useMemo, useState, type ClipboardEvent, type DragEvent } from 'react'
import { devinApi } from '../../lib/devinApi'
import type { ClusterStatus } from '../../types/triage'
import type { DevinTriageRequest, ImageInput, Playbook, PlaybookMode, RepoTarget } from '../../types/devin'
import { Button } from '../ui/Button'
import { Card } from '../ui/Card'
import { Icon } from '../ui/Icons'
import { Check, Field, INPUT, Section } from './fields'

const DRAFT_KEY = 'triage.devin.draft'
const MAX_IMAGES = 10
const MAX_IMAGE_BYTES = 10 * 1024 * 1024
const SINCE = ['', '30m', '1h', '2h', '6h', '24h']

interface Draft {
  issue: string
  repos: RepoTarget[]
  context: string
  namespace: string
  workload: string
  since: string
  playbookMode: PlaybookMode
  playbookId: string
  maxAcuLimit: string
  review: boolean
}

const EMPTY: Draft = {
  issue: '',
  repos: [{ repo: '', branch: '', role: 'CODE', devinHasAccess: true }],
  context: '',
  namespace: '',
  workload: '',
  since: '1h',
  playbookMode: 'GENERATE',
  playbookId: '',
  maxAcuLimit: '',
  review: true,
}

function loadDraft(): Draft {
  try {
    const saved = localStorage.getItem(DRAFT_KEY)
    return saved ? { ...EMPTY, ...(JSON.parse(saved) as Partial<Draft>) } : EMPTY
  } catch {
    return EMPTY
  }
}

function fromRequest(request: DevinTriageRequest): Draft {
  return {
    issue: request.issue,
    repos: request.repos.length ? request.repos : EMPTY.repos,
    context: request.cluster.context ?? '',
    namespace: request.cluster.namespace ?? '',
    workload: request.cluster.workload ?? '',
    since: request.cluster.since ?? '',
    playbookMode: request.playbook.mode,
    playbookId: request.playbook.playbookId ?? '',
    maxAcuLimit: request.maxAcuLimit ? String(request.maxAcuLimit) : '',
    review: request.reviewBeforeSending,
  }
}

interface Props {
  clusters: ClusterStatus | null
  playbooks: Playbook[]
  playbooksError: string | null
  devinReady: boolean
  /** a previous triage's request, to start again with the same details */
  template?: DevinTriageRequest | null
  onStarted: (id: string) => void
  onStart: (request: DevinTriageRequest) => Promise<{ id: string }>
}

export function NewTriageForm({ clusters, playbooks, playbooksError, devinReady, template, onStart, onStarted }: Props) {
  const [draft, setDraft] = useState<Draft>(() => (template ? fromRequest(template) : loadDraft()))
  const [images, setImages] = useState<ImageInput[]>([])
  const [preview, setPreview] = useState<Playbook | null>(null)
  const [customBody, setCustomBody] = useState<string | null>(null)
  const [showPlaybook, setShowPlaybook] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    if (template) setDraft(fromRequest(template))
  }, [template])

  useEffect(() => {
    try {
      localStorage.setItem(DRAFT_KEY, JSON.stringify(draft))
    } catch {
      /* private window */
    }
  }, [draft])

  const set = <K extends keyof Draft>(key: K, value: Draft[K]) => setDraft((current) => ({ ...current, [key]: value }))
  const setRepo = (index: number, patch: Partial<RepoTarget>) =>
    set(
      'repos',
      draft.repos.map((repo, i) => (i === index ? { ...repo, ...patch } : repo)),
    )

  const filledRepos = useMemo(
    () => draft.repos.filter((repo) => repo.repo.trim()).map((repo) => ({ ...repo, repo: repo.repo.trim(), branch: repo.branch?.trim() || undefined })),
    [draft.repos],
  )
  const reposKey = JSON.stringify(filledRepos.map((repo) => [repo.repo, repo.role]))

  // the generated playbook follows the repositories; an edit is kept until the repositories change
  useEffect(() => {
    if (draft.playbookMode !== 'GENERATE') return
    let live = true
    devinApi
      .previewPlaybook(filledRepos)
      .then((playbook) => live && setPreview(playbook))
      .catch(() => live && setPreview(null))
    setCustomBody(null)
    return () => {
      live = false
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [reposKey, draft.playbookMode])

  const addImages = async (files: FileList | File[]) => {
    const list = Array.from(files).filter((file) => file.type.startsWith('image/'))
    const read = await Promise.all(
      list
        .filter((file) => file.size <= MAX_IMAGE_BYTES)
        .map(
          (file) =>
            new Promise<ImageInput>((resolve, reject) => {
              const reader = new FileReader()
              reader.onload = () => resolve({ name: file.name || 'pasted.png', dataUrl: String(reader.result) })
              reader.onerror = () => reject(reader.error)
              reader.readAsDataURL(file)
            }),
        ),
    )
    setImages((current) => [...current, ...read].slice(0, MAX_IMAGES))
  }

  const onPaste = (event: ClipboardEvent) => {
    const files = Array.from(event.clipboardData.files)
    if (files.some((file) => file.type.startsWith('image/'))) {
      event.preventDefault()
      void addImages(files)
    }
  }
  const onDrop = (event: DragEvent) => {
    event.preventDefault()
    void addImages(event.dataTransfer.files)
  }

  const contexts = clusters?.contexts ?? []
  const problem = !draft.issue.trim() && images.length === 0
    ? 'Describe the problem or paste a screenshot.'
    : filledRepos.length === 0 && !draft.namespace.trim()
      ? 'Name a repository or a namespace.'
      : draft.playbookMode === 'EXISTING' && !draft.playbookId.trim()
        ? 'Choose a playbook.'
        : null

  const start = async () => {
    if (problem || busy) return
    setBusy(true)
    setError(null)
    try {
      const acu = Number.parseInt(draft.maxAcuLimit, 10)
      const triage = await onStart({
        issue: draft.issue.trim(),
        images,
        repos: filledRepos,
        cluster: {
          context: draft.context || undefined,
          namespace: draft.namespace.trim() || undefined,
          workload: draft.workload.trim() || undefined,
          since: draft.since || undefined,
        },
        playbook: {
          mode: draft.playbookMode,
          playbookId: draft.playbookMode === 'EXISTING' ? draft.playbookId.trim() : undefined,
          customBody: draft.playbookMode === 'GENERATE' && customBody !== null && customBody !== preview?.body ? customBody : undefined,
        },
        maxAcuLimit: Number.isFinite(acu) && acu > 0 ? acu : undefined,
        reviewBeforeSending: draft.review,
      })
      setImages([])
      onStarted(triage.id)
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusy(false)
    }
  }

  return (
    <Card title="New triage with Devin">
      <div className="space-y-4">
        <p className="text-caption text-tertiary">
          Devin works in its own machines and cannot reach your clusters. This app collects the evidence here with your oc login, packages any
          repository Devin cannot see, and sends both to a new Devin session.
        </p>

        <Field label="What is wrong" hint="Paste or drop screenshots straight into the box.">
          <div onDrop={onDrop} onDragOver={(e) => e.preventDefault()}>
            <textarea
              value={draft.issue}
              onChange={(e) => set('issue', e.target.value)}
              onPaste={onPaste}
              rows={4}
              placeholder="Checkout pods in UAT crash on start since this morning's deploy. Prod is fine."
              className={`${INPUT} resize-y p-3 text-sm`}
            />
          </div>
        </Field>
        <label className="inline-flex cursor-pointer items-center gap-1.5 rounded-full border border-stroke-light px-3 py-1.5 text-caption text-secondary hover:bg-surface-secondary hover:text-primary">
          <input
            type="file"
            accept="image/*"
            multiple
            className="sr-only"
            aria-label="Add screenshots"
            onChange={(e) => {
              if (e.target.files) void addImages(e.target.files)
              e.target.value = ''
            }}
          />
          Add screenshots
        </label>
        {images.length > 0 && (
          <div className="flex flex-wrap gap-2">
            {images.map((image, index) => (
              <div key={index} className="group relative">
                <img src={image.dataUrl} alt={image.name} className="h-16 w-24 rounded-sm border border-stroke-light object-cover" />
                <button
                  type="button"
                  aria-label={`Remove ${image.name}`}
                  onClick={() => setImages(images.filter((_, i) => i !== index))}
                  className="absolute -right-1.5 -top-1.5 flex h-5 w-5 items-center justify-center rounded-full bg-surface text-tertiary shadow-sm hover:text-primary"
                >
                  <Icon name="close" size={12} />
                </button>
              </div>
            ))}
          </div>
        )}

        <Section
          title="Repositories"
          aside={
            <Button
              size="sm"
              variant="capsule"
              onClick={() => set('repos', [...draft.repos, { repo: '', branch: '', role: 'DEPLOY', devinHasAccess: false }])}
            >
              Add repository
            </Button>
          }
        >
          <div className="space-y-3">
            {draft.repos.map((repo, index) => (
              <div key={index} className="rounded-md border border-stroke-light p-3">
                <div className="grid gap-2 sm:grid-cols-[minmax(0,2fr)_minmax(0,1fr)_auto]">
                  <input
                    aria-label="Repository"
                    value={repo.repo}
                    onChange={(e) => setRepo(index, { repo: e.target.value })}
                    placeholder="owner/App-123-checkout"
                    className={INPUT}
                  />
                  <input
                    aria-label="Branch"
                    value={repo.branch ?? ''}
                    onChange={(e) => setRepo(index, { branch: e.target.value })}
                    placeholder="branch (default)"
                    className={INPUT}
                  />
                  <select
                    aria-label="Kind"
                    value={repo.role}
                    onChange={(e) => setRepo(index, { role: e.target.value as RepoTarget['role'] })}
                    className={`${INPUT} sm:w-32`}
                  >
                    <option value="CODE">Code (CI)</option>
                    <option value="DEPLOY">Deploy (CD)</option>
                  </select>
                </div>
                <div className="mt-2 flex flex-wrap items-center justify-between gap-2">
                  <Check checked={repo.devinHasAccess} onChange={(next) => setRepo(index, { devinHasAccess: next })}>
                    Devin has this repository synced
                    {!repo.devinHasAccess && <span className="text-tertiary"> · the app fetches it with your git login and uploads it</span>}
                  </Check>
                  {draft.repos.length > 1 && (
                    <Button size="sm" variant="ghost" onClick={() => set('repos', draft.repos.filter((_, i) => i !== index))}>
                      Remove
                    </Button>
                  )}
                </div>
                {!repo.devinHasAccess && (
                  <input
                    aria-label="Local checkout"
                    value={repo.localPath ?? ''}
                    onChange={(e) => setRepo(index, { localPath: e.target.value || undefined })}
                    placeholder="optional: a local checkout to upload instead, e.g. ~/code/App-123-checkout-cd"
                    className={`${INPUT} mt-2`}
                  />
                )}
              </div>
            ))}
          </div>
        </Section>

        <Section title="Where it shows on OpenShift">
          <div className="grid gap-3 sm:grid-cols-2">
            <Field label="Cluster login" hint={clusters?.problem ?? undefined}>
              <select value={draft.context} onChange={(e) => set('context', e.target.value)} className={INPUT}>
                <option value="">Current ({clusters?.currentContext ?? 'none'})</option>
                {contexts.map((context) => (
                  <option key={context.name} value={context.name}>
                    {context.name}
                    {context.login === 'expired' ? ' (login expired)' : ''}
                  </option>
                ))}
              </select>
            </Field>
            <Field label="Namespace" hint="Leave empty to send no cluster evidence.">
              <input value={draft.namespace} onChange={(e) => set('namespace', e.target.value)} placeholder="checkout-uat" className={INPUT} />
            </Field>
            <Field label="Deployment or label selector" hint="Empty: the unhealthy pods in the namespace.">
              <input value={draft.workload} onChange={(e) => set('workload', e.target.value)} placeholder="checkout  or  app=checkout" className={INPUT} />
            </Field>
            <Field label="Logs from the last">
              <select value={draft.since} onChange={(e) => set('since', e.target.value)} className={INPUT}>
                {SINCE.map((value) => (
                  <option key={value} value={value}>
                    {value === '' ? 'Last 1000 lines' : value}
                  </option>
                ))}
              </select>
            </Field>
          </div>
        </Section>

        <Section title="Playbook">
          <div className="flex flex-wrap gap-2" role="radiogroup" aria-label="Playbook">
            {(
              [
                ['GENERATE', 'Generate from the repositories'],
                ['EXISTING', 'Use my playbook'],
                ['NONE', 'None'],
              ] as [PlaybookMode, string][]
            ).map(([mode, label]) => (
              <Button
                key={mode}
                size="sm"
                role="radio"
                aria-checked={draft.playbookMode === mode}
                variant={draft.playbookMode === mode ? 'primary' : 'capsule'}
                onClick={() => set('playbookMode', mode)}
              >
                {label}
              </Button>
            ))}
          </div>
          {draft.playbookMode === 'GENERATE' && (
            <div className="mt-3 text-caption text-tertiary">
              <p>
                The app writes a playbook for these repositories (how to read the evidence, code versus deploy repository, how to open the pull
                request), saves it in Devin once and reuses it next time.
                {preview?.playbookId && <span> One already exists for these repositories ({preview.playbookId}).</span>}
              </p>
              <button type="button" className="mt-1 text-accent hover:underline" onClick={() => setShowPlaybook(!showPlaybook)}>
                {showPlaybook ? 'Hide the playbook' : 'Show and edit the playbook'}
              </button>
              {showPlaybook && (
                <textarea
                  value={customBody ?? preview?.body ?? ''}
                  onChange={(e) => setCustomBody(e.target.value)}
                  rows={14}
                  className={`${INPUT} mt-2 font-mono text-caption2`}
                />
              )}
            </div>
          )}
          {draft.playbookMode === 'EXISTING' && (
            <div className="mt-3 grid gap-2 sm:grid-cols-2">
              {playbooks.length > 0 ? (
                <select value={draft.playbookId} onChange={(e) => set('playbookId', e.target.value)} className={INPUT} aria-label="Playbook">
                  <option value="">Choose a playbook</option>
                  {playbooks.map((playbook) => (
                    <option key={playbook.playbookId} value={playbook.playbookId}>
                      {playbook.title} {playbook.macro ? `(${playbook.macro})` : ''}
                    </option>
                  ))}
                </select>
              ) : (
                <input
                  value={draft.playbookId}
                  onChange={(e) => set('playbookId', e.target.value)}
                  placeholder="playbook-..."
                  className={INPUT}
                  aria-label="Playbook id"
                />
              )}
              {playbooksError && <p className="text-caption2 text-tertiary">Could not list playbooks ({playbooksError}); paste the id instead.</p>}
            </div>
          )}
        </Section>

        <Section title="Before it is sent">
          <div className="flex flex-wrap items-end gap-x-6 gap-y-3">
            <Check checked={draft.review} onChange={(next) => set('review', next)}>
              Let me look at the evidence before anything leaves this Mac
            </Check>
            <Field label="Spending cap (ACUs)" className="w-36">
              <input
                inputMode="numeric"
                value={draft.maxAcuLimit}
                onChange={(e) => set('maxAcuLimit', e.target.value.replace(/[^0-9]/g, ''))}
                placeholder="default"
                className={INPUT}
              />
            </Field>
          </div>
        </Section>

        {error && (
          <p role="alert" className="flex items-start gap-2 rounded-md bg-critical-tint p-3 text-caption text-critical">
            <Icon name="warning" size={14} className="mt-0.5 shrink-0" />
            {error}
          </p>
        )}

        <div className="flex flex-wrap items-center justify-end gap-3 border-t border-stroke-light pt-4">
          {problem && <span className="text-caption text-tertiary">{problem}</span>}
          {!problem && !devinReady && !draft.review && (
            <span className="text-caption text-warning">Devin is not set up yet; turn on review to gather evidence first.</span>
          )}
          <Button variant="primary" disabled={!!problem || busy || (!devinReady && !draft.review)} onClick={() => void start()}>
            {draft.review ? 'Gather evidence' : 'Start with Devin'}
            <Icon name="arrow-right" size={14} />
          </Button>
        </div>
      </div>
    </Card>
  )
}
