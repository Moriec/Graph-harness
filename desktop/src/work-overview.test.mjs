import assert from 'node:assert/strict';
import test from 'node:test';
import { taskConversation, applicableRound, restoreProject } from './work-overview-model.ts';

test('open the task assignee or author in that exact run', () => {
  const sessions = [
    { id: 'a', runId: 'one', agentId: 'dev' },
    { id: 'b', runId: 'two', agentId: 'dev' },
    { id: 'owner', runId: 'two', agentId: 'lead' },
  ];
  const task = { runId: 'two', sessionId: 'b', authorSessionId: 'owner', assigneeAgentId: 'dev' };
  assert.equal(taskConversation(task, sessions)?.id, 'b');
  assert.equal(taskConversation({ ...task, sessionId: null }, sessions)?.id, 'owner');
  assert.equal(taskConversation({ ...task, sessionId: 'a' }, sessions), undefined);
});
test('only the latest accepted review for the current unapplied pair is actionable', () => {
  const round = { id: 'r', state: 'accepted', pair: { patchVersion: 2, criteriaVersion: 3 } };
  const view = { rounds: [round], patches: [{ version: 2 }], criteria: [{ version: 3 }], application: null };
  assert.equal(applicableRound(view)?.id, 'r');
  assert.equal(applicableRound({ ...view, rounds: [round, { ...round, state: 'returned' }] }), undefined);
  assert.equal(applicableRound({ ...view, patches: [{ version: 4 }] }), undefined);
  assert.equal(applicableRound({ ...view, application: { roundId: 'r' } }), undefined);
});
test('restore only a listed project and use the sole project when there is no remembered choice', () => {
  assert.equal(restoreProject([{ id: 'a' }, { id: 'b' }], 'b'), 'b');
  assert.equal(restoreProject([{ id: 'a' }, { id: 'b' }], 'deleted'), '');
  assert.equal(restoreProject([{ id: 'a' }], ''), 'a');
});
