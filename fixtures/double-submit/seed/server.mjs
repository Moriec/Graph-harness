import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { setTimeout } from 'node:timers/promises';

const port = Number(process.env.FORM_PORT ?? 3000);
const delay = Number(process.env.FORM_DELAY_MS ?? 1000);
const failFirst = process.env.FORM_FAIL_FIRST === '1';
const page = await readFile(process.argv[2] ?? new URL('./index.html', import.meta.url));
let requests = 0;

const server = createServer(async (request, response) => {
  if (request.method === 'GET' && request.url === '/') {
    response.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' }).end(page);
    return;
  }
  if (request.method === 'GET' && request.url === '/requests') {
    response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({ count: requests }));
    return;
  }
  if (request.method === 'POST' && request.url === '/submit') {
    request.resume();
    const number = ++requests;
    await setTimeout(delay);
    response.writeHead(failFirst && number === 1 ? 503 : 200).end();
    return;
  }
  response.writeHead(404).end();
});

server.listen(port, '127.0.0.1', () => {
  console.log(`http://127.0.0.1:${server.address().port}`);
});
