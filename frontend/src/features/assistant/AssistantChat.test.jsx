import { beforeEach, afterEach, expect, test, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import AssistantChat from './AssistantChat';
import { assistantRequest, assistantPhoto } from '../../api/assistant';
import { demoPrompts } from './demoPrompts';
vi.mock('../../api/assistant', () => ({ assistantRequest: vi.fn(), watchAssistant: vi.fn().mockResolvedValue(), uploadAssistantPhoto: vi.fn(), assistantPhoto: vi.fn() }));
vi.mock('../../locales/i18n', () => ({ getCurrentLocale: () => 'ru', getIntlLocale: () => 'ru-RU', translateApp: (value, params = {}) => value.replace(/\{\{(\w+)\}\}/g, (_, key) => String(params[key])) }));
const cap = { enabled: true, available: true, owner: false, demo: false, model: 'deepseek-flash', effort: 'high', models: [], limits: { remainingDay: 30 }, preferences: { telegram: false, report: 'off', hour: 9, weekday: 1 } };
const chat = { id: 'chat-1', title: 'Уход', model: 'deepseek-flash', effort: 'high' };
let history;
beforeEach(() => {
  vi.clearAllMocks(); history = [];
  assistantRequest.mockImplementation(async (path, method) => {
    if (path === '/capabilities') return cap;
    if (path === '/conversations') return [chat];
    if (path.endsWith('/messages') && !method) return history;
    return {};
  });
});
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });
const mount = () => render(<MemoryRouter><AssistantChat /></MemoryRouter>);
test('demo examples fill editable text without sending or applying changes', async () => {
  const original = assistantRequest.getMockImplementation();
  assistantRequest.mockImplementation((path, ...args) => path === '/capabilities' ? Promise.resolve({ ...cap, demo: true }) : original(path, ...args));
  mount();
  fireEvent.click(await screen.findByRole('button', { name: /Мой утренний обход/ }));
  expect(screen.getByRole('textbox', { name: 'Ваш вопрос' })).toHaveValue(demoPrompts[2].text);
  expect(screen.getByRole('textbox', { name: 'Ваш вопрос' })).toHaveFocus();
  expect(assistantRequest.mock.calls.some(([, method]) => method === 'POST')).toBe(false);
  expect(screen.queryByLabelText('Модель')).not.toBeInTheDocument();
});
test('owner model controls use the current catalog and preserve a supported effort', async () => {
  const models = [
    {id:'sol',name:'Sol',efforts:['low','max','ultra'],defaultEffort:'low'},
    {id:'astra',name:'Astra',efforts:['medium','max'],defaultEffort:'medium'},
  ];
  assistantRequest.mockImplementation(async(path,method,body)=> {
    if(path==='/capabilities') return {...cap,owner:true,model:'sol',models};
    if(path==='/models') return models;
    if(path==='/conversations') return [{...chat,model:'sol',effort:'max'}];
    if(path==='/conversations/chat-1' && method==='PUT') return {...chat,...body};
    if(path.endsWith('/messages')) return [];
    return {};
  });
  mount(); await screen.findByLabelText('Модель');
  expect(screen.getByLabelText('Усилие')).toHaveValue('max');
  fireEvent.change(screen.getByLabelText('Модель'),{target:{value:'astra'}});
  await waitFor(()=>expect(assistantRequest).toHaveBeenCalledWith('/conversations/chat-1','PUT',{model:'astra',effort:'max'}));
  await waitFor(()=>expect(screen.queryByRole('option',{name:'ultra'})).not.toBeInTheDocument());
  expect(screen.getByLabelText('Модель').closest('form')).toHaveClass('assistant-compose');
  fireEvent.click(screen.getByRole('button',{name:'Настройки помощника'}));
  fireEvent.click(screen.getByRole('button',{name:'Обновить список моделей'}));
  await waitFor(()=>expect(assistantRequest.mock.calls.filter(([p])=>p==='/models')).toHaveLength(2));
});
test('a proposal is never applied by reading the chat and confirmation carries its exact version', async () => {
  history = [{ id: 'message-1', text: 'Запиши уход', answer: 'Проверьте карточку', status: 'completed', attachments: [], proposals: [{ id: 'proposal-1', title: 'Записать осмотр', kind: 'care', payload: { text: 'Листья без пятен' }, status: 'pending', revision: 'version-7' }] }];
  mount(); await screen.findByText('Записать осмотр');
  expect(assistantRequest.mock.calls.some(([, method]) => method === 'POST')).toBe(false);
  fireEvent.click(screen.getByRole('button', { name: 'Подтвердить', exact: true }));
  await waitFor(() => expect(assistantRequest).toHaveBeenCalledWith('/proposals/proposal-1/confirm', 'POST', { revision: 'version-7' }));
  expect(screen.queryByLabelText('Модель')).not.toBeInTheDocument();
});
test('owner model choices recover after a server restart clears the catalog during an open chat', async () => {
  const models = [{ id: 'sol', name: 'Sol', efforts: ['low', 'max'], defaultEffort: 'low' }];
  assistantRequest.mockImplementation(async (path, method, body) => {
    if (path === '/capabilities') return { ...cap, owner: true, demo: true, model: null, models: [] };
    if (path === '/models') return models;
    if (path === '/conversations') return [{ ...chat, model: 'sol', effort: 'max' }];
    if (path.endsWith('/messages') && method === 'POST') return { id: 'sent', text: body.text, status: 'completed', answer: 'Готово', attachments: [], proposals: [] };
    if (path.endsWith('/messages')) return [];
    return {};
  });
  mount(); await screen.findByLabelText('Модель');
  fireEvent.change(screen.getByRole('textbox', { name: 'Ваш вопрос' }), { target: { value: 'Как растения?' } });
  fireEvent.click(screen.getByRole('button', { name: 'Отправить', exact: true }));
  await waitFor(() => expect(assistantRequest.mock.calls.filter(([p]) => p === '/models')).toHaveLength(2));
  await waitFor(() => expect(screen.getByLabelText('Модель')).toHaveValue('sol'));
  expect(screen.getByLabelText('Усилие')).toHaveValue('max');
  expect(screen.getByLabelText('Модель')).toBeEnabled();
});
test('an ambiguous send does not automatically retry and manual retry keeps the same request key', async () => {
  const ordinary = assistantRequest.getMockImplementation(); let failed = false;
  assistantRequest.mockImplementation(async (path, method, body) => {
    if (path.endsWith('/messages') && method === 'POST') {
      if (!failed) { failed = true; throw new Error('Связь прервалась'); }
      return { id: 'sent', text: body.text, status: 'completed', answer: 'Ответ', attachments: [], proposals: [] };
    }
    return ordinary(path, method, body);
  });
  mount(); await screen.findByRole('textbox', { name: 'Ваш вопрос' });
  fireEvent.change(screen.getByRole('textbox'), { target: { value: 'Как растение?' } });
  fireEvent.click(screen.getByRole('button', { name: 'Отправить', exact: true }));
  await screen.findByText('Связь прервалась');
  const sent = () => assistantRequest.mock.calls.filter(([, method]) => method === 'POST');
  expect(sent()).toHaveLength(1);
  fireEvent.click(screen.getByRole('button', { name: 'Проверить отправку' }));
  await waitFor(() => expect(sent()).toHaveLength(2));
  expect(sent()[0][2]).toEqual(sent()[1][2]);
});
test('manual takeover displays its duration before the user confirms it', async () => {
  history = [{ id: 'manual', text: 'Выключи вытяжку на десять минут', status: 'completed', attachments: [], proposals: [{
    id: 'manual-proposal', title: 'Вытяжка', kind: 'device', payload: { type: 'set', value: 'OFF', ttlSeconds: 600 }, status: 'pending', revision: 'manual-version',
  }] }];
  mount(); await screen.findByText('Ручное управление на 10 мин');
  expect(assistantRequest.mock.calls.some(([, method]) => method === 'POST')).toBe(false);
  fireEvent.click(screen.getByRole('button', { name: 'Подтвердить', exact: true }));
  await waitFor(() => expect(assistantRequest).toHaveBeenCalledWith('/proposals/manual-proposal/confirm', 'POST', { revision: 'manual-version' }));
});

test('device delivery is shown separately from actual device state', async () => {
  history = [{ id: 'message-1', text: 'Включи', status: 'completed', attachments: [], proposals: [{ id: 'proposal-1', title: 'Лампа', kind: 'device', payload: { type: 'set', value: 'ON' }, status: 'applied', revision: 'version-7' }] }];
  mount(); await screen.findByText('Команда передана устройству. Фактическое состояние смотрите на ферме.');
  expect(screen.queryByRole('button', { name: 'Подтвердить' })).not.toBeInTheDocument();
});
test('a saved rule has a direct link to its own details in automations', async () => {
  history = [{ id: 'message-1', text: 'Сохрани сценарий', answer: '[Список сценариев](/app/automations/)', status: 'completed', attachments: [], proposals: [{ id: 'proposal-1', title: 'Утренний осмотр', kind: 'rule', payload: { enabled: false }, status: 'applied', revision: 'version-7', result: { id: 'owned-rule' } }] }];
  const close = vi.fn(); render(<MemoryRouter><AssistantChat onClose={close} /></MemoryRouter>);
  expect(await screen.findByRole('link', { name: 'Открыть сценарий' })).toHaveAttribute('href', '/app/automations/?rule=owned-rule');
  fireEvent.click(screen.getByRole('link', { name: 'Открыть сценарий' }));
  expect(close).toHaveBeenCalledTimes(1);
  fireEvent.click(screen.getByRole('link', { name: 'Список сценариев' }));
  expect(close).toHaveBeenCalledTimes(2);
  expect(assistantRequest.mock.calls.some(([, method]) => method === 'POST')).toBe(false);
});

test.each(['failed', 'incomplete'])('nezavershennyy otvet %s ne skryvaet gotovuyu kartochku i ne povtoryaet podtverzhdenie', async status => {
  history = [{ id: 'limited', text: 'Подготовь обдув', answer: '', status, error: 'context_limit', attachments: [], proposals: [{ id: 'ready', title: 'Обдув при свете', kind: 'rule', payload: { enabled: false }, status: 'pending', revision: 'revision-3' }] }];
  const ordinary = assistantRequest.getMockImplementation(); let finish;
  assistantRequest.mockImplementation((path, method, body) => path === '/proposals/ready/confirm'
    ? new Promise(resolve => { finish = resolve; }) : ordinary(path, method, body));
  mount();
  await screen.findByText('Подготовленные предложения доступны в карточках ниже. Проверьте их перед подтверждением.');
  expect(screen.queryByText('Ответ недоступен')).not.toBeInTheDocument();
  expect(screen.queryByText('Попробуйте задать вопрос короче или открыть новый разговор.')).not.toBeInTheDocument();
  expect(screen.getByText('Сохранится выключенным')).toBeInTheDocument();
  expect(screen.getByText(status === 'failed' ? 'Не удалось завершить пояснение' : 'Ответ остановлен на лимите')).toBeInTheDocument();
  expect(assistantRequest.mock.calls.some(([, method]) => method === 'POST')).toBe(false);
  const confirm = screen.getByRole('button', { name: 'Подтвердить', exact: true });
  fireEvent.click(confirm); fireEvent.click(confirm);
  expect(assistantRequest.mock.calls.filter(([path]) => path === '/proposals/ready/confirm')).toEqual([['/proposals/ready/confirm', 'POST', { revision: 'revision-3' }]]);
  history = [{ ...history[0], proposals: [{ ...history[0].proposals[0], status: 'applied', result: { id: 'saved-disabled' } }] }];
  finish({});
  await screen.findByText('Сохранён выключенным');
  expect(screen.queryByRole('button', { name: 'Подтвердить', exact: true })).not.toBeInTheDocument();
});

test.each([{ proposals: [] }, { proposals: [{ id: 'old', title: 'Старое предложение', kind: 'rule', payload: { enabled: false }, status: 'expired' }] }])('otkaz bez dostupnogo predlozheniya ostayotsya oshibkoy', async ({ proposals }) => {
  history = [{ id: 'failed', text: 'Подготовь обдув', answer: '', status: 'failed', error: 'context_limit', proposals }];
  mount();
  await screen.findByText('Ответ недоступен');
  expect(screen.getByText('Попробуйте задать вопрос короче или открыть новый разговор.')).toBeInTheDocument();
  expect(screen.queryByText('Подготовленные предложения доступны в карточках ниже. Проверьте их перед подтверждением.')).not.toBeInTheDocument();
  expect(screen.queryByRole('button', { name: 'Подтвердить', exact: true })).not.toBeInTheDocument();
});

test('plant changes show the fields and destination and link to the saved journal', async () => {
  history = [{ id: 'plant', text: 'Перемести розмарин и добавь описание', status: 'completed', attachments: [], proposals: [{ id: 'change', title: 'Изменить растение: Розмарин', kind: 'plant', status: 'applied', result: { id: 45 }, payload: {
    operation: 'update', plantName: 'Розмарин', fields: { description: 'Черенок от мамы' }, before: { description: 'Маленький куст' }, zoneChanged: true, previousZoneName: 'Теплица 1', zoneName: 'Теплица 2',
  } }] }];
  mount(); await screen.findByText('Маленький куст → Черенок от мамы');
  expect(screen.getByText('Теплица 1 → Теплица 2')).toBeInTheDocument();
  expect(screen.getByRole('link', { name: 'Открыть журнал растения' })).toHaveAttribute('href', '/app/plants/45/journal/');
  expect(assistantRequest.mock.calls.some(([, method]) => method === 'POST')).toBe(false);
});
test('a journal photo proposal shows its plant and photo and waits for confirmation', async () => {
  vi.stubGlobal('URL', class extends URL { static createObjectURL() { return 'blob:plant-photo'; } static revokeObjectURL() {} });
  assistantPhoto.mockResolvedValue(new Blob(['photo'], { type: 'image/jpeg' }));
  history = [{ id: 'photo', text: 'В журнал розмарина', status: 'completed', attachments: [], proposals: [{ id: 'care', revision: 'photo-revision', title: 'Записать уход: Розмарин', kind: 'care', status: 'pending', payload: {
    plantId: 45, plantName: 'Розмарин', action: 'photo', text: 'Новый прирост', eventAt: '2026-10-19T10:00:00Z', photoIds: ['attached-photo'],
  } }] }];
  mount(); await screen.findByText('Фото в журнал: 1');
  expect(await screen.findByAltText('Фото растения')).toHaveAttribute('src', 'blob:plant-photo');
  expect(screen.getByText('Розмарин')).toBeInTheDocument();
  expect(assistantRequest.mock.calls.some(([, method]) => method === 'POST')).toBe(false);
  fireEvent.click(screen.getByRole('button', { name: 'Подтвердить', exact: true }));
  await waitFor(() => expect(assistantRequest).toHaveBeenCalledWith('/proposals/care/confirm', 'POST', { revision: 'photo-revision' }));
});
test('feature request displays the complete text and waits for explicit sending', async () => {
  history = [{ id: 'message-1', text: 'Нужна доработка', status: 'completed', attachments: [], proposals: [{ id: 'request-1', title: 'Отправить команде: Удобрения', kind: 'feature_request', payload: { description: 'Расход по растениям', benefit: 'Планировать покупки' }, status: 'pending', revision: 'reviewed-text-2' }] }];
  mount(); await screen.findByText('Расход по растениям');
  expect(screen.getByText('Планировать покупки')).toBeInTheDocument();
  expect(assistantRequest.mock.calls.some(([, method]) => method === 'POST')).toBe(false);
  fireEvent.click(screen.getByRole('button', { name: 'Отправить запрос', exact: true }));
  await waitFor(() => expect(assistantRequest).toHaveBeenCalledWith('/proposals/request-1/confirm', 'POST', { revision: 'reviewed-text-2' }));
});

test('Enter sends once while Shift+Enter and composition do not send', async () => {
  const ordinary = assistantRequest.getMockImplementation();
  assistantRequest.mockImplementation(async (path, method, body) => path.endsWith('/messages') && method === 'POST'
    ? { id: 'sent', text: body.text, status: 'completed', answer: 'Ответ', attachments: [], proposals: [] } : ordinary(path, method, body));
  mount(); const input = await screen.findByRole('textbox', { name: 'Ваш вопрос' });
  fireEvent.change(input, { target: { value: 'Как растения?' } });
  fireEvent.keyDown(input, { key: 'Enter', shiftKey: true });
  fireEvent.keyDown(input, { key: 'Enter', isComposing: true });
  expect(assistantRequest.mock.calls.filter(([, m]) => m === 'POST')).toHaveLength(0);
  fireEvent.keyDown(input, { key: 'Enter' });
  await waitFor(() => expect(assistantRequest.mock.calls.filter(([, m]) => m === 'POST')).toHaveLength(1));
});

test('photos stay editable in the composer until explicit sending', async () => {
  mount(); await screen.findByRole('textbox', { name: 'Ваш вопрос' });
  const file = new File(['plant'], 'my-rose.jpg', { type: 'image/jpeg' });
  fireEvent.change(screen.getByLabelText('Приложить фото'), { target: { files: [file] } });
  expect(screen.getByText('my-rose.jpg')).toBeInTheDocument();
  expect(screen.getByLabelText('Приложить фото').closest('form')).toHaveClass('assistant-compose');
  expect(assistantRequest.mock.calls.some(([, m]) => m === 'POST')).toBe(false);
  fireEvent.click(screen.getByRole('button', { name: 'Удалить фото' }));
  expect(screen.queryByText('my-rose.jpg')).not.toBeInTheDocument();
});

test('a role assignment shows its exact area and reassignment before confirming only the reviewed revision', async () => {
  const proposal = { id: 'slot-1', kind: 'slot', title: 'Назначить устройство', status: 'pending', revision: 'slot-revision', payload: { scopeType: 'BOX', scopeId: 7,
    preview: { scopeType: 'BOX', scopeId: 7, scopeName: 'Томаты', farmName: 'Моя ферма', role: 'EXHAUST_SWITCH', beforeLabel: 'Старый вентилятор', afterLabel: 'Новый вентилятор', movedFrom: [
      { bindingId: 8, scopeType: 'BOX', scopeName: 'Рассада', farmName: 'Моя ферма', role: 'EXHAUST_SWITCH' },
    ] } } };
  history = [{ id: 'slot-message', text: 'Назначь обдув', status: 'completed', attachments: [], proposals: [proposal] }];
  const normal = assistantRequest.getMockImplementation(); let complete;
  assistantRequest.mockImplementation((path, ...rest) => path === '/proposals/slot-1/confirm' ? new Promise(resolve => { complete = resolve; }) : normal(path, ...rest));
  mount();
  expect(await screen.findByText('Моя ферма / Томаты')).toBeInTheDocument();
  expect(screen.getByText('Старый вентилятор → Новый вентилятор')).toBeInTheDocument();
  expect(screen.getByText('Переназначение из:')).toBeInTheDocument();
  expect(screen.getByText(/Моя ферма \/ Рассада/)).toBeInTheDocument();
  expect(assistantRequest.mock.calls.some(([, method]) => method === 'POST')).toBe(false);
  const confirm = screen.getByRole('button', { name: 'Подтвердить', exact: true }); fireEvent.click(confirm); fireEvent.click(confirm);
  expect(assistantRequest.mock.calls.filter(([path]) => path === '/proposals/slot-1/confirm')).toEqual([['/proposals/slot-1/confirm', 'POST', { revision: 'slot-revision' }]]);
  history = [{ ...history[0], proposals: [{ ...proposal, status: 'applied', result: { saved: true } }] }]; complete({});
  expect(await screen.findByRole('link', { name: 'Открыть конструктор' })).toHaveAttribute('href', '/app/farm/');
});
