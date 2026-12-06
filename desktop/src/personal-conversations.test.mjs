import assert from 'node:assert/strict';
import test from 'node:test';
import * as conversations from './work-overview-model.ts';
import { browserRegression } from '../scripts/tests/browser-regression.mjs';

test('personal chat choices include the Telegram session and every independent conversation, excluding runs', () => {
  const sessions = [
    { id: 'a', runId: null }, { id: 'run-entry', runId: 'legacy' },
    { id: 'b', runId: null }, { id: 'c', runId: null }, { id: 'd', runId: null },
  ];
  const choices = conversations.personalChatChoices?.(sessions, 'a', { b: 'Планы', d: 'Планы' });
  assert.deepEqual(choices?.map(choice => choice.id), ['a', 'b', 'c', 'd']);
  assert.match(choices[0].label, /Telegram/);
  assert.match(choices[1].label, /Планы/);
  assert.equal(new Set(choices.map(choice => choice.label)).size, 4);
});

test('the first user message supplies a compact single-line conversation title', () => {
  assert.equal(conversations.personalChatTitle?.([
    { role: 'system', text: 'metadata' }, { role: 'user', text: '  \n' },
    { role: 'user', text: 'Мои\n   занятия' }, { role: 'user', text: 'Второе сообщение' },
  ]), 'Мои занятия');
});

browserRegression('personal chat retries, switches and sends preserve exact conversation identity', 'personal-conversations.html');
