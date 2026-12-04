import { execFileSync, spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

const objectId = /^(?:[0-9a-f]{40}|[0-9a-f]{64})$/;
const format = 'Use "feat: title" or "fix: title".';

export function validCommitTitle(message) {
  const [firstLine] = message.split('\n', 1);
  return /^(feat|fix): \S/.test(firstLine);
}

function git(...args) {
  return execFileSync('git', args, { encoding: 'utf8' });
}

function commitsBetween(base, head) {
  if (!objectId.test(head) || (base && !objectId.test(base))) {
    throw new Error('Expected Git object IDs.');
  }
  const range = base ? `${base}..${head}` : head;
  return git('rev-list', range, '--').split(/\s+/).filter(Boolean);
}

function checkCommits(commits) {
  const rejected = [];
  for (const sha of commits) {
    const message = git('show', '-s', '--no-notes', '--no-show-signature', '--format=%B', sha, '--');
    if (!validCommitTitle(message)) rejected.push(sha.slice(0, 12));
  }
  if (rejected.length) {
    throw new Error(`Invalid commit titles in ${rejected.join(', ')}. ${format}`);
  }
}

function checkPush(updates) {
  const commits = new Set();
  for (const line of updates.trim().split('\n').filter(Boolean)) {
    const [, head, , remote] = line.trim().split(/\s+/);
    if (!objectId.test(head) || !objectId.test(remote)) throw new Error('Invalid pre-push input.');
    if (/^0+$/.test(head)) continue;

    const hasRemoteCommit = !/^0+$/.test(remote)
      && spawnSync('git', ['cat-file', '-e', `${remote}^{commit}`], { stdio: 'ignore' }).status === 0;
    for (const sha of commitsBetween(hasRemoteCommit ? remote : '', head)) commits.add(sha);
  }
  checkCommits(commits);
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  const [, , mode, first, second] = process.argv;
  try {
    switch (mode) {
      case 'file':
        if (!validCommitTitle(readFileSync(first, 'utf8'))) throw new Error(format);
        break;
      case 'range':
        if (!first) throw new Error('Expected the base commit.');
        checkCommits(commitsBetween(first, second));
        break;
      case 'push':
        checkPush(readFileSync(0, 'utf8'));
        break;
      default:
        throw new Error('Expected file, range or push mode.');
    }
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
