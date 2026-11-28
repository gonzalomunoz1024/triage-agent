import * as fs from 'node:fs'
import * as os from 'node:os'
import * as path from 'node:path'

const BINARY = process.platform === 'win32' ? 'claude.exe' : 'claude'

/** Where the Claude Code extension has kept its own copy of Claude Code, newest layout first. */
const BUNDLED = [
  ['resources', 'native-binary', BINARY],
  ['resources', 'native-binaries', `${process.platform}-${process.arch}`, BINARY],
  ['resources', BINARY],
  ['bin', BINARY],
]

/** Where a standalone install puts the command, for a VS Code that was not started from a shell. */
const INSTALLED = [
  ['~', '.local', 'bin', BINARY],
  ['~', '.claude', 'local', BINARY],
  ['/opt/homebrew/bin', BINARY],
  ['/usr/local/bin', BINARY],
]

const SEARCH_DEPTH = 3
const SEARCH_LIMIT = 2_000

function isFile(candidate: string): boolean {
  try {
    return fs.statSync(candidate).isFile()
  } catch {
    return false
  }
}

export function expandHome(file: string): string {
  return file === '~' || file.startsWith('~/') ? path.join(os.homedir(), file.slice(1)) : file
}

/**
 * The copy of Claude Code that ships inside the Claude Code extension. The extension does not say
 * where it keeps it, so the known places are tried first and then its resources are searched.
 */
export function findBundledClaude(extensionPath: string): string | undefined {
  for (const parts of BUNDLED) {
    const candidate = path.join(extensionPath, ...parts)
    if (isFile(candidate)) return candidate
  }
  let seen = 0
  const search = (folder: string, depth: number): string | undefined => {
    let entries: fs.Dirent[]
    try {
      entries = fs.readdirSync(folder, { withFileTypes: true })
    } catch {
      return undefined
    }
    for (const entry of entries) {
      if (++seen > SEARCH_LIMIT) return undefined
      const full = path.join(folder, entry.name)
      if (entry.isFile() && entry.name === BINARY) return full
      if (entry.isDirectory() && depth < SEARCH_DEPTH && entry.name !== 'node_modules') {
        const found = search(full, depth + 1)
        if (found) return found
      }
    }
    return undefined
  }
  return search(path.join(extensionPath, 'resources'), 0)
}

/** A standalone Claude Code: on the PATH, or in one of the places its installers use. */
export function findInstalledClaude(searchPath: string | undefined = process.env.PATH): string | undefined {
  for (const folder of (searchPath ?? '').split(path.delimiter)) {
    if (folder && isFile(path.join(folder, BINARY))) return path.join(folder, BINARY)
  }
  for (const parts of INSTALLED) {
    const candidate = expandHome(path.join(...parts))
    if (isFile(candidate)) return candidate
  }
  return undefined
}
