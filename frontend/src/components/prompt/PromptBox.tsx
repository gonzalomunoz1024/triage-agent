import { useEffect, useLayoutEffect, useRef, useState, type ClipboardEvent, type DragEvent, type ReactNode } from 'react'
import { cx } from '../../lib/cx'
import type { DevinOptionsState } from '../../hooks/useDevinOptions'
import type { PicksState } from '../../hooks/usePicks'
import { useStored } from '../../hooks/useStored'
import type { ImageInput, Playbook } from '../../types/devin'
import type { AgentInfo, ClusterStatus, PromptRequest, Skill, Skills, Toolset, WorkspaceStatus } from '../../types/triage'
import type { AgentOption } from '../../hooks/useAgent'
import { DevinOptions } from '../devin/DevinOptions'
import { ToolPicker } from '../ToolPicker'
import { Button } from '../ui/Button'
import { Icon } from '../ui/Icons'
import { AgentMenu, Waiting } from './AgentMenu'
import { ClusterPicker } from './ClusterPicker'
import { Chip, MenuNote, Popover, Spinner, ToolbarButton } from './parts'
import { RepoPicker } from './RepoPicker'
import { matchSkills, SkillPicker } from './SkillPicker'

/** The backend refuses more: the models do not accept a longer tool list. */
const MAX_TOOLS = 120
/** The toolset that carries every tool. The model picks from it; the person does not have to. */
const ALL_TOOLS = 'all'
/** The backend takes this many skills with one message. */
const MAX_SKILLS = 5
/** A "!" that starts a word, and what was typed after it, up to the cursor. */
const BANG = /(?:^|\s)!([\w-]*)$/
/** The box grows with what is typed up to this many pixels, then scrolls. */
const MAX_HEIGHT = 320
/** Screenshots one message can carry, and how large each may be. */
const MAX_IMAGES = 10
const MAX_IMAGE_BYTES = 10 * 1024 * 1024

/** What the box hands over when the person sends: the same for every agent. */
export type Composed = Omit<PromptRequest, 'agent' | 'conversation' | 'repos' | 'clusters'> & {
  /** screenshots pasted or dropped into the box, for an agent that takes them */
  images?: ImageInput[]
}

/** What only a session with Devin needs from the box. */
export interface DevinBox {
  state: DevinOptionsState
  playbooks: Playbook[]
  playbooksError: string | null
  /** why a session cannot start yet, in a sentence the person can act on */
  problem?: string
}

interface Sample {
  label: string
  prompt: string
  structured: boolean
}

/** One sample per check, so each check is a single click plus Send. */
const SAMPLES: Sample[] = [
  {
    label: 'Say hello',
    prompt: 'Reply with one short sentence confirming you received this from the Triage Agent app.',
    structured: false,
  },
  {
    label: 'Structured diagnosis',
    prompt:
      "A checkout pod restarts every few minutes. Its log ends with 'java.net.ConnectException: Connection refused: pricing-service:8080'. What is the most likely cause?",
    structured: true,
  },
  {
    label: 'Check my project with oc',
    prompt:
      'Look at the pods in my current OpenShift project. If any are not Running and Ready, check their events and logs and tell me the most likely cause. If everything is healthy, say so.',
    structured: false,
  },
  {
    label: 'Look at a repository',
    prompt:
      'List the repositories in the workspace. For the first one, tell me which branch is checked out, what the last three commits are, and whether there are uncommitted changes. If the workspace is empty, say so and tell me how to add one.',
    structured: false,
  },
]

type Menu = 'repos' | 'clusters' | 'skills' | 'agent' | 'options'

const MENU_LABEL: Record<Menu, string> = {
  repos: 'Repositories',
  clusters: 'Clusters',
  skills: 'Skills',
  agent: 'Agent',
  options: 'Options',
}

interface Props {
  /** VS Code is connected */
  connected: boolean
  /** the agent the prompt goes to, whichever kind it is; absent until the backend has answered once */
  agent: AgentInfo | undefined
  /** set while that agent is Devin: its options take the place of the tools under Options, and it takes screenshots */
  devin?: DevinBox
  agents: AgentOption[]
  onAgent: (id: string) => void
  toolsets: Toolset[]
  /** the session this box belongs to is still answering */
  busy: boolean
  /** home starts a session and offers everything to pick; reply carries one on and stays small */
  mode: 'home' | 'reply'
  /** the session can be stopped while a message can still be sent: an agent that takes messages as it works */
  stoppable?: boolean
  /** a reply box with nothing to choose: the session's agent and its settings are fixed */
  plain?: boolean
  /** why nothing can be sent into this session right now; shown in place of the usual words */
  blocked?: string
  /** text to put into the box; a new id replaces what is in it */
  seed?: { id: number; text: string }
  /** the seed is in the box now, so it is not put into the next box that opens */
  onSeeded?: () => void
  /** offer the sample prompts under the box */
  samples?: boolean
  /** shown under the box: what the chosen agent wants the person to know before sending */
  notes?: ReactNode
  /** the model asked the person something and waits: what is typed here is the answer */
  onAnswer?: (text: string) => void
  onSend: (request: Composed) => void
  onStop: () => void
  workspace: WorkspaceStatus | null
  clusters: ClusterStatus | null
  checkingClusters: boolean
  onRefreshClusters: () => Promise<ClusterStatus | null>
  picks: PicksState
  skills: Skills | null
  onRefreshSkills: () => void
}

/**
 * The one place the person talks to the agent from. On the home page it starts a session: what
 * to look at is picked from its toolbar (repositories with their branches, clusters, skills) and
 * shown as chips above the text. Inside a session it is the reply box.
 */
export function PromptBox({
  connected,
  agent,
  devin,
  agents,
  onAgent,
  toolsets,
  busy,
  mode,
  stoppable,
  plain,
  blocked,
  seed,
  onSeeded,
  samples,
  notes,
  onAnswer,
  onSend,
  onStop,
  workspace,
  clusters,
  checkingClusters,
  onRefreshClusters,
  picks,
  skills,
  onRefreshSkills,
}: Props) {
  const reply = mode === 'reply'
  // what waits on the person under another agent, so it is not missed from here
  const elsewhere = agents.reduce((count, option) => count + (option.id === agent?.id ? 0 : (option.waiting ?? 0)), 0)
  const [prompt, setPrompt] = useState('')
  const [menu, setMenu] = useState<Menu | null>(null)
  /** the repository whose branches the repositories menu opens on */
  const [branchesOf, setBranchesOf] = useState<string | null>(null)
  /** ids of the skills attached to the message being written */
  const [attached, setAttached] = useState<string[]>([])
  /** where the "!" being typed sits in the text, and what follows it */
  const [bang, setBang] = useState<{ start: number; query: string } | null>(null)
  const [skillQuery, setSkillQuery] = useState('')
  const [active, setActive] = useState(0)
  // each agent has its own models, so each keeps its own choice
  const [modelIds, setModelIds] = useState<Record<string, string>>({})
  const [structured, setStructured] = useState(false)
  const [autoRun, setAutoRun] = useStored('triage-auto-run', false)
  // only what the person switched off is remembered, so a tool that appears later starts on
  const [off, setOff] = useStored<string[]>('triage-tools-off', [])
  const [toolsOpen, setToolsOpen] = useState(false)
  const [images, setImages] = useState<ImageInput[]>([])
  const root = useRef<HTMLDivElement>(null)
  const box = useRef<HTMLTextAreaElement>(null)
  // screenshots go to an agent that takes them, with the message that starts the session
  const takesImages = !!devin && !reply

  // what was asked before, put back to start again from
  const seedId = seed?.id
  useEffect(() => {
    if (seed) {
      setPrompt(seed.text)
      box.current?.focus({ preventScroll: true })
      onSeeded?.()
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [seedId])

  const addImages = async (files: FileList | File[]) => {
    const list = Array.from(files).filter((file) => file.type.startsWith('image/') && file.size <= MAX_IMAGE_BYTES)
    const read = await Promise.all(
      list.map(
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
    if (takesImages && files.some((file) => file.type.startsWith('image/'))) {
      event.preventDefault()
      void addImages(files)
    }
  }
  const onDrop = (event: DragEvent) => {
    if (!takesImages) return
    event.preventDefault()
    void addImages(event.dataTransfer.files)
  }

  // a new session, or a session just opened, starts with the cursor where the typing goes
  useEffect(() => box.current?.focus({ preventScroll: true }), [mode])

  // the box is as tall as what is in it
  useLayoutEffect(() => {
    const area = box.current
    if (!area) return
    area.style.height = 'auto'
    area.style.height = `${Math.min(area.scrollHeight, MAX_HEIGHT)}px`
  }, [prompt, mode])

  // a menu closes on a click anywhere else, and on Escape wherever the cursor is
  useEffect(() => {
    if (!menu) return
    const onDown = (event: MouseEvent) => {
      if (root.current && !root.current.contains(event.target as Node)) setMenu(null)
    }
    const onKey = (event: KeyboardEvent) => {
      if (event.key !== 'Escape' || event.defaultPrevented) return
      setMenu(null)
      box.current?.focus()
    }
    document.addEventListener('mousedown', onDown)
    document.addEventListener('keydown', onKey)
    return () => {
      document.removeEventListener('mousedown', onDown)
      document.removeEventListener('keydown', onKey)
    }
  }, [menu])

  const ready = !!agent?.available
  const models = agent?.models ?? []
  const modelId = agent ? (modelIds[agent.id] ?? '') : ''
  // a model that disappeared (VS Code reloaded, policy changed) falls back to automatic
  const chosenModel = models.some((model) => model.id === modelId) ? modelId : ''
  const modelName = models.find((model) => model.id === chosenModel)?.name
  const answering = busy && !!onAnswer

  // the tools are for an agent in VS Code; Devin works in its own machines
  const choices = devin ? [] : (toolsets.find((candidate) => candidate.id === ALL_TOOLS)?.choices ?? [])
  const on = choices.filter((choice) => !off.includes(choice.name))
  // the list arrives most useful first, so what does not fit is the tail of VS Code's own tools
  const sent = on.slice(0, MAX_TOOLS)
  const everything = sent.length === choices.length

  const known = skills?.skills ?? []
  const attachedSkills = attached.map((id) => known.find((skill) => skill.id === id)).filter((skill): skill is Skill => !!skill)
  const shown = matchSkills(known, bang ? bang.query : skillQuery)

  // a repository that is still being pulled would be read half updated
  const waitingOnGit = !reply && picks.busy
  const typed = prompt.trim()
  const shownImages = takesImages ? images : []
  const hasSomething = typed.length > 0 || (!answering && (attachedSkills.length > 0 || shownImages.length > 0))
  const canSend = ready && !blocked && (!busy || answering) && !waitingOnGit && !(devin?.problem && !reply) && hasSomething

  const toggle = (next: Menu) => {
    if (menu === next) {
      setMenu(null)
      return
    }
    if (next === 'skills') {
      // skills are files: one written a moment ago should be in the list
      onRefreshSkills()
      setSkillQuery('')
      setActive(0)
      setBang(null)
    }
    if (next === 'repos') setBranchesOf(null)
    setMenu(next)
  }

  const attach = (skill: Skill) => {
    if (bang) {
      // the "!word" that was typed turns into the chip
      const before = prompt.slice(0, bang.start)
      const after = prompt.slice(bang.start + 1 + bang.query.length)
      setPrompt(before.endsWith(' ') && after.startsWith(' ') ? before + after.slice(1) : before + after)
      setBang(null)
      setMenu(null)
      setAttached((ids) => (ids.includes(skill.id) ? ids : [...ids, skill.id].slice(-MAX_SKILLS)))
      requestAnimationFrame(() => {
        box.current?.focus()
        box.current?.setSelectionRange(before.length, before.length)
      })
      return
    }
    // from the list several can be ticked, so it stays open
    setAttached((ids) => (ids.includes(skill.id) ? ids.filter((id) => id !== skill.id) : [...ids, skill.id].slice(-MAX_SKILLS)))
  }

  /** The keys that work the skills list, from the prompt or from the list's own field. True when the key was used. */
  const skillKey = (event: React.KeyboardEvent): boolean => {
    if (menu !== 'skills') return false
    const count = Math.max(shown.length, 1)
    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      event.preventDefault()
      setActive((active + (event.key === 'ArrowDown' ? 1 : count - 1)) % count)
      return true
    }
    if ((event.key === 'Enter' || event.key === 'Tab') && !event.nativeEvent.isComposing && shown[active]) {
      event.preventDefault()
      attach(shown[active])
      return true
    }
    return false
  }

  const send = () => {
    if (!canSend) return
    if (answering) {
      onAnswer(typed)
      setPrompt('')
      return
    }
    onSend({
      // a skill says what to do by itself, so it can be sent with nothing typed; so does a screenshot
      prompt: typed || (attachedSkills.length > 0 ? `Follow the skill "${attachedSkills.map((skill) => skill.name).join('" and "')}".` : ''),
      modelId: chosenModel || undefined,
      images: shownImages.length > 0 ? shownImages : undefined,
      structured: devin ? false : structured,
      toolset: sent.length > 0 ? ALL_TOOLS : undefined,
      autoRun: sent.length > 0 ? autoRun : undefined,
      tools: sent.length > 0 && !everything ? sent.map((choice) => choice.name) : undefined,
      skills: attachedSkills.length > 0 ? attachedSkills.map((skill) => skill.id) : undefined,
    })
    // what was said is in the session now; the box is for the next thing
    setPrompt('')
    setAttached([])
    setImages([])
    setBang(null)
    setMenu(null)
    if (reply) setStructured(false)
  }

  const placeholder = blocked
    ? blocked
    : ready
      ? reply
        ? answering
          ? `Answer ${agent.label}'s question here, or pick one of its options above`
          : busy
            ? `${agent.label} is still working on the last message`
            : `Reply to ${agent.label}: a follow-up, a correction, or the next step`
        : devin
          ? 'Describe the problem for Devin. Paste a screenshot, type ! to attach a skill.'
          : 'Describe the problem. Type ! to attach a skill.'
      : devin
        ? 'Devin is not set up yet'
        : connected && agent
          ? `${agent.label} is not ready yet`
          : 'Connect VS Code to send a prompt'

  const chips = (
    <>
      {!reply &&
        picks.picks.repos.map((repo) => {
          const state = picks.states[repo.name]
          return (
            <Chip
              key={`repo:${repo.name}`}
              icon={state?.busy ? <Spinner size={12} /> : <Icon name="branch" size={12} />}
              tone={state?.problem ? 'warning' : 'plain'}
              title={state?.problem ?? (state?.busy ? 'Pulling the latest…' : `${repo.name} is up to date`)}
              onRemove={() => picks.toggleRepo(repo.name)}
              removeLabel={`Remove ${repo.name}`}
            >
              <span className="truncate">{repo.name}</span>
              <button
                type="button"
                onClick={() => {
                  setBranchesOf(repo.name)
                  setMenu('repos')
                }}
                title={`Change the branch of ${repo.name}`}
                className="flex min-w-0 items-center gap-0.5 rounded-full font-mono text-caption2 font-normal opacity-70 transition-opacity hover:opacity-100"
              >
                <span className="max-w-40 truncate">{repo.branch ?? 'no branch'}</span>
                <Icon name="chevron-down" size={9} className="shrink-0" />
              </button>
            </Chip>
          )
        })}
      {!reply &&
        picks.picks.clusters.map((cluster, index) => (
          <Chip
            key={`cluster:${cluster.context}`}
            icon={<Icon name="cube" size={12} />}
            onRemove={() => picks.toggleCluster(picks.clusterKeys[index])}
            removeLabel={`Remove ${cluster.name}`}
          >
            <span className="truncate">{cluster.name}</span>
          </Chip>
        ))}
      {attachedSkills.map((skill) => (
        <Chip
          key={`skill:${skill.id}`}
          icon={<Icon name="spark" size={12} />}
          tone="accent"
          title={skill.description}
          onRemove={() => setAttached((ids) => ids.filter((id) => id !== skill.id))}
          removeLabel={`Remove the skill ${skill.name}`}
        >
          <span className="truncate">{skill.name}</span>
        </Chip>
      ))}
    </>
  )
  const hasChips = attachedSkills.length > 0 || (!reply && picks.picks.repos.length + picks.picks.clusters.length > 0)
  const modelsLabel = devin ? 'Mode' : 'Model'
  const modelWord = modelName ?? (devin ? '' : 'Automatic')

  return (
    <div ref={root} className="relative z-20">
      <div
        onDrop={onDrop}
        onDragOver={(event) => takesImages && event.preventDefault()}
        className={cx(
          'rounded-xl border border-stroke-light bg-surface transition-shadow duration-200',
          reply ? 'shadow-md' : 'shadow-card focus-within:shadow-md',
        )}
      >
        {hasChips && (
          <div className="flex flex-wrap gap-1.5 px-3 pt-3" aria-label="Picked for this message">
            {chips}
          </div>
        )}
        {shownImages.length > 0 && (
          <div className="flex flex-wrap gap-2 px-3 pt-3" aria-label="Screenshots">
            {shownImages.map((image, index) => (
              <div key={index} className="relative">
                <img src={image.dataUrl} alt={image.name} className="h-14 w-20 rounded-sm border border-stroke-light object-cover" />
                <button
                  type="button"
                  aria-label={`Remove ${image.name}`}
                  onClick={() => setImages(images.filter((_, at) => at !== index))}
                  className="absolute -right-1.5 -top-1.5 flex h-5 w-5 items-center justify-center rounded-full bg-surface text-tertiary shadow-sm hover:text-primary"
                >
                  <Icon name="close" size={11} />
                </button>
              </div>
            ))}
          </div>
        )}

        <label htmlFor="prompt" className="sr-only">
          {reply ? 'Reply' : 'Prompt'}
        </label>
        <textarea
          id="prompt"
          ref={box}
          value={prompt}
          rows={reply ? 1 : 2}
          placeholder={placeholder}
          disabled={!!blocked}
          onPaste={onPaste}
          onChange={(e) => {
            const value = e.target.value
            setPrompt(value)
            const caret = e.target.selectionStart ?? value.length
            const match = BANG.exec(value.slice(0, caret))
            if (match) {
              if (menu !== 'skills') onRefreshSkills()
              setBang({ start: caret - match[1].length - 1, query: match[1] })
              setActive(0)
              setMenu('skills')
            } else if (bang) {
              setBang(null)
              if (menu === 'skills') setMenu(null)
            }
          }}
          onKeyDown={(e) => {
            if (bang && skillKey(e)) return
            // an empty box gives back the last thing attached, as a tag field does
            if (e.key === 'Backspace' && prompt === '' && attached.length > 0) {
              setAttached(attached.slice(0, -1))
              return
            }
            // Enter sends, as in a chat; Shift Enter is a new line. Not while an input method is composing.
            if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
              e.preventDefault()
              send()
            }
          }}
          className={cx(
            'no-focus-ring block w-full resize-none bg-transparent px-4 text-primary outline-none placeholder:text-tertiary',
            // the same size at home and in a session, and the size an answer is read in
            reply ? 'pt-3.5 pb-1.5 text-prose' : 'pt-4 pb-2 text-prose',
          )}
        />

        <div className="relative flex items-center gap-0.5 px-2 pb-2">
          {!reply && (
            <>
              <ToolbarButton
                icon="branch"
                label="Repositories"
                count={picks.picks.repos.length}
                open={menu === 'repos'}
                onClick={() => toggle('repos')}
                title="Pick the repositories for this session"
              />
              <ToolbarButton
                icon="cube"
                label="Clusters"
                count={picks.picks.clusters.length}
                open={menu === 'clusters'}
                onClick={() => toggle('clusters')}
                title="Pick the clusters for this session, or sign in to one"
              />
            </>
          )}
          <ToolbarButton
            icon="spark"
            label="Skills"
            count={attachedSkills.length}
            open={menu === 'skills'}
            onClick={() => toggle('skills')}
            title="Attach a skill. You can also type ! in the box."
          />
          {takesImages && (
            <label
              title="Add screenshots. You can also paste or drop them into the box."
              className="flex h-8 cursor-pointer items-center gap-1.5 rounded-full px-2.5 text-caption font-medium text-secondary transition-colors hover:bg-surface-secondary hover:text-primary"
            >
              <input
                type="file"
                accept="image/*"
                multiple
                className="sr-only"
                aria-label="Add screenshots"
                onChange={(event) => {
                  if (event.target.files) void addImages(event.target.files)
                  event.target.value = ''
                }}
              />
              <Icon name="image" size={15} />
              {shownImages.length > 0 && <span className="rounded-full bg-accent px-1.5 text-caption2 font-semibold leading-4 text-white">{shownImages.length}</span>}
            </label>
          )}

          <div className="ml-auto flex min-w-0 items-center gap-1">
            {!plain && (
              <button
                type="button"
                onClick={() => toggle('agent')}
                aria-haspopup="dialog"
                aria-expanded={menu === 'agent'}
                title="Agent"
                className={cx(
                  'flex h-8 min-w-0 items-center gap-1 rounded-full px-2.5 text-caption transition-colors',
                  menu === 'agent' ? 'bg-surface-secondary text-primary' : 'text-secondary hover:bg-surface-secondary hover:text-primary',
                )}
              >
                {/* the agent's name is never cut short; when the row is tight, the model's is */}
                <span className="shrink-0 font-medium">{agent?.label ?? 'Agent'}</span>
                {modelWord && <span className="hidden min-w-0 max-w-32 truncate text-tertiary sm:inline">{modelWord}</span>}
                {!reply && elsewhere > 0 && <Waiting count={elsewhere} />}
                <Icon name="chevron-down" size={11} className="shrink-0" />
              </button>
            )}
            {sent.length > 0 && !plain && (
              <button
                type="button"
                role="switch"
                aria-checked={autoRun}
                onClick={() => setAutoRun(!autoRun)}
                title={
                  autoRun
                    ? 'Auto-run is on: tool calls run without asking, except the ones that always ask'
                    : 'Auto-run is off: anything that changes something asks you first'
                }
                className={cx(
                  'flex h-8 shrink-0 items-center gap-1 rounded-full px-2.5 text-caption font-medium transition-colors',
                  autoRun ? 'bg-warning-tint text-warning' : 'text-secondary hover:bg-surface-secondary hover:text-primary',
                )}
              >
                <Icon name="bolt" size={14} />
                <span className="hidden sm:inline">Auto-run</span>
              </button>
            )}
            {!plain && (
              <button
                type="button"
                onClick={() => toggle('options')}
                aria-label="Options"
                aria-haspopup="dialog"
                aria-expanded={menu === 'options'}
                title="Options"
                className={cx(
                  'flex h-8 w-8 shrink-0 items-center justify-center rounded-full transition-colors',
                  menu === 'options' ? 'bg-surface-secondary text-primary' : 'text-secondary hover:bg-surface-secondary hover:text-primary',
                )}
              >
                <Icon name="sliders" size={15} />
              </button>
            )}
            {(busy || stoppable) && (
              <button
                type="button"
                onClick={onStop}
                aria-label="Stop"
                title="Stop"
                className="flex h-8 w-8 shrink-0 items-center justify-center rounded-full bg-surface-secondary text-primary transition-all hover:bg-stroke-light active:scale-95"
              >
                <Icon name="stop" size={15} />
              </button>
            )}
            {(!busy || answering) && (
              <button
                type="button"
                onClick={send}
                disabled={!canSend}
                aria-label={answering ? 'Answer' : 'Send'}
                title={waitingOnGit ? 'Waiting for git to finish' : !reply && devin?.problem ? devin.problem : answering ? 'Answer' : 'Send (Enter)'}
                className="flex h-8 w-8 shrink-0 items-center justify-center rounded-full bg-accent text-white shadow-sm transition-all hover:brightness-110 active:scale-95 disabled:bg-surface-secondary disabled:text-tertiary disabled:opacity-100 disabled:shadow-none"
              >
                <Icon name="arrow-up" size={16} strokeWidth={2.2} />
              </button>
            )}
          </div>

          {menu && (
            <Popover
              side={reply ? 'up' : 'down'}
              align={menu === 'agent' || menu === 'options' ? 'right' : 'left'}
              label={MENU_LABEL[menu]}
              wide={menu === 'repos' || menu === 'clusters' || menu === 'skills' || (menu === 'options' && !!devin)}
            >
              {menu === 'repos' && <RepoPicker key={branchesOf ?? ''} workspace={workspace} picks={picks} branchesOf={branchesOf} />}
              {menu === 'clusters' && (
                <ClusterPicker
                  clusters={clusters}
                  checking={checkingClusters}
                  picked={picks.clusterKeys}
                  onToggle={picks.toggleCluster}
                  onPick={picks.pickCluster}
                  onRefresh={onRefreshClusters}
                />
              )}
              {menu === 'skills' && (
                <SkillPicker
                  skills={skills}
                  query={bang ? bang.query : skillQuery}
                  onQuery={
                    bang
                      ? undefined
                      : (query) => {
                          setSkillQuery(query)
                          setActive(0)
                        }
                  }
                  attached={attached}
                  active={active}
                  onActive={setActive}
                  onPick={attach}
                  onKeyDown={skillKey}
                />
              )}
              {menu === 'agent' && (
                <AgentMenu
                  options={agents}
                  agent={agent?.id}
                  onAgent={onAgent}
                  models={models}
                  modelsLabel={modelsLabel}
                  model={chosenModel}
                  onModel={(id) => {
                    if (agent) setModelIds({ ...modelIds, [agent.id]: id })
                    setMenu(null)
                  }}
                />
              )}
              {menu === 'options' && devin && (
                <DevinOptions
                  state={devin.state}
                  picks={picks}
                  workspace={workspace}
                  clusters={clusters}
                  playbooks={devin.playbooks}
                  playbooksError={devin.playbooksError}
                />
              )}
              {menu === 'options' && !devin && (
                <div>
                  {!reply && (
                    <label className="flex cursor-pointer items-start gap-3 border-b border-stroke-light px-3.5 py-3">
                      <input
                        type="checkbox"
                        checked={structured}
                        onChange={(e) => setStructured(e.target.checked)}
                        className="mt-0.5 h-3.5 w-3.5 accent-(--color-neutral)"
                      />
                      <span>
                        <span className="block text-sm font-medium text-primary">JSON answer</span>
                        <span className="block text-caption text-secondary">Ask for a diagnosis and a confidence as JSON, and check that it parses.</span>
                      </span>
                    </label>
                  )}
                  <div className="flex items-center justify-between gap-3 px-3.5 py-3">
                    <span>
                      <span className="block text-sm font-medium text-primary">Tools</span>
                      <span className="block text-caption text-secondary">
                        {choices.length === 0
                          ? 'No tools are on offer right now.'
                          : sent.length === 0
                            ? 'Every tool is switched off.'
                            : everything
                              ? `All ${choices.length} tools are on.`
                              : `${sent.length} of ${choices.length} tools are on.`}
                      </span>
                    </span>
                    {choices.length > 0 && (
                      <Button
                        variant="capsule"
                        size="sm"
                        onClick={() => {
                          setToolsOpen(!toolsOpen)
                          setMenu(null)
                        }}
                      >
                        {toolsOpen ? 'Hide' : 'Choose'}
                      </Button>
                    )}
                  </div>
                  <MenuNote>
                    The model picks what it needs. Looking runs straight away; anything that changes something asks you first.
                    {on.length > MAX_TOOLS && ` A prompt can carry ${MAX_TOOLS} tools, so the last ${on.length - MAX_TOOLS} are left out.`}
                  </MenuNote>
                </div>
              )}
            </Popover>
          )}
        </div>

        {toolsOpen && choices.length > 0 && (
          <div className="border-t border-stroke-light px-3 pb-3">
            <ToolPicker choices={choices} off={off} onChange={setOff} max={MAX_TOOLS} />
          </div>
        )}
      </div>

      {/* what is under the box goes out of sight while a menu is open over it */}
      <div className={cx('transition-opacity', menu && 'pointer-events-none opacity-0')} aria-hidden={menu ? true : undefined}>
        {waitingOnGit && (
          <p className="mt-3 flex items-center justify-center gap-2 text-caption text-tertiary">
            <Spinner size={12} /> Bringing {picks.adding ?? 'the picked repositories'} up to date before the session starts…
          </p>
        )}

        {!reply &&
          picks.picks.repos
            .filter((repo) => picks.states[repo.name]?.problem)
            .map((repo) => (
              <p key={repo.name} className="mt-3 flex items-start gap-2 rounded-lg bg-warning-tint px-3.5 py-2.5 text-caption text-primary">
                <Icon name="warning" size={14} className="mt-px shrink-0 text-warning" />
                <span>
                  <span className="font-medium">{repo.name}</span>: {picks.states[repo.name]?.problem} A session started now reads it as it
                  is on disk.
                </span>
              </p>
            ))}

        {notes}

        {!reply && sent.length > 0 && autoRun && (
          <p className="mt-3 flex items-start gap-2 rounded-lg bg-warning-tint px-3.5 py-2.5 text-caption text-primary">
            <Icon name="bolt" size={14} className="mt-px shrink-0 text-warning" />
            <span>
              Auto-run is on: commands and tool calls run without asking. A command that deletes, discards or pushes, changes a
              cluster, needs administrator rights, sends data out or reads credentials still waits for you, and so does cloning
              from a server this workspace has not used before.
            </span>
          </p>
        )}

        {!reply && samples && !devin && (
          <div className="mt-4 flex flex-wrap items-center justify-center gap-2">
            {SAMPLES.map((sample) => (
              <Button
                key={sample.label}
                variant="capsule"
                size="sm"
                className="bg-surface"
                onClick={() => {
                  setPrompt(sample.prompt)
                  setStructured(sample.structured)
                  box.current?.focus()
                }}
              >
                {sample.label}
              </Button>
            ))}
          </div>
        )}
      </div>
    </div>
  )
}
