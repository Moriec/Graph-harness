import assert from 'node:assert/strict';
import test from 'node:test';
import { validCommitTitle } from './check-commit-messages.mjs';

test('accepts feat and fix titles, including a body and Cyrillic', () => {
  for (const message of ['feat: add a graph', 'fix: восстановить запуск\n\nDetails']) {
    assert.equal(validCommitTitle(message), true, message);
  }
});

test('rejects empty titles, other prefixes and prefixes on later lines', () => {
  for (const message of [
    'docs: update the README',
    'Feat: add a graph',
    'feat(graph): add a role',
    'fix: ',
    'fix:  \nDescription',
    'fix:no space',
    'subject\nfix: lower line',
  ]) {
    assert.equal(validCommitTitle(message), false, message);
  }
});
