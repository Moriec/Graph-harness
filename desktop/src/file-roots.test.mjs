import { parseDirectories } from './file-roots.ts';
import { templateConfiguration } from './agent-template-api.ts';
import assert from 'node:assert/strict';
import test from 'node:test';

test('folder restrictions never implicitly become whole-project access', () => {
  for (const text of ['', '.', '..', '../x', 'src/../private', '/tmp', 'C:\\folder', 'src//lib', 'src/.. ']) {
    assert.equal(parseDirectories(text), null);
  }
  assert.deepEqual(parseDirectories('src\\ui\ntests\nsrc/ui'), ['src/ui', 'tests']);
  assert.deepEqual(templateConfiguration({ fileRoots: null }).fileRoots, []);
  assert.deepEqual(templateConfiguration({ fileRoots: [] }).fileRoots, []);
  assert.equal(templateConfiguration({}).fileRoots, undefined);
});
