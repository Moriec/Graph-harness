const { createHash, randomBytes } = require('node:crypto');
const { createServer } = require('node:http');

const scopes = ['calendar.events.owned', 'calendar.freebusy'].map(s => 'https://www.googleapis.com/auth/' + s);
const failed = 'Не удалось завершить вход в Google. Повторите подключение.';
class SignInError extends Error {}

function calendarSignIn({ router, store, openExternal, fetchToken = fetch, timeoutMs = 5 * 60_000 }) {
  let pending;
  let lastError;

  function assertLocal(id) {
    const target = router.target();
    if (target.mode !== 'local' || target.id !== id) throw new SignInError('Выберите локальную службу для входа в Google.');
  }

  function finish(attempt, error) {
    if (pending !== attempt) return;
    clearTimeout(attempt.timer);
    attempt.controller.abort();
    attempt.server?.close();
    pending = undefined;
    lastError = error ? { id: attempt.id, message: error } : undefined;
  }

  async function status(id) {
    const { connected, managedExternally } = await router.invokeKernel(id, 'calendarConnection');
    const local = router.target().mode === 'local' && router.target().id === id;
    const clientConfigured = local && Boolean(pending?.config || await store.configured());
    return { connected, managedExternally, clientConfigured, signingIn: pending?.id === id,
      ...(lastError?.id === id ? { error: lastError.message } : {}) };
  }

  async function startBrowser(attempt, imported) {
    const { config, id } = attempt;
    const state = randomBytes(32).toString('base64url');
    const verifier = randomBytes(48).toString('base64url');
    let redirect;
    let consumed = false;

    const server = createServer(async (req, res) => {
      res.setHeader('Cache-Control', 'no-store');
      res.setHeader('Referrer-Policy', 'no-referrer');
      res.setHeader('Content-Type', 'text/plain; charset=utf-8');
      res.setHeader('Connection', 'close');
      const path = req.url.split('?', 1)[0];
      const q = new URLSearchParams(req.url.slice(path.length + 1));
      if (req.method !== 'GET' || path !== '/' || req.headers.host !== new URL(redirect).host ||
          consumed || pending !== attempt || q.get('state') !== state) {
        res.writeHead(400).end('Недействительный запрос.');
        return;
      }
      consumed = true;
      clearTimeout(attempt.timer);
      try {
        assertLocal(id);
        if (q.get('error') === 'access_denied') throw new SignInError('Вход в Google отменён.');
        if (q.has('error') || !q.get('code')) throw Error();
        const response = await fetchToken('https://oauth2.googleapis.com/token', {
          method: 'POST', redirect: 'error',
          signal: AbortSignal.any([attempt.controller.signal, AbortSignal.timeout(20_000)]),
          body: new URLSearchParams({ client_id: config.clientId, client_secret: config.clientSecret,
            grant_type: 'authorization_code', code: q.get('code'), code_verifier: verifier, redirect_uri: redirect }),
        });
        if (!response.ok) throw Error();
        const token = await response.json();
        if (typeof token.refresh_token !== 'string' || !token.refresh_token.trim()) throw Error();
        if (typeof token.scope !== 'string' || !scopes.every(scope => token.scope.split(' ').includes(scope))) {
          throw new SignInError('Разрешите оба запрошенных доступа к календарю и повторите вход.');
        }
        assertLocal(id);
        if (pending !== attempt) throw Error();
        if (imported) await store.remember(config);
        if (pending !== attempt) throw Error();
        assertLocal(id);
        await router.invokeKernel(id, 'saveCalendarConnection', { ...config, refreshToken: token.refresh_token });
        res.end('Google Calendar подключён. Вернитесь в Graph Harness.');
        finish(attempt);
      } catch (error) {
        const message = error instanceof SignInError ? error.message : failed;
        res.writeHead(400).end(message + ' Вернитесь в Graph Harness.');
        finish(attempt, message);
      }
    });
    attempt.server = server;
    await new Promise((resolve, reject) => {
      server.once('error', reject);
      server.listen(0, '127.0.0.1', resolve);
    });
    redirect = 'http://127.0.0.1:' + server.address().port;
    const query = new URLSearchParams({ client_id: config.clientId, response_type: 'code', redirect_uri: redirect,
      scope: scopes.join(' '), state, access_type: 'offline', prompt: 'consent', code_challenge_method: 'S256',
      code_challenge: createHash('sha256').update(verifier).digest('base64url') });
    assertLocal(id);
    attempt.timer = setTimeout(() => finish(attempt, 'Время ожидания входа истекло. Повторите подключение.'), timeoutMs);
    await openExternal('https://accounts.google.com/o/oauth2/v2/auth?' + query);
  }

  async function connect(id) {
    assertLocal(id);
    if (pending?.id === id) return status(id);
    if (pending) finish(pending);
    const attempt = { id, controller: new AbortController() };
    pending = attempt;
    lastError = undefined;
    try {
      const current = await router.invokeKernel(id, 'calendarConnection');
      if (current.managedExternally) throw new SignInError('Подключением управляет администратор службы.');
      assertLocal(id);
      const existing = await store.load();
      attempt.config = existing || await store.choose();
      assertLocal(id);
      if (attempt !== pending) throw Error();
      if (!attempt.config) {
        finish(attempt);
        return { ...current, clientConfigured: false, signingIn: false };
      }
      await startBrowser(attempt, !existing);
      if (pending === attempt) return { ...current, clientConfigured: true, signingIn: true };
    } catch (error) {
      const message = error instanceof SignInError ? error.message : failed;
      finish(attempt, message);
      throw new Error(message);
    }
    return status(id);
  }

  return { status, connect, dispose() { if (pending) finish(pending); } };
}

module.exports = { calendarSignIn, SignInError };
