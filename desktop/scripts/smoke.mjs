import { spawnSync } from 'node:child_process';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const output = fileURLToPath(new URL('../out/', import.meta.url));
const directory = join(output, `Graph Harness-${process.platform}-${process.arch}`);
const executable = process.platform === 'win32'
  ? join(directory, 'graph-harness.exe')
  : join(directory, 'Graph Harness.app', 'Contents', 'MacOS', 'graph-harness');

const result = spawnSync(executable, ['--smoke-test'], {
  encoding: 'utf8',
  timeout: 60_000,
  windowsHide: true,
});
if (result.stdout) process.stdout.write(result.stdout);
if (result.stderr) process.stderr.write(result.stderr);
if (result.error) throw result.error;
if (result.status !== 0 || !result.stdout.includes('HARNESS_SMOKE_OK')) {
  throw new Error(`Packaged desktop smoke test failed (exit code ${result.status})`);
}
