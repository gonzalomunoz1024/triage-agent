import { useState } from 'react'
import { useStored } from '../hooks/useStored'
import type { BridgeStatus, ClusterStatus, PromptRequest, Toolset } from '../types/triage'
import { isOn, ToolPicker } from './ToolPicker'
import { Button } from './ui/Button'
import { Card } from './ui/Card'
import { Icon } from './ui/Icons'

/** The backend refuses more; models also work worse with a very long tool list. */
const MAX_TOOLS = 64

interface Sample {
  label: string
  prompt: string
  structured: boolean
  /** id of the toolset to offer, or '' for none */
  toolset: string
}

/** One sample per check, so each check is a single click plus Send. */
const SAMPLES: Sample[] = [
  {
    label: 'Say hello',
    prompt: 'Reply with one short sentence confirming you received this from the Triage Agent app.',
    structured: false,
    toolset: '',
  },
  {
    label: 'Structured diagnosis',
    prompt:
      "A checkout pod restarts every few minutes. Its log ends with 'java.net.ConnectException: Connection refused: pricing-service:8080'. What is the most likely cause?",
    structured: true,
    toolset: '',
  },
  {
    label: 'Use the log tool',
    prompt:
      'The pod checkout-7d9f8b6c5-x2x7q in namespace demo is failing its readiness probe. Fetch its logs with get_pod_logs, then tell me the most likely cause.',
    structured: true,
    toolset: 'sample',
  },
  {
    label: 'Check my project with oc',
    prompt:
      'Look at the pods in my current OpenShift project. If any are not Running and Ready, check their events and logs and tell me the most likely cause. If everything is healthy, say so.',
    structured: false,
    toolset: 'oc',
  },
  {
    label: 'Look at this repository',
    prompt:
      'Look at the repository in the current folder: which branch is checked out, what are the last three commits, and are there uncommitted changes? Answer in a few short lines.',
    structured: false,
    toolset: 'vscode',
  },
]

interface Props {
  status: BridgeStatus | null
  toolsets: Toolset[]
  clusters: ClusterStatus | null
  busy: boolean
  onSend: (request: PromptRequest) => void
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

export function PromptComposer({ status, toolsets, clusters, busy, onSend, onStop }: Props) {
  const [prompt, setPrompt] = useState('')
  const [modelId, setModelId] = useState('')
  const [structured, setStructured] = useState(false)
  const [toolset, setToolset] = useState('')
  const [autoRun, setAutoRun] = useStored('triage-auto-run', false)
  const [picked, setPicked] = useStored<string[] | null>('triage-vscode-tools', null)
  const [pickerOpen, setPickerOpen] = useState(false)

  const connected = !!status?.connected
  const models = status?.models ?? []
  // a model that disappeared (VS Code reloaded, policy changed) falls back to automatic
  const chosenModel = models.some((model) => model.id === modelId) ? modelId : ''
  const canSend = connected && !busy && prompt.trim().length > 0
  // a toolset the backend no longer lists falls back to none
  const chosenToolset = toolsets.find((candidate) => candidate.id === toolset)
  const ocNotReady = chosenToolset?.id === 'oc' && clusters != null && (!clusters.ocAvailable || clusters.contexts.length === 0)

  const choices = chosenToolset?.choices ?? null
  // a stored choice may name tools this VS Code no longer has
  const offered = choices?.filter((choice) => isOn(choice, picked)) ?? []
  const toolsOk = !choices || (offered.length > 0 && offered.length <= MAX_TOOLS)
  const samples = SAMPLES.filter((sample) => !sample.toolset || toolsets.some((candidate) => candidate.id === sample.toolset))

  const send = () => {
    if (!canSend || !toolsOk) return
    onSend({
      prompt: prompt.trim(),
      modelId: chosenModel || undefined,
      structured,
      toolset: chosenToolset?.id,
      autoRun: chosenToolset?.approvals ? autoRun : undefined,
      tools: choices && picked ? offered.map((choice) => choice.name) : undefined,
    })
  }

  return (
    <Card>
      <label htmlFor="prompt" className="sr-only">
        Prompt
      </label>
      <textarea
        id="prompt"
        value={prompt}
        onChange={(e) => setPrompt(e.target.value)}
        onKeyDown={(e) => {
          if (e.key === 'Enter' && (e.metaKey || e.ctrlKey)) send()
        }}
        rows={4}
        placeholder={connected ? 'Ask Copilot something, or pick a sample below' : 'Connect VS Code to send a prompt'}
        className="no-focus-ring w-full resize-y rounded-md border border-stroke-light bg-surface-tertiary p-3 text-sm text-primary outline-none transition-colors placeholder:text-tertiary focus:border-accent"
      />

      <div className="mt-2 flex flex-wrap items-center gap-2">
        <span className="text-caption text-tertiary">Samples:</span>
        {samples.map((sample) => (
          <Button
            key={sample.label}
            variant="capsule"
            size="sm"
            onClick={() => {
              setPrompt(sample.prompt)
              setStructured(sample.structured)
              setToolset(sample.toolset)
            }}
          >
            {sample.label}
          </Button>
        ))}
      </div>

      <div className="mt-4 flex flex-wrap items-center gap-x-5 gap-y-3 border-t border-stroke-light pt-4">
        <label className="flex items-center gap-2 text-caption text-secondary">
          Model
          <select
            value={chosenModel}
            onChange={(e) => setModelId(e.target.value)}
            disabled={!connected}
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
        <label className="flex items-center gap-2 text-caption text-secondary">
          Tools
          <select
            value={chosenToolset?.id ?? ''}
            onChange={(e) => setToolset(e.target.value)}
            className="max-w-64 rounded-sm border border-stroke-light bg-surface px-2 py-1 text-caption text-primary"
          >
            <option value="">None</option>
            {toolsets.map((candidate) => (
              <option key={candidate.id} value={candidate.id}>
                {candidate.label}
              </option>
            ))}
          </select>
        </label>
        <Toggle checked={structured} onChange={setStructured} label="JSON answer" />
        {chosenToolset?.approvals && <Toggle checked={autoRun} onChange={setAutoRun} label="Auto-run" />}

        <div className="ml-auto flex items-center gap-3">
          <span className="hidden text-caption text-tertiary sm:inline">⌘ Enter</span>
          {busy ? (
            <Button variant="secondary" onClick={onStop}>
              <Icon name="stop" size={14} />
              Stop
            </Button>
          ) : (
            <Button variant="primary" onClick={send} disabled={!canSend || !toolsOk}>
              Send
              <Icon name="arrow-right" size={14} />
            </Button>
          )}
        </div>
      </div>

      {chosenToolset && (
        <p className="mt-3 flex items-start gap-2 text-caption text-tertiary">
          <Icon name={ocNotReady ? 'warning' : 'wrench'} size={13} className={ocNotReady ? 'mt-0.5 shrink-0 text-warning' : 'mt-0.5 shrink-0'} />
          <span>
            {ocNotReady ? (clusters?.problem ?? 'oc is not ready on this Mac.') : chosenToolset.description}
            {choices && (
              <>
                {' '}
                <button
                  onClick={() => setPickerOpen(!pickerOpen)}
                  aria-expanded={pickerOpen}
                  className="text-secondary underline underline-offset-2 hover:text-primary"
                >
                  {pickerOpen ? 'Hide the tools' : `Choose tools (${offered.length} of ${choices.length} on)`}
                </button>
              </>
            )}
          </span>
        </p>
      )}

      {chosenToolset?.approvals && autoRun && (
        <p className="mt-3 flex items-start gap-2 rounded-md bg-warning-tint p-3 text-caption text-primary">
          <Icon name="warning" size={14} className="mt-px shrink-0 text-warning" />
          <span>
            Auto-run is on: commands and tool calls run without asking. A command that deletes, discards or pushes, changes
            a cluster, needs administrator rights, sends data out or reads credentials still waits for you.
          </span>
        </p>
      )}

      {choices && pickerOpen && <ToolPicker choices={choices} picked={picked} onPick={setPicked} max={MAX_TOOLS} />}
    </Card>
  )
}
