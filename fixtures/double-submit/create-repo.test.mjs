import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtemp, rm, writeFile, readFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const initializer = fileURLToPath(new URL('./create-repo.mjs', import.meta.url));

test('creates a clean standalone Git baseline', async (t) => {
  const temp = await mkdtemp(join(tmpdir(), 'form-fixture-'));
  t.after(() => rm(temp, { recursive: true, force: true }));
  const target = join(temp, 'fresh repository');
  const result = spawnSync(process.execPath, [initializer, target], { encoding: 'utf8' });
  assert.equal(result.status, 0, result.stderr);
  const git = (...args) => {
    const command = spawnSync('git', ['-C', target, ...args], { encoding: 'utf8' });
    assert.equal(command.status, 0, command.stderr);
    return command.stdout.trim();
  };

  assert.equal(git('rev-list', '--count', 'HEAD'), '1');
  assert.equal(git('status', '--porcelain'), '');
  assert.equal(git('ls-files'), 'index.html\nserver.mjs');
  const secondTarget = join(temp, 'another repository');
  const second = spawnSync(process.execPath, [initializer, secondTarget], {
    encoding: 'utf8',
    env: { ...process.env, GIT_AUTHOR_DATE: '2002-01-02T03:04:05Z', GIT_COMMITTER_DATE: '2002-01-02T03:04:05Z' },
  });
  assert.equal(second.status, 0, second.stderr);
  assert.equal(git('rev-parse', 'HEAD'), git('-C', secondTarget, 'rev-parse', 'HEAD'));
});

test('refuses to modify an existing directory', async (t) => {
  const target = await mkdtemp(join(tmpdir(), 'form-fixture-'));
  t.after(() => rm(target, { recursive: true, force: true }));
  const file = join(target, 'index.html');
  await writeFile(file, 'Existing form');
  const result = spawnSync(process.execPath, [initializer, target], { encoding: 'utf8' });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /already exists/i);
  assert.equal(await readFile(file, 'utf8'), 'Existing form');
});
