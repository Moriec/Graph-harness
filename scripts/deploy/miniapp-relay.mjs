// Run behind an SSH loopback forward. Only the Telegram Mini App is exposed.
import http from 'node:http';
import { createHmac, randomBytes, timingSafeEqual } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { pipeline } from 'node:stream/promises';
import { spawn } from 'node:child_process';
import { pathToFileURL } from 'node:url';

const staticPaths = new Set(['/miniapp/', '/miniapp/app.js', '/miniapp/style.css']);
const apiPaths = new Set(['/miniapp/overview', '/miniapp/conversation', '/miniapp/message']);
const maxRequest = 32_768;

class HttpError extends Error {
  constructor(status) {
    super();
    this.status = status;
  }
}

async function body(req, limit) {
  const chunks = [];
  let size = 0;
  for await (const chunk of req.iterator({ destroyOnReturn: false })) {
    size += chunk.length;
    if (size > limit) throw new HttpError(413);
    chunks.push(chunk);
  }
  return Buffer.concat(chunks, size);
}

function localRequest(port, agent, method, path, headers, payload, expectedSocket) {
  return new Promise((resolve, reject) => {
    const req = http.request({ hostname: '127.0.0.1', port, agent, method, path, headers }, resolve);
    req.once('error', reject);
    req.setTimeout(expectedSocket ? 300_000 : 3_000, () => req.destroy(new Error('Service timeout')));
    req.once('socket', socket => {
      if (expectedSocket && socket !== expectedSocket) {
        req.destroy(new Error('Service connection changed'));
      } else {
        req.end(payload);
      }
    });
  });
}

export function relay(profile) {
  const server = http.createServer(async (req, res) => {
    let agent;
    try {
      const isRead = req.method === 'GET' && staticPaths.has(req.url);
      const isPost = req.method === 'POST' && apiPaths.has(req.url);
      if (!isRead && !isPost) throw new HttpError(404);
      if (isPost && (req.headers['content-type'] ?? '').split(';')[0].trim().toLowerCase() !== 'application/json') {
        throw new HttpError(415);
      }
      if (Number(req.headers['content-length']) > maxRequest) throw new HttpError(413);
      const payload = await body(req, isPost ? maxRequest : 0);
      const marker = (await readFile(join(profile, 'service.port'), 'utf8')).trim();
      if (!/^\d{1,5}$/.test(marker) || +marker < 1 || +marker > 65535) throw new Error('Invalid service port');
      const token = (await readFile(join(profile, 'client-token'), 'utf8')).trim();
      const nonce = randomBytes(32).toString('hex');
      agent = new http.Agent({ keepAlive: true, maxSockets: 1 });
      const proof = await localRequest(+marker, agent, 'GET', '/api/v1/service/challenge', { 'X-Harness-Challenge': nonce });
      const socket = proof.socket;
      const expected = createHmac('sha256', token).update(nonce).digest('hex');
      if (proof.statusCode !== 200 || proof.headers['content-length'] !== '64' ||
          !timingSafeEqual(Buffer.from(expected), await body(proof, 64))) throw new Error('Service identity mismatch');
      const headers = isPost ? { 'Content-Type': 'application/json', 'Content-Length': payload.length } : {};
      const response = await localRequest(+marker, agent, req.method, req.url, headers, payload, socket);
      const out = { 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff', 'Referrer-Policy': 'no-referrer' };
      for (const name of ['content-type', 'content-security-policy', 'permissions-policy']) {
        if (response.headers[name]) out[name] = response.headers[name];
      }
      res.writeHead(response.statusCode, out);
      await pipeline(response, res);
    } catch (e) {
      if (!res.headersSent) res.writeHead(e instanceof HttpError ? e.status : 503, { 'Cache-Control': 'no-store', Connection: 'close' });
      res.end();
    } finally {
      agent?.destroy();
    }
  });
  server.requestTimeout = 30_000;
  server.headersTimeout = 15_000;
  server.maxConnections = 32;
  return server;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const [profile, key, destination, port] = process.argv.slice(2);
  if (!profile || !key || !destination || !/^\d{1,5}$/.test(port) || +port < 1 || +port > 65535) {
    throw new Error('Expected profile directory, SSH key, user@host and remote loopback port');
  }
  const server = relay(profile);
  server.listen(0, '127.0.0.1', () => {
    const ssh = spawn('/usr/bin/ssh', ['-F', '/dev/null', '-i', key, '-o', 'IdentitiesOnly=yes',
      '-o', 'BatchMode=yes', '-o', 'StrictHostKeyChecking=yes', '-o', 'ExitOnForwardFailure=yes',
      '-o', 'ConnectTimeout=10', '-o', 'ServerAliveInterval=20', '-o', 'ServerAliveCountMax=3',
      '-NT', '-R', '127.0.0.1:' + port + ':127.0.0.1:' + server.address().port, '--', destination],
      { stdio: 'ignore' });
    ssh.once('exit', () => process.exit(1)); // launchd reconnects, including after sleep.
    ssh.once('error', () => process.exit(1));
    for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => ssh.kill('SIGTERM'));
  });
}
