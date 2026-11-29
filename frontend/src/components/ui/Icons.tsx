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
  | 'clock'
  | 'question'
  | 'flag'
  | 'branch'
  | 'cube'
  | 'folder'
  | 'bolt'
  | 'sliders'
  | 'search'
  | 'spark'
  | 'refresh'
  | 'sidebar'
  | 'pane'
  | 'terminal'
  | 'document'
  | 'compose'
  | 'image'
  | 'external'
  | 'activity'
  | 'pause'
  | 'play'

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
  clock: (
    <>
      <circle cx="12" cy="12" r="8" />
      <path d="M12 7.8V12l2.8 1.8" strokeLinejoin="round" />
    </>
  ),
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
  branch: (
    <>
      <circle cx="7" cy="6" r="2.2" />
      <circle cx="7" cy="18" r="2.2" />
      <circle cx="17" cy="8" r="2.2" />
      <path d="M7 8.2v7.6M17 10.2c0 3.4-3.6 3.6-7.6 5.2" strokeLinejoin="round" />
    </>
  ),
  folder: <path d="M3.8 7.2c0-1 .8-1.8 1.8-1.8h4l2 2.2h6.8c1 0 1.8.8 1.8 1.8v8c0 1-.8 1.8-1.8 1.8H5.6c-1 0-1.8-.8-1.8-1.8z" strokeLinejoin="round" />,
  cube: <path d="M12 3.5l7.5 4.2v8.6L12 20.5l-7.5-4.2V7.7zM4.8 7.9L12 12l7.2-4.1M12 12v8.2" strokeLinejoin="round" />,
  bolt: <path d="M13 3.5L5.5 13.5h5.2L10 20.5l7.5-10h-5.2z" strokeLinejoin="round" />,
  sliders: (
    <>
      <path d="M4 8h9M17 8h3M4 16h3M11 16h9" />
      <circle cx="15" cy="8" r="2" />
      <circle cx="9" cy="16" r="2" />
    </>
  ),
  search: (
    <>
      <circle cx="11" cy="11" r="6" />
      <path d="M15.5 15.5L20 20" />
    </>
  ),
  spark: <path d="M12 4l1.9 5.1L19 11l-5.1 1.9L12 18l-1.9-5.1L5 11l5.1-1.9zM18.5 16.5v3M17 18h3" strokeLinejoin="round" />,
  refresh: <path d="M19 12a7 7 0 1 1-2.1-5M19 4.5V8h-3.5" strokeLinejoin="round" />,
  sidebar: (
    <>
      <rect x="3.5" y="5" width="17" height="14" rx="3" />
      <path d="M9.5 5v14" />
    </>
  ),
  // the sidebar's mirror image: a pane on the right of the window
  pane: (
    <>
      <rect x="3.5" y="5" width="17" height="14" rx="3" />
      <path d="M14.5 5v14" />
    </>
  ),
  terminal: (
    <>
      <rect x="3.5" y="5" width="17" height="14" rx="3" />
      <path d="M7.5 10l2.5 2-2.5 2M12.5 14.5h4" strokeLinejoin="round" />
    </>
  ),
  document: (
    <>
      <path d="M7.5 3.5h6l4 4v10.5a2.5 2.5 0 0 1-2.5 2.5h-7.5A2.5 2.5 0 0 1 5 18V6a2.5 2.5 0 0 1 2.5-2.5z" strokeLinejoin="round" />
      <path d="M13.5 3.5V8h4" strokeLinejoin="round" />
    </>
  ),
  compose: (
    <>
      <path d="M11 5H7.5A2.5 2.5 0 0 0 5 7.5v9A2.5 2.5 0 0 0 7.5 19h9a2.5 2.5 0 0 0 2.5-2.5V13" strokeLinejoin="round" />
      <path d="M17.6 4.4a1.6 1.6 0 0 1 2.3 2.3L12.5 14l-3 .7.7-3z" strokeLinejoin="round" />
    </>
  ),
  image: (
    <>
      <rect x="4" y="5" width="16" height="14" rx="2.5" />
      <circle cx="9" cy="10" r="1.4" />
      <path d="M5 17l4.5-4 3 2.5 3-3L20 16" strokeLinejoin="round" />
    </>
  ),
  external: <path d="M13 5h6v6M19 5l-8 8M10 6H7.5A2.5 2.5 0 0 0 5 8.5v8A2.5 2.5 0 0 0 7.5 19h8a2.5 2.5 0 0 0 2.5-2.5V14" strokeLinejoin="round" />,
  activity: <path d="M3 12.5h3.6l2.5-6.5 4.2 12 2.6-5.5H21" strokeLinejoin="round" />,
  pause: <path d="M9 6v12M15 6v12" />,
  play: <path d="M8 5.5v13l10.5-6.5z" strokeLinejoin="round" />,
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
