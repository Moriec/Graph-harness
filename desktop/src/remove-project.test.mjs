import { browserRegression } from '../scripts/tests/browser-regression.mjs';

browserRegression('removes repository projects from the sidebar and preserves selection across refreshes', 'remove-project.html');
