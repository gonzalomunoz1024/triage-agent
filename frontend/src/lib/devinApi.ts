import type { DeployEnvironment, DevinCheck, DevinStatus, DevinTriage, DevinTriageRequest, ImageInput, Playbook, RepoTarget } from '../types/devin'

async function json<T>(res: Response): Promise<T> {
  if (!res.ok) {
    let message = `${res.status} ${res.statusText}`
    try {
      const body = (await res.json()) as { error?: string }
      if (body.error) message = body.error
    } catch {
      /* not JSON */
    }
    throw new Error(message)
  }
  return (await res.json()) as T
}

const JSON_HEADERS = { 'Content-Type': 'application/json', Accept: 'application/json' }

function post<T>(path: string, body?: unknown): Promise<T> {
  return fetch(path, {
    method: 'POST',
    headers: JSON_HEADERS,
    body: body === undefined ? undefined : JSON.stringify(body),
  }).then((res) => json<T>(res))
}

const triage = (id: string) => `/v1/devin/triages/${encodeURIComponent(id)}`

export const devinApi = {
  status: (check: boolean): Promise<DevinStatus> => fetch(`/v1/devin/status?check=${check}`).then((res) => json<DevinStatus>(res)),
  /** Tries everything the flow depends on. With uploads, a small test file is sent to Devin as well. */
  checks: (uploads: boolean): Promise<DevinCheck[]> => post(`/v1/devin/checks?uploads=${uploads}`),
  /** The environments of a deploy repository that is in the workspace. */
  environments: (repo: string): Promise<DeployEnvironment[]> =>
    fetch(`/v1/devin/environments?repo=${encodeURIComponent(repo)}`).then((res) => json<DeployEnvironment[]>(res)),
  playbooks: (): Promise<Playbook[]> => fetch('/v1/devin/playbooks').then((res) => json<Playbook[]>(res)),
  previewPlaybook: (repos: RepoTarget[]): Promise<Playbook> => post('/v1/devin/playbooks/preview', { repos }),
  list: (): Promise<DevinTriage[]> => fetch('/v1/devin/triages').then((res) => json<DevinTriage[]>(res)),
  start: (request: DevinTriageRequest): Promise<DevinTriage> => post('/v1/devin/triages', request),
  launch: (id: string): Promise<DevinTriage> => post(`${triage(id)}/launch`),
  /** Sends the evidence messages that did not reach Devin into the running session. */
  sendMissing: (id: string): Promise<DevinTriage> => post(`${triage(id)}/evidence/send-missing`),
  /** Says something in the session. Pictures that go with it are uploaded to Devin by the app. */
  message: (id: string, message: string, images?: ImageInput[]): Promise<DevinTriage> =>
    post(`${triage(id)}/messages`, images && images.length > 0 ? { message, images } : { message }),
  approve: (id: string, requestId: string): Promise<DevinTriage> => post(`${triage(id)}/requests/${encodeURIComponent(requestId)}/approve`),
  decline: (id: string, requestId: string): Promise<DevinTriage> => post(`${triage(id)}/requests/${encodeURIComponent(requestId)}/decline`),
  /** Runs commands the person typed on this Mac and sends their output to Devin. */
  collect: (id: string, commands: string[]): Promise<DevinTriage> => post(`${triage(id)}/collect`, { commands }),
  /** Read-only oc commands Devin asks for inside the triage's namespace run without asking, or not. */
  autoCollect: (id: string, enabled: boolean): Promise<DevinTriage> => post(`${triage(id)}/auto-collect`, { enabled }),
  /** The other commands Devin asks for run without asking, or not. The risky ones always ask. */
  autoRun: (id: string, enabled: boolean): Promise<DevinTriage> => post(`${triage(id)}/auto-run`, { enabled }),
  patchUrl: (id: string) => `${triage(id)}/patch`,
  cancel: (id: string): Promise<DevinTriage> => post(`${triage(id)}/cancel`),
  refresh: (id: string): Promise<DevinTriage> => post(`${triage(id)}/refresh`),
  evidenceUrl: (id: string, name: string) => `${triage(id)}/evidence/${encodeURIComponent(name)}`,

  /** Follows one triage: the current state, then every change. Reconnects on its own. */
  follow(id: string, onTriage: (triage: DevinTriage) => void): () => void {
    const source = new EventSource(`${triage(id)}/events`)
    source.addEventListener('triage', (event) => {
      try {
        onTriage(JSON.parse((event as MessageEvent).data as string) as DevinTriage)
      } catch {
        /* ignore a malformed event */
      }
    })
    return () => source.close()
  },
}
