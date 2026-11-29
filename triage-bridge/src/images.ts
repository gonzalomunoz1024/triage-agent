/**
 * Reads the pictures a person attached to a message, for a model to look at. The app names a file;
 * what the file is, and whether a model can be shown it, is decided here from the file itself.
 */
import * as fs from 'node:fs'
import type { ImageRef } from './protocol'

/** The most one picture may weigh: 5 MB once it is written as base64, which is what a model takes. */
export const MAX_IMAGE_BYTES = 3.75 * 1024 * 1024
const MAX_IMAGE_WORDS = '3.75 MB'
/** What a picture is counted as against a model's input, in characters. A guess on the safe side. */
export const IMAGE_CHARS = 6_000

/** A picture as it was read, or why the model cannot be shown it. */
export type LoadedImage =
  | { ok: true; name: string; mimeType: string; data: Uint8Array }
  | { ok: false; name: string; reason: string }

/** The kind of picture these bytes are, by how they begin, or undefined when they are none a model takes. */
export function imageTypeOf(bytes: Uint8Array): string | undefined {
  const starts = (...values: number[]) => values.every((value, at) => bytes[at] === value)
  const ascii = (from: number, text: string) => [...text].every((char, at) => bytes[from + at] === char.charCodeAt(0))
  if (starts(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) return 'image/png'
  if (starts(0xff, 0xd8, 0xff)) return 'image/jpeg'
  if (ascii(0, 'GIF87a') || ascii(0, 'GIF89a')) return 'image/gif'
  if (ascii(0, 'RIFF') && ascii(8, 'WEBP')) return 'image/webp'
  return undefined
}

function megabytes(bytes: number): string {
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
}

/** Reads one picture. Never throws: a picture that cannot be shown comes back with the reason. */
export async function loadImage(ref: ImageRef): Promise<LoadedImage> {
  const name = ref.name || ref.path
  const no = (reason: string): LoadedImage => ({ ok: false, name, reason })
  try {
    const stat = await fs.promises.stat(ref.path)
    if (!stat.isFile()) return no('it is not a file')
    // looked at before reading, so that a huge file is never taken into memory
    if (stat.size > MAX_IMAGE_BYTES) {
      return no(`it is ${megabytes(stat.size)}, and a model takes at most ${MAX_IMAGE_WORDS} in one picture`)
    }
    const file = await fs.promises.readFile(ref.path)
    // plain bytes, which is what the Language Model API asks for; the same memory, not a copy
    const data = new Uint8Array(file.buffer, file.byteOffset, file.byteLength)
    // the file's own first bytes, not its name and not what the app took it for
    const mimeType = imageTypeOf(data)
    if (!mimeType) return no('the file is not a PNG, JPEG, GIF or WebP picture')
    return { ok: true, name, mimeType, data }
  } catch (error) {
    const code = (error as NodeJS.ErrnoException | undefined)?.code
    if (code === 'ENOENT' || code === 'ENOTDIR') return no('the file is no longer there')
    return no(`the file could not be read (${code ?? (error instanceof Error ? error.message : String(error))})`)
  }
}

/** Reads the pictures in the order given. */
export function loadImages(refs: ImageRef[]): Promise<LoadedImage[]> {
  return Promise.all(refs.map(loadImage))
}

/**
 * What a model is told about a picture it cannot be shown, so that it says so instead of guessing
 * what the picture shows. One line, in brackets, after what the person wrote.
 */
export function notShownLine(name: string, reason: string): string {
  return `[The picture ${name} could not be shown to you: ${reason}.]`
}

/** What the person wrote, with a line after it for each picture the model is not shown. */
export function withNotShown(text: string, notShown: Array<{ name: string; reason: string }>): string {
  if (notShown.length === 0) return text
  const lines = notShown.map((picture) => notShownLine(picture.name, picture.reason)).join('\n')
  return text ? `${text}\n\n${lines}` : lines
}
