import { spawnSync } from 'node:child_process';
import { appendFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

const allChecks = { backend: true, frontend: true, package: true };

export function selectChecks(paths) {
  if (paths === null) return { ...allChecks };

  const checks = { backend: false, frontend: false, package: false };
  for (const path of paths) {
    if (path === '.gitignore' || path === 'README.md' || path.startsWith('docs/')) continue;

    if (path.startsWith('backend/')) {
      checks.backend = true;
      if (path === 'backend/pom.xml'
          || path.endsWith('/HarnessApplication.java')
          || path.startsWith('backend/src/main/resources/')) {
        checks.package = true;
      }
    } else if (path.startsWith('desktop/')) {
      checks.frontend = true;
      if (!path.startsWith('desktop/src/') && path !== 'desktop/index.html') {
        checks.package = true;
      }
    } else {
      return { ...allChecks };
    }
  }
  return checks;
}

function changedFiles({ CI_BASE_SHA, CI_HEAD_SHA, CI_EVENT }) {
  const commit = /^[0-9a-f]{40,64}$/;
  if (!commit.test(CI_BASE_SHA ?? '') || !commit.test(CI_HEAD_SHA ?? '')) {
    return null;
  }

  const range = CI_EVENT === 'pull_request'
    ? [`${CI_BASE_SHA}...${CI_HEAD_SHA}`]
    : [CI_BASE_SHA, CI_HEAD_SHA];
  // Treat renames as removal plus addition so both component paths are checked.
  const diff = spawnSync('git', ['diff', '--name-only', '--no-renames', '-z', ...range, '--'], {
    encoding: 'utf8',
    maxBuffer: 8 * 1024 * 1024,
  });
  if (diff.status !== 0) {
    console.warn('Git diff unavailable; running all checks.');
    return null;
  }
  return diff.stdout.split('\0').filter(Boolean);
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  const checks = selectChecks(changedFiles(process.env));
  const output = Object.entries(checks).map(([name, run]) => `${name}=${run}\n`).join('');
  if (process.env.GITHUB_OUTPUT) appendFileSync(process.env.GITHUB_OUTPUT, output);
  process.stdout.write(output);
}
