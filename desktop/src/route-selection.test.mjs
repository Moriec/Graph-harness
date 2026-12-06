import test from 'node:test';
import assert from 'node:assert/strict';
import { validRoute, selectConnection } from './route-selection.ts';

const saved = { connectionId: 'old', model: 'archived' };
const empty = { connectionId: '', model: '' };

test('keeps the existing pair through outage, deleted connection or removed model', () => {
  assert.equal(validRoute(saved, saved, false, undefined), true);
  assert.equal(validRoute(saved, saved, true, []), true);
  assert.equal(validRoute(empty, saved, false, undefined), true);
});

test('connection change clears models and needs a model in the chosen connection catalog', () => {
  const other = selectConnection('new', saved);
  assert.deepEqual(other, { connectionId: 'new', model: '' });
  assert.equal(validRoute(other, saved, true, [{ id: 'm' }]), false);
  assert.equal(validRoute({ ...other, model: 'archived' }, saved, true, [{ id: 'm' }]), false);
  assert.equal(validRoute({ ...other, model: 'm' }, saved, false, [{ id: 'm' }]), false);
  assert.equal(validRoute({ ...other, model: 'm' }, saved, true, undefined), false);
  assert.equal(validRoute({ ...other, model: 'm' }, saved, true, [{ id: 'm' }]), true);
  assert.deepEqual(selectConnection('old', saved), saved);
  assert.deepEqual(selectConnection('', saved), empty);
});
