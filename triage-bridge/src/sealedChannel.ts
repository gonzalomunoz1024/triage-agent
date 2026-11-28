import { createCipheriv, createDecipheriv, createHmac, timingSafeEqual } from 'node:crypto'

/**
 * The secure pairing between the extension and the app (protocol 2). Mirrored in the app's
 * BridgeToken and SealedChannel classes; change both together.
 *
 * Neither side ever sends the pairing token. The extension proves it holds it with an HMAC over a
 * nonce of its own, the app answers with an HMAC over both nonces, and both derive a session key
 * from the same inputs. Every frame after that is sealed with AES-256-GCM, so a program that only
 * listens on the app's port, or relays in the middle, can neither read nor forge anything.
 */
const CLIENT_LABEL = 'triage-bridge client v2|'
const APP_LABEL = 'triage-bridge app v2|'
const KEY_LABEL = 'triage-bridge key v2|'
const NONCE_BYTES = 12
const TAG_BYTES = 16

const hmac = (token: string, message: string) => createHmac('sha256', token).update(message, 'utf8').digest()

/** What the extension sends in the handshake to show it holds the token. */
export function clientProof(token: string, clientNonce: string): string {
  return hmac(token, CLIENT_LABEL + clientNonce).toString('hex')
}

/** Whether the app's welcome shows that it holds the token too. Constant-time. */
export function appProofMatches(token: string, clientNonce: string, serverNonce: string, proofHex: string): boolean {
  const expected = hmac(token, `${APP_LABEL}${clientNonce}|${serverNonce}`)
  const presented = Buffer.from(proofHex, 'hex')
  return presented.length === expected.length && timingSafeEqual(presented, expected)
}

export function appProof(token: string, clientNonce: string, serverNonce: string): string {
  return hmac(token, `${APP_LABEL}${clientNonce}|${serverNonce}`).toString('hex')
}

export function sessionKey(token: string, clientNonce: string, serverNonce: string): Buffer {
  return hmac(token, `${KEY_LABEL}${clientNonce}|${serverNonce}`)
}

/**
 * One end of a sealed connection. A frame is base64(nonce || ciphertext || tag); the nonce is a
 * direction tag plus a counter and is also bound in as associated data, so a frame that is
 * altered, replayed, reordered or sent back the other way fails to open.
 */
export class SealedChannel {
  private sent = 0n
  private received = 0n

  private constructor(
    private readonly key: Buffer,
    private readonly sendTag: string,
    private readonly receiveTag: string,
  ) {}

  /** The extension's end. */
  static forBridge(key: Buffer): SealedChannel {
    return new SealedChannel(key, 'c2s:', 's2c:')
  }

  /** The app's end; used by tests to play the other side. */
  static forApp(key: Buffer): SealedChannel {
    return new SealedChannel(key, 's2c:', 'c2s:')
  }

  seal(plaintext: string): string {
    const nonce = nonceFor(this.sendTag, this.sent++)
    const cipher = createCipheriv('aes-256-gcm', this.key, nonce)
    cipher.setAAD(nonce)
    const sealed = Buffer.concat([cipher.update(plaintext, 'utf8'), cipher.final()])
    return Buffer.concat([nonce, sealed, cipher.getAuthTag()]).toString('base64')
  }

  /** Throws when the frame is not the next one the other side sealed. */
  open(frame: string): string {
    const bytes = Buffer.from(frame, 'base64')
    const expected = nonceFor(this.receiveTag, this.received)
    if (bytes.length < NONCE_BYTES + TAG_BYTES || !bytes.subarray(0, NONCE_BYTES).equals(expected)) {
      throw new Error('frame is out of order or from the wrong side')
    }
    const decipher = createDecipheriv('aes-256-gcm', this.key, expected)
    decipher.setAAD(expected)
    decipher.setAuthTag(bytes.subarray(bytes.length - TAG_BYTES))
    const plaintext = Buffer.concat([decipher.update(bytes.subarray(NONCE_BYTES, bytes.length - TAG_BYTES)), decipher.final()])
    this.received++
    return plaintext.toString('utf8')
  }
}

function nonceFor(directionTag: string, counter: bigint): Buffer {
  const nonce = Buffer.alloc(NONCE_BYTES)
  nonce.write(directionTag, 0, 'ascii')
  nonce.writeBigUInt64BE(counter, 4)
  return nonce
}
