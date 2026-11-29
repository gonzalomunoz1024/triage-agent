/** Mirrors the backend's answers about turning a repository's changes into a pull request. */

/** The kind of server a repository came from, which decides how its pull request page is addressed. */
export type RemoteKind = 'github' | 'gitlab' | 'bitbucket' | 'unknown'

/** One commit a push would send. */
export interface PullRequestCommit {
  /** short id */
  id: string
  subject: string
}

/** Where one repository stands on the way to a pull request. Mirrors `GET /v1/workspace/repos/{name}/pull-request`. */
export interface PullRequestPlan {
  /** the repository's folder name in the workspace */
  name: string
  /** the branch checked out now */
  branch: string | null
  /** the branch the pull request will ask to merge into */
  base: string | null
  /** the checked-out branch was made by the app for a pull request, so commits may go onto it */
  ownBranch: boolean
  /** files with uncommitted changes */
  changedFiles: number
  /** commits a push would send */
  unpushed: number
  /** the own branch is on the server */
  pushed: boolean
  /** the commits a push would send, newest first */
  commits: PullRequestCommit[]
  /** who git would sign a commit as */
  identity: { name: string | null; email: string | null }
  remote: { host: string | null; kind: RemoteKind; web: string | null }
  /** where the pull request is created, or seen, in a browser; null until pushed, and when the server's pages are not known */
  url: string | null
  /** what that page is filled in with */
  title: string | null
  description: string | null
  /** why nothing can be done here at all, in a sentence */
  problem: string | null
}

/** What a commit or a push came to. */
export interface PullRequestStep {
  /** where the repository stands afterwards */
  plan: PullRequestPlan
  done: boolean
  /** why it was not done, in a sentence */
  problem: string | null
  /** git's own last lines when it refused */
  output: string | null
}

/** Mirrors the body of `POST /v1/workspace/repos/{name}/commit`. */
export interface CommitRequest {
  /** the branch the commit goes onto: a new name, or the own branch */
  branch: string
  message: string
  /** repository-relative paths of the changed files to commit; none moves commits that exist onto `branch` */
  files: string[]
}
