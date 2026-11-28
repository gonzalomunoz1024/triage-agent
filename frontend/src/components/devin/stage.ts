import type { DotKind } from '../ui/StatusDot'
import type { TriageStage } from '../../types/devin'

/** How each stage of a Devin session reads: in full, and in a word or two after the agent's name. */
export const STAGE: Record<TriageStage, { label: string; short: string; dot: DotKind; pulse?: boolean }> = {
  GATHERING: { label: 'Gathering evidence', short: 'gathering evidence', dot: 'muted', pulse: true },
  REVIEW: { label: 'Ready for your review', short: 'ready for your review', dot: 'warning' },
  UPLOADING: { label: 'Sending to Devin', short: 'sending', dot: 'muted', pulse: true },
  STARTING: { label: 'Devin is starting', short: 'starting', dot: 'muted', pulse: true },
  RUNNING: { label: 'Devin is working', short: 'working', dot: 'muted', pulse: true },
  NEEDS_YOU: { label: 'Needs you', short: 'waiting for you', dot: 'warning', pulse: true },
  SUSPENDED: { label: 'Paused', short: 'paused', dot: 'warning' },
  DONE: { label: 'Done', short: 'done', dot: 'ok' },
  FAILED: { label: 'Failed', short: 'failed', dot: 'error' },
  CANCELLED: { label: 'Stopped', short: 'stopped', dot: 'muted' },
}

/** Stages in which the app or Devin is still doing something. */
export const ACTIVE = new Set<TriageStage>(['GATHERING', 'UPLOADING', 'STARTING', 'RUNNING', 'NEEDS_YOU'])

/** Stages in which the person is the one who has to do something. */
export const WAITS_ON_PERSON = new Set<TriageStage>(['NEEDS_YOU', 'REVIEW'])
