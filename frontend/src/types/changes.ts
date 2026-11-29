/** What git says happened to a file since the last commit. */
export type ChangeStatus = 'modified' | 'added' | 'deleted' | 'renamed' | 'untracked' | 'conflicted'

/** One file that differs from the last commit of its repository. */
export interface ChangedFile {
  /** from the repository's folder down */
  path: string
  /** where it was before, for a file that was renamed */
  from?: string | null
  status: ChangeStatus
  /** lines put in and taken out; unknown for a file that is not text */
  additions?: number | null
  deletions?: number | null
  binary: boolean
  /** the change as hunks: lines that start with `@@`, a space, `+`, `-` or `\`. Absent when only the list was asked for */
  diff?: string | null
  /** the change is longer than the app sends */
  truncated: boolean
}

/** One repository of the workspace, and what is uncommitted in it right now. */
export interface RepoChanges {
  /** its folder name in the workspace */
  name: string
  branch?: string | null
  commit?: string | null
  upstream?: string | null
  /** commits here that were not pushed; unknown without an upstream */
  ahead?: number | null
  /** commits a push would send, also on a branch that was never pushed */
  unpushed: number
  /** the checked-out branch was made by the app for a pull request */
  ownBranch: boolean
  files: ChangedFile[]
  additions: number
  deletions: number
  /** more files are changed than are listed */
  truncated: boolean
  /** why its changes could not be read, in a sentence */
  problem?: string | null
}

/** Mirrors the answer of `GET /v1/workspace/changes`. */
export interface WorkspaceChanges {
  repos: RepoChanges[]
}
