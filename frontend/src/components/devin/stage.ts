import type { DotKind } from '../ui/StatusDot'
import type { TriageStage } from '../../types/devin'

export const STAGE: Record<TriageStage, { label: string; dot: DotKind; pulse?: boolean }> = {
  GATHERING: { label: 'Gathering evidence', dot: 'muted', pulse: true },
  REVIEW: { label: 'Ready for your review', dot: 'warning' },
  UPLOADING: { label: 'Sending to Devin', dot: 'muted', pulse: true },
  STARTING: { label: 'Devin is starting', dot: 'muted', pulse: true },
  RUNNING: { label: 'Devin is working', dot: 'ok', pulse: true },
  NEEDS_YOU: { label: 'Needs you', dot: 'warning', pulse: true },
  SUSPENDED: { label: 'Paused', dot: 'warning' },
  DONE: { label: 'Done', dot: 'ok' },
  FAILED: { label: 'Failed', dot: 'error' },
  CANCELLED: { label: 'Stopped', dot: 'muted' },
}
