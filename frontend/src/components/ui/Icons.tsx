import type { ReactNode } from 'react'

/**
 * The Triage Agent icon set (from Atlas) — one voice for every glyph in the app.
 * SF-Symbols-adjacent: 24 viewBox, 1.7 stroke, round caps and joins.
 * Add glyphs here; never inline one-off SVGs in components.
 */
export type IconName =
  | 'close'
  | 'chevron-down'
  | 'warning'
  | 'sun'
  | 'moon'
  | 'copy'
  | 'check'
  | 'arrow-right'
  | 'info'
  | 'ring'
  | 'stop'
  | 'wrench'
  | 'arrow-left'
  | 'arrow-up'
  | 'plus'
  | 'question'
  | 'flag'

const GLYPHS: Record<IconName, ReactNode> = {
  close: <path d="M6 6l12 12M18 6L6 18" />,
  'chevron-down': <path d="M5 9.5l7 7 7-7" />,
  warning: (
    <>
      <path d="M12 4.2 21 19.8H3z" strokeLinejoin="round" />
      <path d="M12 10v4.2" />
      <circle cx="12" cy="16.9" r="0.4" fill="currentColor" stroke="none" />
    </>
  ),
  sun: (
    <>
      <circle cx="12" cy="12" r="4" />
      <path d="M12 2v2M12 20v2M2 12h2M20 12h2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M19.1 4.9l-1.4 1.4M6.3 17.7l-1.4 1.4" />
    </>
  ),
  moon: <path d="M21 12.8A9 9 0 1 1 11.2 3a7 7 0 0 0 9.8 9.8z" strokeLinejoin="round" />,
  copy: (
    <>
      <rect x="9" y="9" width="11" height="11" rx="2.5" />
      <path d="M5.5 14.5A2.5 2.5 0 0 1 4 12.2V6.5A2.5 2.5 0 0 1 6.5 4h5.7a2.5 2.5 0 0 1 2.3 1.5" />
    </>
  ),
  check: <path d="M5 12.8l4.6 4.6L19 7" strokeLinejoin="round" />,
  'arrow-right': <path d="M4 12h15M13.5 6l6 6-6 6" strokeLinejoin="round" />,
  info: (
    <>
      <circle cx="12" cy="12" r="9" />
      <path d="M12 11.5v4.5" />
      <circle cx="12" cy="8" r="0.5" fill="currentColor" stroke="none" />
    </>
  ),
  ring: <circle cx="12" cy="12" r="8" />,
  'arrow-left': <path d="M20 12H5M10.5 6l-6 6 6 6" strokeLinejoin="round" />,
  'arrow-up': <path d="M12 20V5M6 10.5l6-6 6 6" strokeLinejoin="round" />,
  plus: <path d="M12 5v14M5 12h14" />,
  question: (
    <>
      <circle cx="12" cy="12" r="9" />
      <path d="M9.4 9.4a2.7 2.7 0 1 1 3.9 2.4c-.8.4-1.3 1-1.3 1.9" strokeLinejoin="round" />
      <circle cx="12" cy="16.6" r="0.5" fill="currentColor" stroke="none" />
    </>
  ),
  flag: <path d="M6 21V4.5M6 5h11.5l-2.3 3.8 2.3 3.8H6" strokeLinejoin="round" />,
  stop: <rect x="7" y="7" width="10" height="10" rx="2" fill="currentColor" stroke="none" />,
  wrench: (
    <path
      d="M14.5 6.2a4 4 0 0 0-5.3 5.1L4 16.5V20h3.5l5.2-5.2a4 4 0 0 0 5.1-5.3l-2.6 2.6-2.1-.6-.6-2.1z"
      strokeLinejoin="round"
    />
  ),
}

interface IconProps {
  name: IconName
  /** rendered square size in px (default 18) */
  size?: number
  className?: string
  strokeWidth?: number
}

export function Icon({ name, size = 18, className, strokeWidth = 1.7 }: IconProps) {
  return (
    <svg
      viewBox="0 0 24 24"
      width={size}
      height={size}
      fill="none"
      stroke="currentColor"
      strokeWidth={strokeWidth}
      strokeLinecap="round"
      className={className}
      aria-hidden="true"
    >
      {GLYPHS[name]}
    </svg>
  )
}
