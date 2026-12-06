'use strict';

const telegram = window.Telegram?.WebApp;
const content = document.querySelector('#body');
const title = document.querySelector('#title');
const project = document.querySelector('#project');
const refresh = document.querySelector('#refresh');
const back = document.querySelector('#back');
let selectedTask = null;
let pending;
let returnToTask;

function element(tag, text, className) {
  const node = document.createElement(tag);
  if (text !== undefined) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function status(text) {
  const node = element('p', text, 'status');
  node.setAttribute('role', 'status');
  return node;
}

function backToOverview() {
  if (!selectedTask) return;
  if (history.state?.miniappConversation) history.back();
  else {
    selectedTask = null;
    load();
  }
}

function openConversation(task) {
  returnToTask = { projectId: task.projectId, taskId: task.taskId, scroll: window.scrollY };
  selectedTask = { projectId: task.projectId, taskId: task.taskId };
  history.pushState({ miniappConversation: selectedTask }, '');
  load();
  window.scrollTo(0, 0);
  title.focus();
}

function taskRow(task) {
  const row = element(task.canOpen ? 'button' : 'div', undefined, 'row');
  const label = element('span');
  label.append(element('strong', task.title));
  const meta = element('small');
  meta.append(element('span', task.projectName));
  const details = element('span', undefined, 'task-meta');
  details.append(element('span', task.status === 'accepted' ? 'В работе' : 'В очереди', 'state'),
    element('span', task.agentName || 'Исполнитель не назначен'));
  meta.append(details);
  label.append(meta);
  row.append(label);
  if (task.canOpen) {
    row.type = 'button';
    row.addEventListener('click', () => openConversation(task));
    row.dataset.project = task.projectId;
    row.dataset.task = task.taskId;
    const arrow = element('span', '→', 'open-arrow');
    arrow.setAttribute('aria-hidden', 'true');
    row.append(arrow);
  } else label.append(element('small', task.status === 'open'
    ? 'Разговор появится, когда агент возьмёт поручение.' : 'Разговор пока недоступен.'));
  return row;
}

function decisionRow(item) {
  const row = element('div', undefined, 'row');
  const label = element('span');
  label.append(element('strong', item.title), element('small', [item.projectName, item.goal].filter(Boolean).join(' · ')));
  row.append(label);
  return row;
}

function listSection(heading, items, render, emptyText) {
  const section = element('section');
  section.append(element('h2', heading));
  if (items.length) {
    const list = element('ul');
    for (const item of items) {
      const entry = element('li');
      entry.append(render(item));
      list.append(entry);
    }
    section.append(list);
  } else section.append(element('p', emptyText, 'empty'));
  return section;
}

function overview(data) {
  content.replaceChildren(
    listSection('Требуют решения', data.decisions, decisionRow, 'Сейчас решений нет.'),
    listSection('Активные поручения', data.tasks, taskRow, 'Активных поручений пока нет.'),
  );
  if (data.truncated) content.append(element('p', 'Показана часть обзора. Полный список доступен в Electron.', 'limit'));
  if (returnToTask) {
    const row = [...content.querySelectorAll('button[data-task]')].find(item =>
      item.dataset.project === returnToTask.projectId && item.dataset.task === returnToTask.taskId);
    row?.focus({ preventScroll: true });
    window.scrollTo(0, returnToTask.scroll);
    returnToTask = null;
  }
}

function conversation(data) {
  title.textContent = data.title;
  project.textContent = data.projectName;
  project.hidden = false;
  content.replaceChildren();
  if (data.truncated) content.append(element('p', 'Показаны последние сообщения.', 'limit'));
  if (!data.messages.length) {
    content.append(element('p', 'В этом разговоре пока нет сообщений.', 'empty'));
    return;
  }
  const list = element('ol', undefined, 'messages');
  list.setAttribute('aria-label', 'Сообщения разговора');
  const labels = { user: 'Пользователь', assistant: 'Агент', tool: 'Инструмент', system: 'Система' };
  for (const message of data.messages) {
    const item = element('li', undefined, message.role === 'user' ? 'owner' : '');
    item.append(element('strong', labels[message.role] || 'Сообщение'), element('p', message.text));
    list.append(item);
  }
  content.append(list);
}

async function load() {
  pending?.abort();
  const controller = new AbortController();
  pending = controller;
  const task = selectedTask;
  title.textContent = task ? 'Разговор' : 'Обзор поручений';
  project.hidden = true;
  project.textContent = '';
  back.hidden = !task;
  if (task) telegram?.BackButton?.show();
  else telegram?.BackButton?.hide();
  refresh.hidden = true;
  if (!telegram?.initData) {
    content.replaceChildren(status('Откройте Graph Harness кнопкой меню в личном чате с привязанным Telegram-ботом.'));
    content.setAttribute('aria-busy', 'false');
    return;
  }
  content.setAttribute('aria-busy', 'true');
  content.replaceChildren(status(task ? 'Загружаем разговор…' : 'Загружаем обзор…'));
  try {
    const response = await fetch(task ? './conversation' : './overview', {
      method: 'POST', credentials: 'omit', cache: 'no-store', redirect: 'error', signal: controller.signal,
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(task ? { initData: telegram.initData, ...task } : { initData: telegram.initData }),
    });
    if (pending !== controller) return;
    if ([401, 403].includes(response.status)) {
      content.replaceChildren(status('Доступ закрыт. Откройте Mini App заново из личного чата с привязанным Telegram-ботом.'));
      return;
    }
    if (response.status === 404 && task) {
      content.replaceChildren(status('Разговор недоступен. Вернитесь к обзору поручений.'));
      return;
    }
    if (!response.ok) throw Error();
    const data = await response.json();
    if (pending !== controller) return;
    if (task) conversation(data);
    else overview(data);
    refresh.hidden = false;
  } catch {
    if (controller.signal.aborted || pending !== controller) return;
    const retry = element('button', 'Повторить', 'retry');
    retry.addEventListener('click', load);
    content.replaceChildren(status('Не удалось получить данные. Проверьте соединение и попробуйте снова.'), retry);
  } finally {
    if (pending === controller) content.setAttribute('aria-busy', 'false');
  }
}

window.addEventListener('popstate', event => {
  selectedTask = event.state?.miniappConversation ?? null;
  load();
});
document.addEventListener('visibilitychange', () => { if (!document.hidden) load(); });
refresh.addEventListener('click', load);
back.addEventListener('click', backToOverview);
telegram?.BackButton?.onClick(backToOverview);
telegram?.ready();
telegram?.expand();
load();
