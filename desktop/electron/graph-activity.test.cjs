const assert = require('node:assert/strict');
const { test } = require('node:test');
const question = { id: 'q1', originSessionId: 'session-one', targetAgentId: 'test', text: 'Повторный клик проверен?', status: 'waiting' };

test('only an outstanding question from the selected session explains its wait', async () => {
  const { foldActivity } = await import('../src/graph-activity.ts');
  const before = { questions: new Map(), states: new Map() };
  const page = [
    { type: 'question.opened', data: question },
    { type: 'session.state_changed', data: { sessionId: 'session-two', status: 'waiting' } },
  ];
  const opened = foldActivity(before, page);
  assert.equal(opened.questions.get('session-one').text, question.text);
  assert.equal(opened.questions.has('session-two'), false);
  assert.equal(opened.states.get('session-two'), 'waiting');
  const blocked = foldActivity(opened, [{ type: 'question.blocked', data: { ...question, status: 'blocked', blockReason: 'question_link_revoked' } }]);
  assert.equal(blocked.questions.get('session-one').status, 'blocked');
  assert.equal(blocked.questions.get('session-one').blockReason, 'question_link_revoked');
  const answered = foldActivity(blocked, [{ type: 'question.answered', data: { ...question, status: 'answered' } }]);
  assert.equal(answered.questions.has('session-one'), false);
});

test('links the task by session identity even when another run shares the same agent', async () => {
  const { sessionTasks } = await import('../src/graph-activity.ts');
  const tasks = [
    { id: 'mine', runId: 'run-a', sessionId: 'a', authorSessionId: 'owner' },
    { id: 'theirs', runId: 'run-b', sessionId: 'b', authorSessionId: 'a-different-session' },
    { id: 'outgoing', runId: 'run-a', sessionId: 'b', authorSessionId: 'a' },
  ];
  assert.deepEqual(sessionTasks('a', tasks).map(x => x.id), ['mine', 'outgoing']);
});
