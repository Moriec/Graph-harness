import { browserRegression } from '../scripts/tests/browser-regression.mjs';

browserRegression('selects and applies the displayed team and version after checking access and revision',
  'project-preset-workflow.html');
