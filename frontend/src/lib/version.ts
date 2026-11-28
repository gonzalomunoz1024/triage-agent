/** The Triage Bridge version built together with this page and committed in prebuilt/. */
export const BRIDGE_VERSION = '0.0.2'

/** True when dotted version `a` is lower than `b`; anything unparseable counts as not older. */
export function isOlder(a: string, b: string): boolean {
  const parse = (version: string) => version.split('.').map((part) => Number.parseInt(part, 10))
  const [left, right] = [parse(a), parse(b)]
  if (left.some(Number.isNaN) || right.some(Number.isNaN)) return false
  for (let i = 0; i < Math.max(left.length, right.length); i++) {
    const difference = (left[i] ?? 0) - (right[i] ?? 0)
    if (difference !== 0) return difference < 0
  }
  return false
}
