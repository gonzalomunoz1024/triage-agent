import { useEffect, useRef, useState } from 'react'
import { cx } from '../lib/cx'
import { useStored } from '../hooks/useStored'
import type { AgentInfo, PromptRequest, Toolset } from '../types/triage'
import { ToolPicker } from './ToolPicker'
import { Button } from './ui/Button'
import { Card } from './ui/Card'
import { Icon } from './ui/Icons'

/** The backend refuses more: the models do not accept a longer tool list. */
const MAX_TOOLS = 120
/** The toolset that carries every tool. The model picks from it; the person does not have to. */
const ALL_TOOLS = 'all'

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

interface Props {
  /** VS Code is connected */
  connected: boolean
  /** the agent the prompt goes to; absent until the backend has answered once */
  agent: AgentInfo | undefined
  toolsets: Toolset[]
  /** the session this box belongs to is still answering */
  busy: boolean
  /** home starts a session and offers samples; reply carries one on and stays small */
  mode: 'home' | 'reply'
  /** the model asked the person something and waits: what is typed here is the answer */
  onAnswer?: (text: string) => void
  onSend: (request: Omit<PromptRequest, 'agent' | 'conversation'>) => void
  onStop: () => void
}

function Toggle({ checked, onChange, label }: { checked: boolean; onChange: (next: boolean) => void; label: string }) {
  return (
    <label className="flex cursor-pointer select-none items-center gap-2 text-caption text-secondary">
      <input type="checkbox" checked={checked} onChange={(e) => onChange(e.target.checked)} className="h-3.5 w-3.5 accent-(--color-neutral)" />
      {label}
    </label>
  )
}

export function PromptComposer({ connected, agent, toolsets, busy, mode, onAnswer, onSend, onStop }: Props) {
  const reply = mode === 'reply'
  const [prompt, setPrompt] = useState('')
  const box = useRef<HTMLTextAreaElement>(null)
  // a new session, or a session just opened, starts with the cursor where the typing goes
  useEffect(() => box.current?.focus({ preventScroll: true }), [mode])
  // each agent has its own models, so each keeps its own choice
  const [modelIds, setModelIds] = useState<Record<string, string>>({})
  const [structured, setStructured] = useState(false)
  const [autoRun, setAutoRun] = useStored('triage-auto-run', false)
  // only what the person switched off is remembered, so a tool that appears later starts on
  const [off, setOff] = useStored<string[]>('triage-tools-off', [])
  const [pickerOpen, setPickerOpen] = useState(false)

  const ready = !!agent?.available
  const models = agent?.models ?? []
  const modelId = agent ? (modelIds[agent.id] ?? '') : ''
  // a model that disappeared (VS Code reloaded, policy changed) falls back to automatic
  const chosenModel = models.some((model) => model.id === modelId) ? modelId : ''
  const answering = busy && !!onAnswer
  const canSend = ready && (!busy || answering) && prompt.trim().length > 0

  const choices = toolsets.find((candidate) => candidate.id === ALL_TOOLS)?.choices ?? []
  const on = choices.filter((choice) => !off.includes(choice.name))
  // the list arrives most useful first, so what does not fit is the tail of VS Code's own tools
  const sent = on.slice(0, MAX_TOOLS)
  const everything = sent.length === choices.length

  const send = () => {
    if (!canSend) return
    if (answering) {
      onAnswer(prompt.trim())
      setPrompt('')
      return
    }
    onSend({
      prompt: prompt.trim(),
      modelId: chosenModel || undefined,
      structured,
      toolset: sent.length > 0 ? ALL_TOOLS : undefined,
      autoRun: sent.length > 0 ? autoRun : undefined,
      tools: sent.length > 0 && !everything ? sent.map((choice) => choice.name) : undefined,
    })
    // what was said is in the session now; the box is for the next thing
    setPrompt('')
    if (reply) setStructured(false)
  }

  return (
    <Card className={cx(reply && 'shadow-lg')}>
      <label htmlFor="prompt" className="sr-only">
        {reply ? 'Reply' : 'Prompt'}
      </label>
      <textarea
        id="prompt"
        ref={box}
        value={prompt}
        onChange={(e) => setPrompt(e.target.value)}
        onKeyDown={(e) => {
          // Enter sends, as in a chat; Shift Enter is a new line. Not while an input method is composing.
          if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
            e.preventDefault()
            send()
          }
        }}
        rows={reply ? 2 : 4}
        placeholder={
          ready
            ? reply
              ? answering
                ? `Answer ${agent.label}'s question here, or pick one of its options above`
                : busy
                  ? `${agent.label} is still working on the last message`
                  : `Reply to ${agent.label}: a follow-up, a correction, or the next step`
              : `Ask ${agent.label} something, or pick a sample below`
            : connected && agent
              ? `${agent.label} is not ready yet`
              : 'Connect VS Code to send a prompt'
        }
        className="no-focus-ring w-full resize-y rounded-md border border-stroke-light bg-surface-tertiary p-3 text-sm text-primary outline-none transition-colors placeholder:text-tertiary focus:border-accent"
      />

      {!reply && (
        <div className="mt-2 flex flex-wrap items-center gap-2">
          <span className="text-caption text-tertiary">Samples:</span>
          {SAMPLES.map((sample) => (
            <Button
              key={sample.label}
              variant="capsule"
              size="sm"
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

      <div className={cx('flex flex-wrap items-center gap-x-5 gap-y-3', reply ? 'mt-3' : 'mt-4 border-t border-stroke-light pt-4')}>
        <label className="flex items-center gap-2 text-caption text-secondary">
          Model
          <select
            value={chosenModel}
            onChange={(e) => agent && setModelIds({ ...modelIds, [agent.id]: e.target.value })}
            disabled={!ready}
            className="max-w-52 rounded-sm border border-stroke-light bg-surface px-2 py-1 text-caption text-primary"
          >
            <option value="">Automatic</option>
            {models.map((model) => (
              <option key={model.id} value={model.id}>
                {model.name}
              </option>
            ))}
          </select>
        </label>
        {!reply && <Toggle checked={structured} onChange={setStructured} label="JSON answer" />}
        {sent.length > 0 && <Toggle checked={autoRun} onChange={setAutoRun} label="Auto-run" />}
        {reply && choices.length > 0 && (
          <button
            onClick={() => setPickerOpen(!pickerOpen)}
            aria-expanded={pickerOpen}
            className="flex items-center gap-1.5 text-caption text-secondary hover:text-primary"
          >
            <Icon name="wrench" size={12} />
            {sent.length === choices.length ? `All ${choices.length} tools` : `${sent.length} of ${choices.length} tools`}
          </button>
        )}

        <div className="ml-auto flex items-center gap-3">
          <span className="hidden text-caption text-tertiary sm:inline">Enter to send</span>
          {busy ? (
            <>
              <Button variant="secondary" onClick={onStop}>
                <Icon name="stop" size={14} />
                Stop
              </Button>
              {answering && (
                <Button variant="primary" onClick={send} disabled={!canSend}>
                  Answer
                  <Icon name="arrow-right" size={14} />
                </Button>
              )}
            </>
          ) : (
            <Button variant="primary" onClick={send} disabled={!canSend}>
              Send
              <Icon name="arrow-right" size={14} />
            </Button>
          )}
        </div>
      </div>

      {!reply && choices.length > 0 && (
        <p className="mt-3 flex items-start gap-2 text-caption text-tertiary">
          <Icon name="wrench" size={13} className="mt-0.5 shrink-0" />
          <span>
            {sent.length === 0
              ? 'Every tool is switched off, so the model can only answer from what you type.'
              : everything
                ? `All ${choices.length} tools are on and the model picks what it needs. Looking runs straight away; anything that changes something asks you first.`
                : `${sent.length} of ${choices.length} tools are on and the model picks from those.`}
            {on.length > MAX_TOOLS && ` A prompt can carry ${MAX_TOOLS} tools, so the last ${on.length - MAX_TOOLS} are left out.`}{' '}
            <button
              onClick={() => setPickerOpen(!pickerOpen)}
              aria-expanded={pickerOpen}
              className="text-secondary underline underline-offset-2 hover:text-primary"
            >
              {pickerOpen ? 'Hide the tools' : 'Show the tools'}
            </button>
          </span>
        </p>
      )}

      {!reply && sent.length > 0 && autoRun && (
        <p className="mt-3 flex items-start gap-2 rounded-md bg-warning-tint p-3 text-caption text-primary">
          <Icon name="warning" size={14} className="mt-px shrink-0 text-warning" />
          <span>
            Auto-run is on: commands and tool calls run without asking. A command that deletes, discards or pushes, changes
            a cluster, needs administrator rights, sends data out or reads credentials still waits for you, and so does
            cloning from a server this workspace has not used before.
          </span>
        </p>
      )}

      {pickerOpen && choices.length > 0 && <ToolPicker choices={choices} off={off} onChange={setOff} max={MAX_TOOLS} />}
    </Card>
  )
}
