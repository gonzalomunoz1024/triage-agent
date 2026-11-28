import { cx } from '../../lib/cx'
import type { Skill, Skills } from '../../types/triage'
import { MenuField, MenuNote, Tick } from './parts'

/** The skills whose name, id or description holds what was typed; names that start with it first. */
export function matchSkills(skills: Skill[], query: string): Skill[] {
  const typed = query.trim().toLowerCase()
  if (!typed) return skills
  const hits = skills.filter((skill) => `${skill.name} ${skill.id} ${skill.description}`.toLowerCase().includes(typed))
  const first = (skill: Skill) => (skill.name.toLowerCase().startsWith(typed) || skill.id.toLowerCase().startsWith(typed) ? 0 : 1)
  return [...hits].sort((left, right) => first(left) - first(right))
}

const SOURCE: Record<string, string> = { 'built-in': 'Built in', yours: 'Yours' }

interface Props {
  skills: Skills | null
  /** what was typed after the "!" or in the field */
  query: string
  /** shown when the list was opened from its button; with "!" the person keeps typing in the prompt */
  onQuery?: (query: string) => void
  attached: string[]
  /** the row the arrow keys are on */
  active: number
  onActive: (index: number) => void
  onPick: (skill: Skill) => void
  onKeyDown?: (event: React.KeyboardEvent) => void
}

/** The skills there are, to attach one to the message being written. */
export function SkillPicker({ skills, query, onQuery, attached, active, onActive, onPick, onKeyDown }: Props) {
  const matches = matchSkills(skills?.skills ?? [], query)
  return (
    <div>
      {onQuery ? (
        <MenuField
          autoFocus
          icon="spark"
          value={query}
          placeholder="Search skills"
          aria-label="Search skills"
          onChange={(e) => onQuery(e.target.value)}
          onKeyDown={onKeyDown}
        />
      ) : (
        <div className="flex items-center justify-between gap-3 border-b border-stroke-light px-3.5 py-2.5">
          <span className="text-caption font-semibold uppercase tracking-wide text-tertiary">Skills</span>
          <span className="text-caption2 text-tertiary">↑ ↓ to move · Enter to attach · Esc to close</span>
        </div>
      )}

      {!skills ? (
        <p className="px-3.5 py-4 text-caption text-tertiary">Reading the skills…</p>
      ) : (
        <ul className="max-h-72 overflow-y-auto p-1.5" role="listbox" aria-label="Skills">
          {matches.map((skill, index) => (
            <li key={skill.id} role="option" aria-selected={index === active}>
              <button
                type="button"
                // the prompt keeps the cursor: a click here must not take it away before it lands
                onMouseDown={(e) => e.preventDefault()}
                onMouseEnter={() => onActive(index)}
                onClick={() => onPick(skill)}
                className={cx('flex w-full items-start gap-2.5 rounded-md px-2 py-2 text-left transition-colors', index === active && 'bg-surface-secondary')}
              >
                <Tick on={attached.includes(skill.id)} className="mt-0.5" />
                <span className="min-w-0 flex-1">
                  <span className="flex items-baseline gap-2">
                    <span className="truncate text-sm font-medium text-primary">{skill.name}</span>
                    <span className="shrink-0 text-caption2 text-tertiary">{SOURCE[skill.source] ?? skill.source}</span>
                  </span>
                  {skill.description && <span className="mt-0.5 line-clamp-2 block text-caption text-secondary">{skill.description}</span>}
                </span>
              </button>
            </li>
          ))}
          {matches.length === 0 && (
            <li className="px-2 py-3 text-caption text-tertiary">
              {skills.skills.length === 0 ? 'There are no skills yet.' : `No skill matches "${query.trim()}".`}
            </li>
          )}
        </ul>
      )}

      <MenuNote>
        A skill is a Markdown file with the steps for one kind of job. Put your own in{' '}
        <span className="break-all font-mono">{skills?.folder ?? 'the skills folder'}</span>, or in a <span className="font-mono">skills</span> folder of
        a repository in the workspace.
      </MenuNote>
    </div>
  )
}
