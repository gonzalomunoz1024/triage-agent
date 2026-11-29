import * as fs from 'node:fs'
import * as vscode from 'vscode'
import { ping, type AgentGateway } from './agent'
import { BridgeClient, DEFAULT_TOKEN_FILE, type BridgeState } from './bridgeClient'
import { ClaudeCodeGateway } from './claude/claudeGateway'
import { vsCodeClaudeHost } from './claude/vscodeClaudeHost'
import { CopilotGateway, imageApiAvailable, lmApiAvailable, registeredToolNames, toolApiAvailable } from './copilotGateway'
import { defaultFolder, VsCodeToolHost } from './vscodeToolHost'

const DEFAULT_SERVER_URL = 'ws://127.0.0.1:8790/ws/bridge'

export function activate(context: vscode.ExtensionContext): void {
  const output = vscode.window.createOutputChannel('Triage Bridge')
  const log = (line: string) => output.appendLine(`${new Date().toISOString()}  ${line}`)
  const version = String(context.extension.packageJSON.version ?? 'unknown')
  log(`Triage Bridge ${version} starting in ${vscode.env.appName} ${vscode.version}`)

  // the agents the app can choose between; each is one gateway, everything else is shared
  const copilot = new CopilotGateway()
  const claude = new ClaudeCodeGateway(vsCodeClaudeHost(log))
  const agents: AgentGateway[] = [copilot, claude]
  const config = () => vscode.workspace.getConfiguration('triageBridge')
  const serverUrl = () => config().get<string>('serverUrl', DEFAULT_SERVER_URL).trim() || DEFAULT_SERVER_URL
  const toolsAllowed = () => config().get<boolean>('allowTools', true)
  const toolHost = new VsCodeToolHost(toolsAllowed)

  const environment = (): Record<string, unknown> => ({
    extensionVersion: version,
    vscodeVersion: vscode.version,
    appName: vscode.env.appName,
    platform: `${process.platform} ${process.arch}`,
    remoteName: vscode.env.remoteName ?? null,
    lmApi: lmApiAvailable(),
    toolApi: toolApiAvailable(),
    // whether this VS Code can hand a picture to a Copilot model; without it the model gets the path only
    imageApi: imageApiAvailable(),
    copilotExtension: describeExtension('GitHub.copilot'),
    copilotChatExtension: describeExtension('GitHub.copilot-chat'),
    claudeCodeExtension: describeExtension('anthropic.claude-code'),
    // names only: which of VS Code's own tools (terminal, files, search) this extension can see
    vscodeTools: registeredToolNames(),
    toolsAllowed: toolsAllowed(),
    invokeToolApi: typeof (vscode.lm as { invokeTool?: unknown } | undefined)?.invokeTool === 'function',
    commandFolder: defaultFolder(),
  })

  const status = vscode.window.createStatusBarItem(vscode.StatusBarAlignment.Right, 100)
  status.command = 'triageBridge.menu'
  const renderStatus = (state: BridgeState) => {
    switch (state.kind) {
      case 'connected':
        status.text = '$(check) Triage Bridge'
        status.tooltip = `Connected to the Triage Agent app at ${state.url}`
        break
      case 'connecting':
        status.text = '$(sync~spin) Triage Bridge'
        status.tooltip = 'Connecting to the Triage Agent app'
        break
      case 'offline':
        status.text = '$(debug-disconnect) Triage Bridge'
        status.tooltip = `${state.reason}. Retrying automatically.`
        break
      case 'stopped':
        status.text = '$(circle-slash) Triage Bridge'
        status.tooltip = 'Not connecting. Run "Triage Bridge: Reconnect to App" to start.'
        break
    }
  }
  renderStatus({ kind: 'stopped' })
  status.show()

  let consentPromptOpen = false
  const client = new BridgeClient({
    serverUrl,
    agents,
    toolHost,
    environment,
    log,
    onState: renderStatus,
    onRunError: (agentId, code, message) => {
      // A prompt from the app cannot grant consent by itself, so offer the user-initiated path once.
      if (agentId !== copilot.id || (code !== 'no_permission' && code !== 'no_models') || consentPromptOpen) return
      consentPromptOpen = true
      void vscode.window.showWarningMessage(`Triage Bridge: ${message}`, 'Ping Copilot').then((choice) => {
        consentPromptOpen = false
        if (choice) void vscode.commands.executeCommand('triageBridge.pingCopilot')
      })
    },
  })

  /** Asks one agent a one-word question from a command the person ran, and says how it went. */
  const pingAgent = async (agent: AgentGateway) => {
    await vscode.window.withProgress(
      { location: vscode.ProgressLocation.Notification, title: `Triage Bridge: asking ${agent.label}`, cancellable: true },
      async (_progress, token) => {
        const abort = new AbortController()
        token.onCancellationRequested(() => abort.abort())
        try {
          // Describing it first makes Copilot's consent dialog, if any, appear from this user action.
          const about = await agent.describe()
          log(`${agent.label}: ${about.available ? 'available' : `not available (${about.problem ?? 'no reason given'})`}, ${about.models.length} model(s)`)
          for (const model of about.models) {
            log(`  ${model.name}  (id ${model.id}${model.maxInputTokens ? `, max input ${model.maxInputTokens} tokens` : ''})`)
          }
          if (about.details) log(`  ${JSON.stringify(about.details)}`)
          const result = await ping(agent, abort.signal)
          log(`Ping succeeded with ${result.model.name}: ${result.answer}`)
          void vscode.window.showInformationMessage(
            `${agent.label} answered "${result.answer}" using ${result.model.name}. ${about.models.length} model(s) available to Triage Bridge.`,
          )
          await client.sendAgents()
        } catch (error) {
          if (abort.signal.aborted) return
          const described = agent.describeError(error)
          log(`Ping failed (${described.code}): ${described.message}`)
          const choice = await vscode.window.showErrorMessage(`Triage Bridge: ${described.message}`, 'Show Log')
          if (choice) output.show(true)
        }
      },
    )
  }

  const copyDiagnostics = async () => {
    const diagnostics = {
      ...environment(),
      bridge: client.currentState,
      serverUrl: serverUrl(),
      pairingTokenFile: DEFAULT_TOKEN_FILE,
      pairingTokenPresent: fs.existsSync(DEFAULT_TOKEN_FILE),
      agents: await Promise.all(agents.map((agent) => agent.describe().catch((error) => `error: ${String(error)}`))),
      allModelVendors: await copilot.listAllVendors().catch((error) => `error: ${String(error)}`),
    }
    const text = JSON.stringify(diagnostics, null, 2)
    await vscode.env.clipboard.writeText(text)
    log(`Diagnostics:\n${text}`)
    void vscode.window.showInformationMessage('Triage Bridge diagnostics copied to the clipboard (also in the log).')
  }

  const showMenu = async () => {
    const pick = await vscode.window.showQuickPick(
      [
        { label: '$(comment-discussion) Ping Copilot', command: 'triageBridge.pingCopilot' },
        { label: '$(comment-discussion) Ping Claude', command: 'triageBridge.pingClaude' },
        { label: '$(plug) Reconnect to App', command: 'triageBridge.reconnect' },
        { label: '$(output) Show Log', command: 'triageBridge.showLog' },
        { label: '$(clippy) Copy Diagnostics', command: 'triageBridge.copyDiagnostics' },
      ],
      { placeHolder: status.tooltip?.toString() ?? 'Triage Bridge' },
    )
    if (pick) void vscode.commands.executeCommand(pick.command)
  }

  context.subscriptions.push(
    output,
    status,
    { dispose: () => client.stop() },
    vscode.commands.registerCommand('triageBridge.pingCopilot', () => pingAgent(copilot)),
    vscode.commands.registerCommand('triageBridge.pingClaude', () => pingAgent(claude)),
    vscode.commands.registerCommand('triageBridge.reconnect', () => client.reconnectNow()),
    vscode.commands.registerCommand('triageBridge.showLog', () => output.show(true)),
    vscode.commands.registerCommand('triageBridge.copyDiagnostics', copyDiagnostics),
    vscode.commands.registerCommand('triageBridge.menu', showMenu),
    vscode.workspace.onDidChangeConfiguration((event) => {
      if (event.affectsConfiguration('triageBridge.serverUrl')) client.reconnectNow()
      if (event.affectsConfiguration('triageBridge.allowTools')) void client.sendTools()
      // where Claude Code is, and how it is started, can be set here or in its own extension
      if (event.affectsConfiguration('triageBridge') || event.affectsConfiguration('claudeCode')) void client.sendAgents()
    }),
    vscode.workspace.onDidChangeWorkspaceFolders(() => {
      void client.sendTools()
      void client.sendAgents()
    }),
    // an agent's extension was installed, updated or removed
    vscode.extensions.onDidChange(() => void client.sendAgents()),
  )
  if (lmApiAvailable()) {
    context.subscriptions.push(vscode.lm.onDidChangeChatModels(() => void client.sendAgents()))
  } else {
    log('This VS Code has no Language Model API (vscode.lm); Copilot cannot be reached from extensions.')
  }

  if (config().get<boolean>('autoConnect', true)) client.start()
}

export function deactivate(): void {
  // subscriptions registered in activate() close the connection
}

function describeExtension(id: string): { version: string; active: boolean } | null {
  const extension = vscode.extensions.getExtension(id)
  return extension ? { version: String(extension.packageJSON.version), active: extension.isActive } : null
}
