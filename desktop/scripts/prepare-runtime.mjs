import { stageGoogleClient } from './stage-google-client.mjs';
import { spawnSync } from 'node:child_process';
import { copyFileSync, existsSync, lstatSync, mkdirSync, realpathSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const desktop = realpathSync(fileURLToPath(new URL('../', import.meta.url)));
const jar = fileURLToPath(new URL('../../backend/target/harness-backend.jar', import.meta.url));
const javaHome = process.env.JAVA_HOME;
if (!javaHome || !existsSync(jar)) {
  throw new Error('Set JAVA_HOME to JDK 25 and run mvn -f backend/pom.xml package first.');
}

const bundle = join(desktop, '.bundle');
mkdirSync(bundle, { recursive: true });
if (realpathSync(bundle) !== bundle) throw new Error('The bundle directory must stay inside desktop.');

stageGoogleClient(bundle, process.env.GRAPH_HARNESS_BUNDLE_GOOGLE_CLIENT_FILE);

const runtime = join(bundle, 'runtime');
if (lstatSync(runtime, { throwIfNoEntry: false })) {
  if (realpathSync(runtime) !== runtime) throw new Error('The runtime directory must stay inside .bundle.');
  rmSync(runtime, { recursive: true });
}

const jlink = join(javaHome, 'bin', process.platform === 'win32' ? 'jlink.exe' : 'jlink');
const result = spawnSync(jlink, [
  '--add-modules', 'java.se,jdk.crypto.ec,jdk.httpserver,jdk.management,jdk.unsupported,jdk.zipfs',
  '--strip-debug',
  '--no-header-files',
  '--no-man-pages',
  '--output', runtime,
], { stdio: 'inherit', windowsHide: true });
if (result.error) throw result.error;
if (result.status !== 0) throw new Error(`jlink exited with code ${result.status}`);

copyFileSync(jar, join(bundle, 'harness-backend.jar'));

await import('./prepare-llm-runtime.mjs');
