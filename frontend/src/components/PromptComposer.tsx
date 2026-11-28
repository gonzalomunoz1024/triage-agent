import { useState } from 'react'
import type { BridgeStatus, PromptRequest } from '../types/triage'
import { Button } from './ui/Button'
import { Card } from './ui/Card'
import { Icon } from './ui/Icons'

interface Sample {
  label: string
  prompt: string
  structured: boolean
  offerTools: boolean
}

/** One sample per Phase 0 check, so each check is a single click plus Send. */
const SAMPLES: Sample[] = [
  {
    label: 'Say hello',
    prompt: 'Reply with one short sentence confirming you received this from the Triage Agent app.',
    structured: false,
    offerTools: false,
  },
  {
    label: 'Structured diagnosis',
    prompt:
      "A checkout pod restarts every few minutes. Its log ends with 'java.net.ConnectException: Connection refused: pricing-service:8080'. What is the most likely cause?",
    structured: true,
    offerTools: false,
  },
  {
    label: 'Use the log tool',
    prompt:
      'The pod checkout-7d9f8b6c5-x2x7q in namespace demo is failing its readiness probe. Fetch its logs with get_pod_logs, then tell me the most likely cause.',
    structured: true,
    offerTools: true,
  },
]

interface Props {
  status: BridgeStatus | null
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

export function PromptComposer({ status, busy, onSend, onStop }: Props) {
  const [prompt, setPrompt] = useState('')
  const [modelId, setModelId] = useState('')
  const [structured, setStructured] = useState(false)
  const [offerTools, setOfferTools] = useState(false)

  const connected = !!status?.connected
  const models = status?.models ?? []
  // a model that disappeared (VS Code reloaded, policy changed) falls back to automatic
  const chosenModel = models.some((model) => model.id === modelId) ? modelId : ''
  const canSend = connected && !busy && prompt.trim().length > 0

  const send = () => {
    if (!canSend) return
    onSend({ prompt: prompt.trim(), modelId: chosenModel || undefined, structured, offerTools })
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
        {SAMPLES.map((sample) => (
          <Button
            key={sample.label}
            variant="capsule"
            size="sm"
            onClick={() => {
              setPrompt(sample.prompt)
              setStructured(sample.structured)
              setOfferTools(sample.offerTools)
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
        <Toggle checked={structured} onChange={setStructured} label="JSON answer" />
        <Toggle checked={offerTools} onChange={setOfferTools} label="Offer the get_pod_logs tool (sample data)" />

        <div className="ml-auto flex items-center gap-3">
          <span className="hidden text-caption text-tertiary sm:inline">⌘ Enter</span>
          {busy ? (
            <Button variant="secondary" onClick={onStop}>
              <Icon name="stop" size={14} />
              Stop
            </Button>
          ) : (
            <Button variant="primary" onClick={send} disabled={!canSend}>
              Send
              <Icon name="arrow-right" size={14} />
            </Button>
          )}
        </div>
      </div>
    </Card>
  )
}
