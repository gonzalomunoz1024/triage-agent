import { Component, type ErrorInfo, type ReactNode } from 'react'
import { CopyIconButton } from './CopyButton'
import { Button } from './ui/Button'
import { Icon } from './ui/Icons'

interface Props {
  /** what could not be shown, as the message names it: "This step", "This session" */
  what: string
  /** small: one line in place of a step or a card. page: the middle of the page, with ways on */
  size?: 'small' | 'page'
  /** a way out besides trying again, for the page size */
  onLeave?: () => void
  leaveLabel?: string
  children: ReactNode
}

interface State {
  error: Error | null
  stack: string
}

/**
 * Keeps a mistake in drawing one thing from taking the whole app with it. Without this, anything
 * that throws while a step or a card is drawn leaves a white page; with it, that one thing says it
 * could not be shown, with the error to copy, and everything around it stays.
 */
export class ErrorBoundary extends Component<Props, State> {
  state: State = { error: null, stack: '' }

  static getDerivedStateFromError(error: unknown): Partial<State> {
    return { error: error instanceof Error ? error : new Error(String(error)) }
  }

  componentDidCatch(error: unknown, info: ErrorInfo) {
    console.error(`${this.props.what} could not be shown`, error, info.componentStack)
    this.setState({ stack: info.componentStack ?? '' })
  }

  render() {
    const { error, stack } = this.state
    if (!error) return this.props.children
    const { what, size = 'small', onLeave, leaveLabel } = this.props
    const report = `${what} could not be shown: ${error.message}\n${error.stack ?? ''}\n${stack}`.trim()
    const again = () => this.setState({ error: null, stack: '' })
    if (size === 'small') {
      return (
        <div role="alert" className="flex items-center gap-2 rounded-md bg-critical-tint py-1 pl-3 pr-1.5 text-caption text-primary">
          <Icon name="warning" size={13} className="shrink-0 text-critical" />
          <span className="min-w-0 flex-1 break-words">
            {what} could not be shown. <span className="font-mono text-caption2 text-secondary">{error.message}</span>
          </span>
          <CopyIconButton text={report} label="Copy the error" />
        </div>
      )
    }
    return (
      <div role="alert" className="flex h-full items-center justify-center p-6">
        <div className="w-full max-w-md text-center">
          <Icon name="warning" size={26} className="mx-auto text-critical" />
          <h2 className="mt-3 text-subheadline font-semibold text-primary">{what} could not be shown</h2>
          <p className="mt-1.5 text-footnote text-secondary">
            Something went wrong while drawing it. Nothing was lost: the session and its answers are still there.
          </p>
          <pre className="mt-4 max-h-32 overflow-auto whitespace-pre-wrap break-words rounded-md bg-surface-secondary p-3 text-left font-mono text-caption2 text-secondary">
            {error.message}
          </pre>
          <div className="mt-4 flex items-center justify-center gap-2">
            <CopyIconButton text={report} label="Copy the error" />
            {onLeave && (
              <Button
                size="sm"
                variant="secondary"
                onClick={() => {
                  again()
                  onLeave()
                }}
              >
                {leaveLabel ?? 'Leave'}
              </Button>
            )}
            <Button size="sm" variant="primary" onClick={again}>
              Try again
            </Button>
          </div>
        </div>
      </div>
    )
  }
}
