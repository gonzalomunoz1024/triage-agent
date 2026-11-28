import type { DevinStatus, DevinTriage, DevinTriageRequest, Playbook, RepoTarget } from '../types/devin'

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
  playbooks: (): Promise<Playbook[]> => fetch('/v1/devin/playbooks').then((res) => json<Playbook[]>(res)),
  previewPlaybook: (repos: RepoTarget[]): Promise<Playbook> => post('/v1/devin/playbooks/preview', { repos }),
  list: (): Promise<DevinTriage[]> => fetch('/v1/devin/triages').then((res) => json<DevinTriage[]>(res)),
  start: (request: DevinTriageRequest): Promise<DevinTriage> => post('/v1/devin/triages', request),
  launch: (id: string): Promise<DevinTriage> => post(`${triage(id)}/launch`),
  message: (id: string, message: string): Promise<DevinTriage> => post(`${triage(id)}/messages`, { message }),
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
