// Bundles the extension (and the fake bridge and fake Claude Code used for testing) into single files,
// so the .vsix needs no node_modules. `ws` is bundled; its optional native add-ons are not.
import { build } from 'esbuild'

const common = {
  bundle: true,
  platform: 'node',
  target: 'node18',
  format: 'cjs',
  sourcemap: false,
  logLevel: 'info',
  external: ['vscode', 'bufferutil', 'utf-8-validate'],
}

await build({ ...common, entryPoints: ['src/extension.ts'], outfile: 'dist/extension.js' })
await build({ ...common, entryPoints: ['src/fake/fakeBridge.ts'], outfile: 'dist/fake-bridge.js' })
await build({ ...common, entryPoints: ['src/fake/fakeClaude.ts'], outfile: 'dist/fake-claude.js' })
