import { useEffect, useLayoutEffect, useRef, useState, type ClipboardEvent, type ReactNode } from 'react'
import { cx } from '../../lib/cx'
import type { DevinOptionsState } from '../../hooks/useDevinOptions'
import { clusterKey, type PicksState } from '../../hooks/usePicks'
import type { ProjectsState } from '../../hooks/useProjects'
import { useStored } from '../../hooks/useStored'
import { MAX_PICTURES, readPicture, rereadPicture, toSend, type Picture, type Read } from '../../lib/pictures'
import type { Playbook } from '../../types/devin'
import type { AgentInfo, ClusterStatus, ImageUpload, Project, ProjectDraft, PromptRequest, Skill, Skills, Toolset, WorkspaceStatus } from '../../types/triage'
import type { AgentOption } from '../../hooks/useAgent'
import { DevinOptions } from '../devin/DevinOptions'
import { ToolPicker } from '../ToolPicker'
import { Button } from '../ui/Button'
import { Icon } from '../ui/Icons'
import { AgentMenu, Waiting } from './AgentMenu'
import { ClusterPicker } from './ClusterPicker'
import { Chip, MenuNote, Popover, Spinner, ToolbarButton } from './parts'
import { holdsProject, ProjectPicker, projectClusterKey } from './ProjectPicker'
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
/** The id of the agent that is not in VS Code: it is sent a picture as it is, and keeps it itself. */
const DEVIN = 'devin'
/** How long the box stays ready for a drop after the last sign that something is dragged over the page. */
const DRAG_QUIET_MS = 500

/**
 * What the box hands over when the person sends: the same for every agent. Its `images` are the
 * pictures dropped, pasted or picked into the box.
 */
export type Composed = Omit<PromptRequest, 'agent' | 'conversation' | 'repos' | 'clusters'>

/**
 * The pictures on the clipboard that are meant as pictures. Text copied from a spreadsheet or a
 * document comes with a picture of itself: that is pasted as the text it is.
 */
function picturesIn(clipboard: DataTransfer | null): File[] {
  if (!clipboard || clipboard.types.includes('text/plain')) return []
  return Array.from(clipboard.files).filter((file) => file.type.startsWith('image/'))
}

/** Whether what is being dragged over the page is files, as opposed to text or a link. */
function carriesFiles(event: DragEvent): boolean {
  return Array.from(event.dataTransfer?.types ?? []).includes('Files')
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

type Menu = 'project' | 'repos' | 'clusters' | 'skills' | 'agent' | 'options'

const MENU_LABEL: Record<Menu, string> = {
  project: 'Projects',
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
  /** set while that agent is Devin and a session is being started: its options take the place of the tools under Options */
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
  /** why the agent cannot take a message at all, in the words the page says it elsewhere */
  unready?: string
  /** text to put into the box, and pictures when a message that had some could not be sent; a new id replaces what is in it */
  seed?: { id: number; text: string; images?: ImageUpload[] }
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
  /** the saved projects; given to the home box, where a session's picks are made */
  projects?: ProjectsState
}

/** "a", "a and b", "a, b and c" */
const named = (names: string[]): string => (names.length < 2 ? (names[0] ?? '') : `${names.slice(0, -1).join(', ')} and ${names[names.length - 1]}`)

/** What git is still doing to the picked repositories, as a sentence. */
function gitWork(picks: PicksState): string {
  const updating = picks.picks.repos.map((repo) => repo.name).filter((name) => picks.states[name]?.busy)
  if (updating.length > 0) return `Git is still updating ${named(updating)}.`
  return picks.adding ? 'A repository is still being added.' : 'Git is still working.'
}

/**
 * The one place the person talks to the agent from. On the home page it starts a session: what
 * to look at is picked from its toolbar (repositories with their branches, clusters, skills) and
 * shown as chips above the text. Inside a session it is the reply box.
 *
 * Pictures go with a message to any agent: dropped anywhere on the page, pasted, or picked with
 * the picture button. Only one box is on the page at a time, so the page's drops are this box's.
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
  unready,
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
  projects,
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
  const [images, setImages] = useState<Picture[]>([])
  /** why a file was not taken, in words; gone with the next change to the pictures */
  const [refusal, setRefusal] = useState<string | null>(null)
  /** files are being dragged over the page */
  const [dragging, setDragging] = useState(false)
  /** what loading a project could not do, in words; gone when the person dismisses it or loads another */
  const [projectNotes, setProjectNotes] = useState<string[]>([])
  const root = useRef<HTMLDivElement>(null)
  const box = useRef<HTMLTextAreaElement>(null)
  // Devin is sent a picture as it is; an agent in VS Code gets one a model can take
  const toDevin = !!devin || agent?.id === DEVIN
  // an answer to a question the model asked is text only
  const takesImages = !(busy && !!onAnswer)

  // how many pictures the box holds, counted as they are taken: two drops can be read at the same time
  const held = useRef(0)
  held.current = images.length

  /** Takes what was read into the box, and says in words what was left out and why. */
  const take = (read: Read[]) => {
    const refused = read.flatMap((one) => ('refused' in one ? [one.refused] : []))
    const pictures = read.flatMap((one) => ('picture' in one ? [one.picture] : []))
    const room = Math.max(0, MAX_PICTURES - held.current)
    const over = pictures.length - room
    if (over > 0) refused.push(`A message takes ${MAX_PICTURES} pictures at most. ${over === 1 ? 'The last one was' : `The last ${over} were`} left out.`)
    const taken = pictures.slice(0, room)
    held.current += taken.length
    if (taken.length > 0) setImages((current) => [...current, ...taken].slice(0, MAX_PICTURES))
    setRefusal(refused.length > 0 ? refused.join(' ') : null)
  }

  const addImages = async (files: FileList | File[]) => {
    const list = Array.from(files)
    if (list.length === 0) return
    if (!takesImages) {
      setRefusal('An answer to the question is text only. Attach pictures to your next message.')
      return
    }
    take(await Promise.all(list.map((file, index) => readPicture(file, file.name || `pasted-${index + 1}.png`, toDevin))))
    box.current?.focus({ preventScroll: true })
  }
  // the page's drops and pastes are handed to the box as it is now, not as it was when it was first shown
  const latest = useRef({ addImages, takesImages })
  latest.current = { addImages, takesImages }

  // what was asked before, put back to start again from
  const seedId = seed?.id
  useEffect(() => {
    if (seed) {
      setPrompt(seed.text)
      setImages([])
      setRefusal(null)
      const again = seed.images ?? []
      if (again.length > 0) void Promise.all(again.map((image) => rereadPicture(image, toDevin))).then(take)
      box.current?.focus({ preventScroll: true })
      onSeeded?.()
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [seedId])

  // an animation too large for a model was taken for Devin: another agent cannot be sent it
  useEffect(() => {
    if (toDevin || !images.some((image) => image.devinOnly)) return
    const left = images.filter((image) => image.devinOnly).map((image) => image.name)
    setImages(images.filter((image) => !image.devinOnly))
    setRefusal(`${left.join(', ')} ${left.length === 1 ? 'is a GIF' : 'are GIFs'} over 3.5 MB, which only Devin takes. ${left.length === 1 ? 'It was' : 'They were'} taken out.`)
  }, [toDevin, images])

  const onPaste = (event: ClipboardEvent) => {
    const files = picturesIn(event.clipboardData)
    if (files.length > 0) {
      event.preventDefault()
      void addImages(files)
    }
  }

  // A file can be dropped anywhere on the page, and a drop that misses the box must never make the
  // browser leave the app to show the file. So the window is listened to while the box is there.
  useEffect(() => {
    let quiet: number | undefined
    const settle = () => {
      window.clearTimeout(quiet)
      setDragging(false)
    }
    const onDragOver = (event: DragEvent) => {
      if (!carriesFiles(event)) return
      event.preventDefault()
      if (event.dataTransfer) event.dataTransfer.dropEffect = latest.current.takesImages ? 'copy' : 'none'
      setDragging(true)
      // browsers do not all say when a drag has left the window, but all of them stop sending this
      window.clearTimeout(quiet)
      quiet = window.setTimeout(() => setDragging(false), DRAG_QUIET_MS)
    }
    const onDragLeave = (event: DragEvent) => {
      const outside = event.clientX <= 0 || event.clientY <= 0 || event.clientX >= window.innerWidth || event.clientY >= window.innerHeight
      if (event.relatedTarget === null && outside) settle()
    }
    const onDrop = (event: DragEvent) => {
      if (!carriesFiles(event)) return
      event.preventDefault()
      settle()
      if (event.dataTransfer) void latest.current.addImages(event.dataTransfer.files)
    }
    // a picture pasted while the cursor is not in the box still belongs to the message
    const onPasteAnywhere = (event: globalThis.ClipboardEvent) => {
      if (event.defaultPrevented) return
      const target = event.target as HTMLElement | null
      if (target && (target.isContentEditable || target.tagName === 'INPUT' || target.tagName === 'TEXTAREA')) return
      const files = picturesIn(event.clipboardData)
      if (files.length > 0) {
        event.preventDefault()
        void latest.current.addImages(files)
      }
    }
    window.addEventListener('dragover', onDragOver)
    window.addEventListener('dragleave', onDragLeave)
    window.addEventListener('drop', onDrop)
    window.addEventListener('paste', onPasteAnywhere)
    return () => {
      window.clearTimeout(quiet)
      window.removeEventListener('dragover', onDragOver)
      window.removeEventListener('dragleave', onDragLeave)
      window.removeEventListener('drop', onDrop)
      window.removeEventListener('paste', onPasteAnywhere)
    }
  }, [])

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
  /**
   * Why the message cannot go right now, in words the person can act on. The arrow never refuses
   * in silence: a click on it while it is grey, or Enter, says this in the box.
   */
  const whyNot: string | null = canSend
    ? null
    : blocked
      ? blocked
      : !ready
        ? (unready ?? (devin ? 'Devin is not set up yet.' : connected && agent ? `${agent.label} is not ready yet.` : 'VS Code is not connected yet, so there is nobody to send this to.'))
        : busy && !answering
          ? `${agent.label} is still working on the last message. Stop it or wait for it, then send.`
          : waitingOnGit
            ? `${gitWork(picks)} This can go as soon as it is done.`
            : devin?.problem && !reply
              ? devin.problem
              : answering
                ? 'Type your answer first, or pick one of the options above.'
                : reply
                  ? 'Write a message first.'
                  : picks.picks.repos.length + picks.picks.clusters.length > 0
                    ? 'Describe the problem first. What you picked goes with it.'
                    : 'Describe the problem first.'
  /** the person tried to send while it could not go: the reason stays in the box until it can */
  const [asked, setAsked] = useState(false)
  useEffect(() => {
    if (canSend) setAsked(false)
  }, [canSend])
  // the question was about that box: another agent or another session starts without it
  useEffect(() => setAsked(false), [mode, agent?.id])

  // what the box holds, as a project would save it: repositories or clusters make a project worth saving
  const draft: ProjectDraft | null =
    !reply && picks.picks.repos.length + picks.picks.clusters.length > 0
      ? {
          name: '',
          repos: picks.picks.repos.map((repo) => ({
            name: repo.name,
            branch: repo.branch,
            origin: workspace?.repos.find((candidate) => candidate.name === repo.name)?.origin,
          })),
          clusters: picks.picks.clusters.map((cluster, index) => ({
            server: clusters?.clusters.find((candidate) => clusterKey(candidate) === picks.clusterKeys[index])?.server,
            context: cluster.context,
            name: cluster.name,
          })),
          skills: attachedSkills.map((skill) => skill.id),
          agent: agent?.id,
        }
      : null
  const project = projects?.active ?? null
  const projectChanged = !!project && (!draft || !holdsProject(project, draft))

  /** Puts everything a project holds into the box, in place of what was there. */
  const loadProject = async (chosen: Project) => {
    setMenu(null)
    projects?.setActive(chosen.id)
    const notes: string[] = []
    const skillIds = chosen.skills.filter((id) => known.some((skill) => skill.id === id))
    if (skillIds.length < chosen.skills.length) {
      const gone = chosen.skills.filter((id) => !skillIds.includes(id))
      notes.push(`The skill${gone.length === 1 ? '' : 's'} ${gone.join(', ')} ${gone.length === 1 ? 'is' : 'are'} not on this Mac any more.`)
    }
    setAttached(skillIds)
    if (chosen.agent && chosen.agent !== agent?.id) {
      if (agents.some((option) => option.id === chosen.agent)) onAgent(chosen.agent)
      else notes.push(`The project was saved with an agent this app does not offer now (${chosen.agent}).`)
    }
    const signedIn = new Set((clusters?.clusters ?? []).map(clusterKey))
    const away = chosen.clusters.filter((cluster) => !signedIn.has(projectClusterKey(cluster)))
    if (away.length > 0) {
      notes.push(
        `${away.map((cluster) => cluster.name).join(', ')} ${away.length === 1 ? 'has' : 'have'} no login on this Mac. Sign in from Clusters and ${away.length === 1 ? 'it is' : 'they are'} picked.`,
      )
    }
    setProjectNotes(notes)
    const git = await picks.pickAll(chosen.repos, chosen.clusters.map(projectClusterKey))
    if (git.length > 0) setProjectNotes((current) => [...current, ...git])
  }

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
    // projects are files too: one saved from another window should be listed
    if (next === 'project') void projects?.refresh()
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
    if (!canSend) {
      // say why, and put the cursor where the missing words go
      setAsked(true)
      if (!blocked) box.current?.focus()
      return
    }
    if (answering) {
      onAnswer(typed)
      setPrompt('')
      return
    }
    const pictures = shownImages.map((image) => toSend(image, toDevin))
    const these = pictures.length === 1 ? 'picture' : 'pictures'
    onSend({
      // a skill says what to do by itself, so it can be sent with nothing typed; so does a picture.
      // A session with Devin may start from pictures alone; everywhere else a message needs words.
      prompt:
        typed ||
        (attachedSkills.length > 0
          ? `Follow the skill "${attachedSkills.map((skill) => skill.name).join('" and "')}".`
          : pictures.length === 0 || (toDevin && !reply)
            ? ''
            : toDevin
              ? `See the attached ${these}.`
              : `Look at the attached ${these}.`),
      modelId: chosenModel || undefined,
      images: pictures.length > 0 ? pictures : undefined,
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
    setRefusal(null)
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
          ? 'Describe the problem for Devin. Drop or paste a picture, type ! to attach a skill.'
          : 'Describe the problem. Drop or paste a picture, type ! to attach a skill.'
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
        data-dropping={dragging && takesImages ? true : undefined}
        className={cx(
          'relative rounded-xl border bg-surface transition-shadow duration-200',
          dragging && takesImages ? 'border-accent ring-2 ring-accent/30' : 'border-stroke-light',
          reply ? 'shadow-md' : 'shadow-card focus-within:shadow-md',
        )}
      >
        {dragging && (
          <div
            role="status"
            className="pointer-events-none absolute inset-0 z-10 flex items-center justify-center gap-2 rounded-xl bg-surface/90 px-4 text-center text-footnote font-medium text-primary"
          >
            <Icon name="image" size={16} className={cx('shrink-0', takesImages ? 'text-accent' : 'text-tertiary')} />
            {takesImages ? 'Drop pictures to attach' : 'An answer is text only. Attach pictures to your next message.'}
          </div>
        )}
        {hasChips && (
          <div className="flex flex-wrap gap-1.5 px-3 pt-3" aria-label="Picked for this message">
            {chips}
          </div>
        )}
        {shownImages.length > 0 && (
          <ul className="flex flex-wrap gap-2 px-3 pt-3" aria-label="Pictures attached to this message">
            {shownImages.map((image, index) => (
              <li key={index} className="relative">
                <img
                  src={image.dataUrl}
                  alt={image.name}
                  title={image.name}
                  draggable={false}
                  className="h-14 w-20 rounded-sm border border-stroke-light bg-surface-secondary object-cover"
                />
                <button
                  type="button"
                  aria-label={`Remove ${image.name}`}
                  title="Remove"
                  onClick={() => {
                    setImages(images.filter((_, at) => at !== index))
                    setRefusal(null)
                  }}
                  className="absolute -right-1.5 -top-1.5 flex h-5 w-5 items-center justify-center rounded-full border border-stroke-light bg-surface text-secondary shadow-sm hover:text-primary"
                >
                  <Icon name="close" size={11} />
                </button>
              </li>
            ))}
          </ul>
        )}
        {refusal && (
          <p role="alert" className="flex items-start gap-1.5 px-4 pt-2.5 text-caption text-secondary">
            <Icon name="warning" size={13} className="mt-px shrink-0 text-warning" />
            <span>{refusal}</span>
          </p>
        )}
        {asked && whyNot && (
          <p role="alert" data-why-not className="flex items-start gap-1.5 px-4 pt-2.5 text-caption text-primary">
            <Icon name="info" size={13} className="mt-px shrink-0 text-accent" />
            <span>{whyNot}</span>
          </p>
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
              {projects && (
                <ToolbarButton
                  icon="folder"
                  label={project?.name ?? 'Project'}
                  dot={projectChanged}
                  open={menu === 'project'}
                  onClick={() => toggle('project')}
                  title={
                    project
                      ? projectChanged
                        ? `The picks differ from the project ${project.name}. Open to update it or save a new one.`
                        : `The project ${project.name} is loaded`
                      : 'Load a saved set of repositories, clusters and skills, or save what is picked as one'
                  }
                />
              )}
              <ToolbarButton
                icon="branch"
                label="Repositories"
                compact={!!project}
                count={picks.picks.repos.length}
                open={menu === 'repos'}
                onClick={() => toggle('repos')}
                title="Pick the repositories for this session"
              />
              <ToolbarButton
                icon="cube"
                label="Clusters"
                compact={!!project}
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
                compact={!!project}
            count={attachedSkills.length}
            open={menu === 'skills'}
            onClick={() => toggle('skills')}
            title="Attach a skill. You can also type ! in the box."
          />
          {takesImages && (
            <label
              title={
                toDevin
                  ? 'Add pictures. You can also drop them anywhere on the page, or paste them. They are uploaded to Devin.'
                  : 'Add pictures. You can also drop them anywhere on the page, or paste them. They are saved in the triage folder under uploads, and the agent is told where.'
              }
              className="flex h-8 cursor-pointer items-center gap-1.5 rounded-full px-2.5 text-caption font-medium text-secondary transition-colors focus-within:bg-surface-secondary hover:bg-surface-secondary hover:text-primary"
            >
              <input
                type="file"
                accept="image/png,image/jpeg,image/gif,image/webp"
                multiple
                className="sr-only"
                aria-label="Add pictures"
                disabled={!!blocked}
                onChange={(event) => {
                  if (event.target.files) void addImages(event.target.files)
                  event.target.value = ''
                }}
              />
              <Icon name="image" size={15} />
              {/* named where there is room for it: at home the repositories and clusters are in this row too */}
              {reply && <span className="hidden sm:inline">Pictures</span>}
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
                // never disabled: a button that cannot be clicked cannot say why. Grey means "not yet",
                // and a click on it answers with the reason.
                aria-disabled={!canSend}
                aria-label={answering ? 'Answer' : 'Send'}
                title={whyNot ?? (answering ? 'Answer' : 'Send (Enter)')}
                className={cx(
                  'flex h-8 w-8 shrink-0 items-center justify-center rounded-full transition-all active:scale-95',
                  canSend ? 'bg-accent text-white shadow-sm hover:brightness-110' : 'bg-surface-secondary text-tertiary hover:text-secondary',
                )}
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
              wide={menu === 'project' || menu === 'repos' || menu === 'clusters' || menu === 'skills' || (menu === 'options' && !!devin)}
            >
              {menu === 'project' && projects && (
                <ProjectPicker
                  projects={projects}
                  current={draft}
                  agentName={(id) => agents.find((option) => option.id === id)?.label}
                  onLoad={(chosen) => void loadProject(chosen)}
                />
              )}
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

        {!reply && projectNotes.length > 0 && (
          <div className="mt-3 flex items-start gap-2 rounded-lg bg-warning-tint px-3.5 py-2.5 text-caption text-primary" role="status">
            <Icon name="folder" size={14} className="mt-px shrink-0 text-warning" />
            <span className="min-w-0 flex-1">
              {projectNotes.map((line) => (
                <span key={line} className="block">
                  {line}
                </span>
              ))}
            </span>
            <button type="button" onClick={() => setProjectNotes([])} aria-label="Dismiss" className="shrink-0 text-secondary hover:text-primary">
              <Icon name="close" size={12} />
            </button>
          </div>
        )}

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
