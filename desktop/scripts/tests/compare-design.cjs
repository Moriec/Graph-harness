// Run from desktop after the Electron captures and the C history capture.
const fs = require('node:fs');
const path = require('node:path');
const output = path.resolve('out/final');
const pairs = [
  ["Карта · 15 агентов","editor-15","editor"],
  ["Карта · 30 агентов","editor-30","../final-30/editor"],
  ["Карта · 50 агентов","editor-50","../final-50/editor"],
  ["Инспектор · 5 агентов","graph","../final-5/graph"],
  ["Инспектор · 15 агентов","graph","graph"],
  ["Права связи","rights","connection-rights"],
  ["Проектная беседа","chat-project","chat"],
  ["Личная беседа","chat-personal","personal"],
  ["Изменения","chat-diff","chat-diff"],
  ["Обзор поручений","work-overview","overview"],
  ["Доска","work-board","board"],
  ["Карточка поручения","work-team","task"],
  ["Новое поручение","work-create","new-work"],
  ["История","../c-15/ref-work-history","runs"],
  ["Проверка команды","work-command","command"],
  ["Приёмка","work-review","patch"],
  ["Профиль","agents-profile","profile"],
  ["Модель","agents-model","model"],
  ["Доступ","agents-access","access"],
  ["Инструменты","agents-tools","tools"],
  ["Память агента","agents-memory","agent-memory"],
  ["Подключения","settings-providers","connections"],
  ["Ключ","settings-anthropic","anthropic"],
  ["Удалённый хост","settings-remote","remote"],
  ["Серверы MCP","settings-mcp","mcp"],
  ["Память","settings-memory","memory"],
  ["Результат не подтверждён","states-unknown","unknown"],
  ["Потеря связи","states-offline","offline"],
];
function photo(file, label, title) {
  const relative = file + '.png';
  const png = fs.readFileSync(path.resolve(output, relative));
  if (label === 'Дизайн C' || label === 'Electron') {
    const width = png.readUInt32BE(16);
    const height = png.readUInt32BE(20);
    if (width !== 1440 || height !== 900) throw Error(relative + ' is ' + width + '×' + height);
  }
  return '<a href="' + relative + '">' + label + '<img loading="lazy" src="' + relative + '" alt="' + title + '"></a>';
}
const notes = [
  'Карта строится по связям проекта. Переключателя числа агентов из демонстрации нет.',
  'Сетка для плотной карты применяется только к агентам без сохранённых координат.',
  'Для чтения длинных названий на общем плане можно приблизить карту.',
  'В проекте пять агентов. Боковая навигация свёрнута, инспектор открыт.',
  'Эталон показывает пять агентов, в клиенте проверен тот же инспектор на пятнадцати.',
  'На стенде разрешена передача в одну сторону. Обратные права не добавляются автоматически.',
  'Под полем ввода доступны смена адресата, события и расходы запуска.',
  'Личные подтверждения появляются при наличии предложения от службы.',
  'Просмотр длинного патча разбит на страницы по 200 строк.',
  'Число решений и поручений берётся из проекта.',
  'Фильтр исполнителя и поиск работают совместно.',
  'Прогресс рассчитан по поручениям одного запуска. Показаны доступные действия исполнителя.',
  'Выбран запуск по графу. Поля отдельных ролей появляются при выборе команды.',
  'Запуски показаны в порядке получения. Служба не передаёт время для группировки по дням.',
  'Команда и каталог видны до подтверждения. Технические идентификаторы раскрываются отдельно.',
  'Показана вторая страница большого патча. Подтверждение относится к проверенной версии.',
  'Инструкции и роль не заполнены. Пустые поля не заменяются текстом из макета.',
  'Дополнительные параметры зависят от возможностей выбранной модели.',
  'Поле путей появляется при выборе ограничения доступа по папкам.',
  'Разрешения внешних источников видны сразу. Инструменты MCP загружаются при раскрытии.',
  'Права памяти задаются отдельно от записей.',
  'Выбор способа подключения перед вводом ключа или входом по коду.',
  'В поле ключа на снимке нет данных.',
  'Открыт диалог подключения через существующий SSH-туннель.',
  'На стенде два сервера. Каталог инструментов раскрывается по нажатию на сервер.',
  'Поиск ограничен выбранной сессией. Подтверждения предложений остаются в беседе.',
  'В макете показан маршрут поручения. В клиенте неизвестный результат воспроизведён при отправке сообщения.',
  'Потеря связи воспроизведена во время подтверждения команды. Согласие сброшено.',
];
if (notes.length !== pairs.length) throw Error('Every pair needs a comparison note');
const shown = new Set();
const sections = pairs.map(([title, ref, shot], i) => {
  shown.add(shot);
  const design = ref.startsWith('../') ? ref : '../../../docs/design/concept-c/' + ref;
  return '<section id="pair-' + (i+1) + '"><h2>' + (i+1) + ' · ' + title + '</h2><p>' + notes[i] + '</p>' +
    photo(design,'Дизайн C',title) + photo(shot,'Electron',title) + '</section>';
});
const more = fs.readdirSync(output).filter(file => file.endsWith('.png') && !file.endsWith('.sm.png'))
  .map(file => file.slice(0,-4)).filter(file => !shown.has(file));
more.push('../final-0/empty');
const html = `<!doctype html><html lang="ru"><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Graph Harness · Сверка C</title><style>
body{background:#181818;color:#efefef;font:15px/1.5 "Segoe UI",sans-serif;margin:3vw}
section{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:16px;border-top:1px solid #444;margin:36px 0}
section p{grid-column:1/-1;color:#bcbcbc;margin:0}h2{grid-column:1/-1;font-size:20px;margin-bottom:0}img{margin-top:8px;width:100%;display:block}
a{color:#abcfff}a:focus-visible{outline:2px solid currentColor}
@media(max-width:750px){section{grid-template-columns:1fr}}
</style><h1>Graph Harness · Сверка с дизайном C</h1>
<p>Данные стенда и состав графа отличаются от макетов. Откройте снимок для просмотра в исходном размере.</p>
${sections.join('\n')}
<section><h2>Другие состояния Electron</h2>${more.map(file=>photo(file,path.basename(file),file)).join('\n')}</section></html>`;
fs.writeFileSync(path.join(output,'index.html'),html);
console.log(pairs.length, 'pairs and', more.length, 'additional captures');
