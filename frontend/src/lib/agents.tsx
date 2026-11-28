import type { ReactNode } from 'react'
import type { AgentInfo } from '../types/triage'

/**
 * What the page says about an agent that the backend does not report: where it runs, how to get it
 * going, and where its conversations can be picked up. Everything else on the page is the same for
 * every agent, so a new agent needs an entry here and nothing more.
 */
export interface AgentGuide {
  /** where it runs, in a few words, for the agent switch */
  hint: string
  /** the VS Code command that asks it one question */
  ping: string
  /** what to do when VS Code is connected and the agent still cannot take a prompt */
  setup: ReactNode[]
  /** the last step of a first install, after the extension is in */
  firstUse: ReactNode
  /** opens the conversation where the agent keeps it, when it keeps one */
  continueUrl?: (session: string) => string
  /** what a click on that link does, in a few words */
  continueLabel?: string
  /** labels for the facts in the agent's details that are worth a line in the details panel */
  facts: Array<{ key: string; label: string; show?: (value: unknown) => string }>
}

const yesNo = (value: unknown) => (value === true ? 'Yes' : value === false ? 'No' : 'Unknown')

const SOURCES: Record<string, string> = {
  'vscode-extension': 'Inside the Claude Code extension',
  path: 'Installed on this Mac',
  setting: 'The triageBridge.claudePath setting',
  test: 'Fake Claude Code for testing',
}

const GUIDES: Record<string, AgentGuide> = {
  copilot: {
    hint: 'GitHub Copilot, through VS Code',
    ping: 'Triage Bridge: Ping Copilot',
    setup: [
      <>
        In VS Code open the Command Palette and run <strong>Triage Bridge: Ping Copilot</strong>.
      </>,
      <>
        When VS Code asks whether Triage Bridge may use Copilot's language models, choose <strong>Allow</strong>.
      </>,
      <>
        If it reports that no models are available, check that GitHub Copilot Chat is installed and signed in. Bridge details, behind the
        status line at the bottom of the sidebar, shows what the extension can see.
      </>,
    ],
    firstUse: (
      <>
        Open the Command Palette, run <strong>Triage Bridge: Ping Copilot</strong> and choose <strong>Allow</strong> when VS Code asks.
      </>
    ),
    facts: [],
  },
  claude: {
    hint: 'Claude Code, through VS Code',
    ping: 'Triage Bridge: Ping Claude',
    setup: [
      <>
        Install the <strong>Claude Code</strong> extension in VS Code, open its panel and sign in the way you normally do.
      </>,
      <>
        Open the Command Palette and run <strong>Triage Bridge: Ping Claude</strong>. It asks Claude one word and says what came back.
      </>,
      <>
        If Claude Code is somewhere unusual, set <code className="font-mono text-footnote">triageBridge.claudePath</code> in VS Code to the{' '}
        <code className="font-mono text-footnote">claude</code> command. Bridge details, behind the status line at the bottom of the sidebar, shows what the extension found.
      </>,
    ],
    firstUse: (
      <>
        Install the <strong>Claude Code</strong> extension too and sign in in its panel. Then run <strong>Triage Bridge: Ping Claude</strong>{' '}
        from the Command Palette.
      </>
    ),
    continueUrl: (session) => `vscode://anthropic.claude-code/open?session=${encodeURIComponent(session)}`,
    continueLabel: 'Continue in the Claude panel',
    facts: [
      { key: 'version', label: 'Claude Code' },
      { key: 'source', label: 'Found', show: (value) => SOURCES[String(value)] ?? String(value) },
      { key: 'signedIn', label: 'Signed in', show: yesNo },
      { key: 'login', label: 'Login' },
      { key: 'provider', label: 'Provider' },
      { key: 'folder', label: 'Runs in' },
    ],
  },
}

const UNKNOWN: AgentGuide = {
  hint: 'through VS Code',
  ping: 'Triage Bridge: Show Menu',
  setup: [],
  firstUse: <>Open the Command Palette and run a <strong>Triage Bridge: Ping</strong> command.</>,
  facts: [],
}

export function guideFor(agent: Pick<AgentInfo, 'id'> | undefined): AgentGuide {
  return (agent && GUIDES[agent.id]) || UNKNOWN
}
