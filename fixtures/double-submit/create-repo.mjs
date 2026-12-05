import { execFileSync } from 'node:child_process';
import { copyFile, mkdir } from 'node:fs/promises';
import { join, resolve } from 'node:path';

if (process.argv.length !== 3) {
  console.error('Usage: node create-repo.mjs <new-directory>');
  process.exit(1);
}

const target = resolve(process.argv[2]);
try {
  await mkdir(target);
} catch (error) {
  if (error.code !== 'EEXIST') throw error;
  console.error(`Destination already exists: ${target}`);
  process.exit(1);
}

const files = ['index.html', 'server.mjs'];
for (const file of files) {
  await copyFile(new URL(`./seed/${file}`, import.meta.url), join(target, file));
}

function git(...args) {
  execFileSync('git', args, {
    cwd: target,
    stdio: 'inherit',
    env: {
      ...process.env,
      GIT_AUTHOR_NAME: 'Graph Harness Fixture',
      GIT_AUTHOR_EMAIL: 'fixture@example.invalid',
      GIT_AUTHOR_DATE: '2000-01-01T00:00:00Z',
      GIT_COMMITTER_NAME: 'Graph Harness Fixture',
      GIT_COMMITTER_EMAIL: 'fixture@example.invalid',
      GIT_COMMITTER_DATE: '2000-01-01T00:00:00Z',
    },
  });
}

git('init', '--quiet', '--initial-branch=main', '--object-format=sha1', '--template=');
git('-c', 'core.autocrlf=false', 'add', '--', ...files);
git('-c', 'commit.gpgsign=false', '-c', 'core.hooksPath=.git/hooks',
    'commit', '--quiet', '-m', 'test: add reproducible double-submit baseline');
console.log(target);
