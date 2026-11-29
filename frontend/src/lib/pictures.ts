import type { ImageUpload } from '../types/triage'

/** Pictures one message can carry, and how large each may be. The app refuses more. */
export const MAX_PICTURES = 10
export const MAX_PICTURE_BYTES = 10 * 1024 * 1024
/** What a model takes without trouble: the longest side in pixels, and the size of the file. */
const FIT_SIDE = 2048
const FIT_BYTES = 3.5 * 1024 * 1024

const TYPES = ['image/png', 'image/jpeg', 'image/gif', 'image/webp']
const BY_EXTENSION: Record<string, string> = { png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg', gif: 'image/gif', webp: 'image/webp' }

/**
 * A picture in the prompt box, before it is sent. It is kept as the person gave it, and, when that
 * is more than a model takes, also scaled down: which of the two goes depends on the agent the
 * message is sent to, and that can still change while the picture sits in the box.
 */
export interface Picture {
  name: string
  /** the picture as it was given: what the box shows, and what Devin is sent */
  dataUrl: string
  /** the same picture small enough for a model, when the original is not */
  fitted?: ImageUpload
  /** it is more than a model takes and cannot be scaled down, so only Devin can be sent it */
  devinOnly?: boolean
}

/** A picture that was read, or why it was not, in words for the person. */
export type Read = { picture: Picture } | { refused: string }

function megabytes(bytes: number): string {
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
}

function typeOf(blob: Blob, name: string): string | undefined {
  if (TYPES.includes(blob.type)) return blob.type
  // a file dragged from some places arrives without a type
  if (blob.type === '') return BY_EXTENSION[name.split('.').pop()?.toLowerCase() ?? '']
  return undefined
}

function asDataUrl(blob: Blob): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve(String(reader.result))
    reader.onerror = () => reject(reader.error ?? new Error('unreadable'))
    reader.readAsDataURL(blob)
  })
}

function decoded(url: string): Promise<HTMLImageElement> {
  return new Promise((resolve, reject) => {
    const image = new Image()
    image.onload = () => resolve(image)
    image.onerror = () => reject(new Error('not a picture'))
    image.src = url
  })
}

/** How many bytes a data URL's base64 stands for. */
function bytesOf(dataUrl: string): number {
  const base64 = dataUrl.slice(dataUrl.indexOf(',') + 1)
  return Math.floor((base64.length * 3) / 4)
}

function renamed(name: string, extension: string): string {
  const dot = name.lastIndexOf('.')
  return `${dot > 0 ? name.slice(0, dot) : name}.${extension}`
}

/**
 * The picture at no more than {@link FIT_SIDE} on its longest side and {@link FIT_BYTES} as a file. A
 * JPEG stays a JPEG and everything else becomes a PNG; one that is still too large as a PNG (a
 * photo, mostly) becomes a JPEG after all.
 */
function scaled(image: HTMLImageElement, name: string, type: string): ImageUpload | undefined {
  const factor = Math.min(1, FIT_SIDE / Math.max(image.naturalWidth, image.naturalHeight))
  const canvas = document.createElement('canvas')
  canvas.width = Math.max(1, Math.round(image.naturalWidth * factor))
  canvas.height = Math.max(1, Math.round(image.naturalHeight * factor))
  const context = canvas.getContext('2d')
  if (!context) return undefined
  context.imageSmoothingQuality = 'high'
  context.drawImage(image, 0, 0, canvas.width, canvas.height)
  const jpeg = type === 'image/jpeg'
  const first = jpeg ? canvas.toDataURL('image/jpeg', 0.9) : canvas.toDataURL('image/png')
  if (bytesOf(first) <= FIT_BYTES) return { name: renamed(name, jpeg ? 'jpg' : 'png'), dataUrl: first }
  // a JPEG has no see-through parts: what was see-through is white, not black
  const flat = document.createElement('canvas')
  flat.width = canvas.width
  flat.height = canvas.height
  const paint = flat.getContext('2d')
  if (!paint) return undefined
  paint.fillStyle = '#ffffff'
  paint.fillRect(0, 0, flat.width, flat.height)
  paint.drawImage(canvas, 0, 0)
  return { name: renamed(name, 'jpg'), dataUrl: flat.toDataURL('image/jpeg', 0.85) }
}

/**
 * Reads one file the person dropped, pasted or picked.
 *
 * @param forDevin the message goes to Devin as things stand, which takes any picture as it is
 */
export async function readPicture(file: Blob, name: string, forDevin: boolean): Promise<Read> {
  const type = typeOf(file, name)
  if (!type) return { refused: `${name} is not a picture this app takes. It takes PNG, JPEG, GIF and WebP.` }
  if (file.size > MAX_PICTURE_BYTES) return { refused: `${name} is ${megabytes(file.size)}. A picture can be 10 MB at most.` }
  let dataUrl: string
  try {
    dataUrl = await asDataUrl(file)
  } catch {
    return { refused: `${name} could not be read.` }
  }
  // a type the file itself did not say is written into the address, so the app knows what it was sent
  if (file.type !== type) dataUrl = `data:${type};base64,${dataUrl.slice(dataUrl.indexOf(',') + 1)}`
  if (type === 'image/gif') {
    // scaling an animation would keep its first frame only, so it goes as it is or not at all
    if (file.size <= FIT_BYTES) return { picture: { name, dataUrl } }
    return forDevin
      ? { picture: { name, dataUrl, devinOnly: true } }
      : { refused: `${name} is a GIF of ${megabytes(file.size)}. A GIF can be 3.5 MB at most, because it cannot be scaled down.` }
  }
  let image: HTMLImageElement
  try {
    image = await decoded(dataUrl)
  } catch {
    return { refused: `${name} could not be read as a picture.` }
  }
  if (Math.max(image.naturalWidth, image.naturalHeight) <= FIT_SIDE && file.size <= FIT_BYTES) return { picture: { name, dataUrl } }
  const fitted = scaled(image, name, type)
  // a page that cannot draw sends the picture as it is; the app still takes up to 10 MB
  return { picture: fitted ? { name, dataUrl, fitted } : { name, dataUrl } }
}

/** A picture that was sent before and is put back into the box, read again from what was sent. */
export async function rereadPicture(image: ImageUpload, forDevin: boolean): Promise<Read> {
  try {
    const blob = await (await fetch(image.dataUrl)).blob()
    return await readPicture(blob, image.name, forDevin)
  } catch {
    return { refused: `${image.name} could not be read.` }
  }
}

/** The picture as it is sent: as it was given for Devin, small enough for a model for every other agent. */
export function toSend(picture: Picture, toDevin: boolean): ImageUpload {
  if (toDevin || !picture.fitted) return { name: picture.name, dataUrl: picture.dataUrl }
  return picture.fitted
}
