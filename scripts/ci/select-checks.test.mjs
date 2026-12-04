import assert from 'node:assert/strict';
import test from 'node:test';
import { selectChecks } from './select-checks.mjs';

test('React-only changes skip Java and desktop packaging', () => {
  assert.deepEqual(selectChecks(['desktop/src/main.tsx']), {
    backend: false, frontend: true, package: false,
  });
});

test('Java-only changes skip frontend and desktop packaging', () => {
  assert.deepEqual(selectChecks(['backend/src/main/java/dev/graphharness/GraphScheduler.java']), {
    backend: true, frontend: false, package: false,
  });
});

test('shared contracts and CI changes run all checks', () => {
  for (const path of ['protocol/openapi.yaml', '.github/workflows/ci.yml', 'scripts/ci/select-checks.mjs']) {
    assert.deepEqual(selectChecks([path]), {
      backend: true, frontend: true, package: true,
    });
  }
});

test('desktop runtime changes exercise the packaged app', () => {
  assert.deepEqual(selectChecks(['desktop/electron/main.cjs']), {
    backend: false, frontend: true, package: true,
  });
});

test('Java startup changes exercise the packaged app', () => {
  assert.deepEqual(selectChecks(['backend/src/main/java/dev/graphharness/HarnessApplication.java']), {
    backend: true, frontend: false, package: true,
  });
});

test('documentation and mixed component changes select the expected jobs', () => {
  assert.deepEqual(selectChecks(['README.md', 'docs/architecture.md']), {
    backend: false, frontend: false, package: false,
  });
  assert.deepEqual(selectChecks(['desktop/src/main.tsx', 'backend/src/main/resources/application.properties']), {
    backend: true, frontend: true, package: true,
  });
});

test('a change to the root gitignore does not rebuild the application', () => {
  assert.deepEqual(selectChecks(['.gitignore']), {
    backend: false, frontend: false, package: false,
  });
  assert.deepEqual(selectChecks(['.gitignore', 'desktop/src/main.tsx']), {
    backend: false, frontend: true, package: false,
  });
});

test('an unknown path or a missing diff runs all checks', () => {
  for (const paths of [['build-config.json'], null]) {
    assert.deepEqual(selectChecks(paths), {
      backend: true, frontend: true, package: true,
    });
  }
});
