import { Blob as NodeBlob } from 'node:buffer';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as api from '../../api/selfService';
import * as pushokApi from '../../api/pushokConnection';
import { trackProductGoal } from '../../utils/analytics';
import { changeLocale, loadAppTranslations } from '../../locales/i18n';
import AppConnections from './AppConnections';

vi.mock('../../features/auth/AuthContext', () => ({ useAuth: () => ({}) }));
vi.mock('../../utils/analytics', () => ({ trackProductGoal: vi.fn() }));
vi.mock('../../api/selfService', () => ({
  archiveCoordinator: vi.fn(), createCoordinator: vi.fn(),
  fetchCoordinators: vi.fn(), rotateCoordinatorCredentials: vi.fn(),
  fetchCoordinatorOverview: vi.fn(), fetchCoordinatorPairing: vi.fn(), enablePermitJoin: vi.fn(),
}));
vi.mock('../../api/pushokConnection', () => ({
  fetchPushokAvailability: vi.fn(), fetchPushokConnection: vi.fn(),
  connectPushok: vi.fn(), retryPushokPairing: vi.fn(),
}));

const coordinator = { id: 'synthetic-coordinator', name: 'Test connection', status: 'OFFLINE' };
const setup = {
  server: 'mqtts://growerhub.ru:8883', username: 'synthetic-user', password: 'synthetic-secret',
  client_id: 'synthetic-user', base_topic: 'gh/z2m/synthetic-user',
  configuration_yaml: 'synthetic-config', secret_yaml: 'synthetic-secret-file',
};
const renderPage = () => render(<MemoryRouter><AppConnections /></MemoryRouter>);

beforeEach(() => {
  api.fetchCoordinators.mockResolvedValue([]);
  api.createCoordinator.mockResolvedValue({ coordinator, setup });
  pushokApi.fetchPushokAvailability.mockResolvedValue({ available: true });
});
afterEach(async () => {
  cleanup();
  vi.restoreAllMocks();
  vi.resetAllMocks();
  vi.unstubAllGlobals();
  await changeLocale('ru', { remember: false });
});

describe('AppConnections', () => {
  it('ispolzuet domashnij marshrut kogda pryamoj MQTT otklyuchen', async () => {
    const home = { state: 'online', open: false };
    api.fetchCoordinators.mockResolvedValue([{ ...coordinator, home_pairing: home }]);
    api.fetchCoordinatorPairing.mockResolvedValue(home);
    api.enablePermitJoin.mockResolvedValue({});
    renderPage();
    expect(await screen.findByText('В сети через домашний сервер')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Добавить Zigbee-устройство' }));
    const dialog = within(screen.getByRole('dialog'));
    const open = dialog.getByRole('button', { name: 'Включить сопряжение на 3 минуты' });
    await waitFor(() => expect(open).toBeEnabled());
    api.fetchCoordinatorPairing.mockResolvedValue({ ...home, open: true, endsAt: Date.now() + 180000 });
    fireEvent.click(open);
    await waitFor(() => expect(api.enablePermitJoin).toHaveBeenCalledWith(coordinator.id, 180));
    expect(await dialog.findByText(/Сопряжение открыто до/)).toBeVisible();
    expect(api.fetchCoordinatorOverview).not.toHaveBeenCalled();
  });
  it('otkryvaet i zakryvaet set tolko vybrannogo koordinatora posle podtverzhdeniya ot Z2M', async () => {
    const pending = { id: 'new-z2m', name: 'Second network', status: 'PROVISIONING', device_count: 0 };
    api.fetchCoordinators.mockResolvedValue([{ ...coordinator, status: 'ONLINE' }, pending]);
    const closed = { bridge: { state: 'online', permit_join: false } };
    const opened = { bridge: { state: 'online', permit_join: true, permit_join_end: Date.now() + 180000 } };
    api.fetchCoordinatorOverview.mockResolvedValue(closed);
    api.enablePermitJoin.mockResolvedValue({ message: 'permit join command published' });
    renderPage();
    const card = (await screen.findByText(pending.name)).closest('article');
    expect(within(card).getByText('Ждём связи')).toBeVisible();
    expect(within(card).getByText(/первым свежим сообщением/)).toBeVisible();
    fireEvent.click(within(card).getByRole('button', { name: 'Добавить Zigbee-устройство' }));
    const dialog = within(screen.getByRole('dialog'));
    const start = dialog.getByRole('button', { name: 'Включить сопряжение на 3 минуты' });
    await waitFor(() => expect(start).toBeEnabled());
    expect(api.enablePermitJoin).not.toHaveBeenCalled();
    let reportOpen;
    api.fetchCoordinatorOverview.mockImplementationOnce(() => new Promise(resolve => { reportOpen = resolve; }));
    api.fetchCoordinatorOverview.mockResolvedValue(opened);
    fireEvent.click(start);
    expect(await dialog.findByText(/Ждём подтверждения/)).toBeVisible();
    expect(start).toBeDisabled();
    expect(dialog.queryByText(/Сопряжение открыто/)).toBeNull();
    expect(api.enablePermitJoin).toHaveBeenCalledExactlyOnceWith(pending.id, 180);
    reportOpen(opened);
    expect(await dialog.findByText(/Сопряжение открыто до/)).toBeVisible();
    api.fetchCoordinatorOverview.mockResolvedValue(closed);
    fireEvent.click(dialog.getByRole('button', { name: 'Завершить сопряжение' }));
    await waitFor(() => expect(api.enablePermitJoin).toHaveBeenNthCalledWith(2, pending.id, 0));
    await waitFor(() => expect(dialog.getByRole('button', { name: 'Включить сопряжение на 3 минуты' })).toBeEnabled());
    expect(api.fetchCoordinatorOverview.mock.calls.every(([id]) => id === pending.id)).toBe(true);
  });

  it('uchityvaet proshlyj srok, otkaz komandy i nedostupnye podklyucheniya', async () => {
    const online = { id: 'active-z2m', name: 'Active network', status: 'ONLINE', transport: 'ZIGBEE2MQTT' };
    const pushok = { id: 'pushok', name: 'Cloud hub', status: 'ONLINE', transport: 'PUSHOK_CLOUD' };
    api.fetchCoordinators.mockResolvedValue([coordinator, pushok, online]);
    api.fetchCoordinatorOverview.mockResolvedValue({ bridge: { state: 'online', permit_join: true, permit_join_end: Date.now() - 60000 } });
    api.enablePermitJoin.mockRejectedValue(new Error('Ошибка отправки команды'));
    renderPage();
    const action = { name: 'Добавить Zigbee-устройство' };
    expect(within((await screen.findByText(coordinator.name)).closest('article')).getByRole('button', action)).toBeDisabled();
    expect(within(screen.getByText(pushok.name).closest('article')).queryByRole('button', action)).toBeNull();
    fireEvent.click(within(screen.getByText(online.name).closest('article')).getByRole('button', action));
    const start = screen.getByRole('button', { name: 'Включить сопряжение на 3 минуты' });
    await waitFor(() => expect(start).toBeEnabled());
    fireEvent.click(start);
    expect(await screen.findByRole('alert')).toHaveTextContent('Ошибка отправки команды');
    expect(start).toBeEnabled();
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Закрыть' }));
    expect(api.fetchCoordinatorOverview.mock.calls[0][1].signal.aborted).toBe(true);
    expect(api.enablePermitJoin).toHaveBeenCalledTimes(1);
  });

  it('ne zakryvaet okno povtornoj privyazki pri obnovlenii spiska i daet vozobnovit ee', async () => {
    const pending = { id: 'synthetic-pushok', name: 'Test PushOk', hub_id: 'pushok-A1B2C3-1234', status: 'OFFLINE', transport: 'PUSHOK_CLOUD', device_count: 0, connection_status: 'PAIRING' };
    api.fetchCoordinators.mockResolvedValue([{ ...pending, connection_status: 'ERROR', connection_error: 'PAIRING_REQUIRED' }]);
    pushokApi.retryPushokPairing.mockResolvedValue(pending);
    pushokApi.fetchPushokConnection.mockResolvedValue(pending);
    renderPage();
    const retry = await screen.findByRole('button', { name: 'Повторить привязку ПушОк' });
    await waitFor(() => expect(retry).toBeEnabled());
    fireEvent.click(retry);
    api.fetchCoordinators.mockResolvedValue([pending]);
    fireEvent.click(screen.getByRole('checkbox'));
    fireEvent.click(screen.getByRole('button', { name: 'Кнопка нажата — подключить' }));
    await waitFor(() => expect(api.fetchCoordinators.mock.calls.length).toBeGreaterThan(1));
    expect(await screen.findByText(/Подключаемся к шлюзу через облако/)).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Закрыть' }));
    fireEvent.click(screen.getByRole('button', { name: 'Продолжить подключение ПушОк' }));
    expect(screen.getByText(/Подключаемся к шлюзу через облако/)).toBeVisible();
    expect(pushokApi.retryPushokPairing).toHaveBeenCalledExactlyOnceWith(pending.id);
    expect(pushokApi.connectPushok).not.toHaveBeenCalled();
    const active = { ...pending, connection_status: 'ACTIVE', status: 'ONLINE' };
    pushokApi.fetchPushokConnection.mockResolvedValue(active);
    api.fetchCoordinators.mockResolvedValue([active]);
    await screen.findByRole('heading', { name: 'ПушОк подключён' }, { timeout: 4000 });
    await screen.findByText('В сети', {}, { timeout: 6500 });
    expect(screen.getByRole('heading', { name: 'ПушОк подключён' })).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Готово' }));
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Продолжить подключение ПушОк' })).not.toBeInTheDocument();
  }, 10000);

  it('trebuet yavnyj vybor sposoba do sozdaniya novogo podklyucheniya', async () => {
    renderPage();
    const bridge = await screen.findByRole('button', { name: /Уже работает Zigbee2MQTT/u });
    expect(bridge).toHaveAttribute('aria-pressed', 'false');
    expect(screen.getByRole('button', { name: /Новая установка/u })).toHaveAttribute('aria-pressed', 'false');
    expect(screen.queryByRole('button', { name: 'Создать', exact: true })).not.toBeInTheDocument();
    expect(api.createCoordinator).not.toHaveBeenCalled();
    fireEvent.click(bridge);
    expect(screen.getByText(/отдельного режима только чтения и выбора одного устройства пока нет/u)).toBeVisible();
    expect(screen.getByRole('button', { name: 'Создать', exact: true })).toBeEnabled();
    expect(api.createCoordinator).not.toHaveBeenCalled();
  });

  it('skryvaet MQTT dannye ot Webvisor i sohranyaet novuyu USB ustanovku', async () => {
    renderPage();
    fireEvent.click(await screen.findByRole('button', { name: /Новая установка/u }));
    fireEvent.click(screen.getByRole('button', { name: 'Создать', exact: true }));
    await screen.findByRole('heading', { name: 'Сохраните конфигурацию подключения' });
    for (const value of ['synthetic-user', 'synthetic-secret', 'gh/z2m/synthetic-user']) {
      const element = screen.getByText(value);
      expect(element).toBeVisible();
      expect(element.closest('.ym-hide-content')).not.toBeNull();
    }
    expect(screen.getByRole('button', { name: 'Скачать configuration.yaml' })).toBeEnabled();
    expect(screen.getByRole('button', { name: 'Скачать secret.yaml' })).toBeEnabled();
    expect(screen.getByRole('link', { name: 'Скачать пакет для Windows' })).toHaveAttribute('href', expect.stringContaining('windows'));
    fireEvent.click(screen.getByRole('button', { name: /^Raspberry Pi/u }));
    expect(screen.getByRole('link', { name: 'Скачать пакет для Raspberry Pi / Linux' })).toHaveAttribute('href', expect.stringContaining('linux'));
    expect(screen.queryByRole('button', { name: 'Создать', exact: true })).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Скрыть навсегда' }));
    expect(screen.getByRole('button', { name: /Новая установка/u })).toHaveAttribute('aria-pressed', 'false');
    expect(screen.queryByRole('button', { name: 'Создать', exact: true })).not.toBeInTheDocument();
  });

  it('skachivaet lokalnyj bridge bez otpravki lokalnogo parolya v API', async () => {
    vi.stubGlobal('Blob', NodeBlob);
    class DownloadURL extends URL {}
    DownloadURL.createObjectURL = vi.fn(() => 'blob:synthetic-download');
    DownloadURL.revokeObjectURL = vi.fn();
    vi.stubGlobal('URL', DownloadURL);
    const downloads = [];
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function captureDownload() {
      downloads.push(this.download);
    });
    renderPage();
    fireEvent.click(await screen.findByRole('button', { name: /Уже работает Zigbee2MQTT/u }));
    fireEvent.click(screen.getByRole('button', { name: 'Создать', exact: true }));
    await screen.findByRole('heading', { name: 'Локальный MQTT' });
    const download = screen.getByRole('button', { name: 'Скачать личный connector.json' });
    expect(download).toBeDisabled();
    expect(screen.queryByRole('button', { name: 'Скачать configuration.yaml' })).not.toBeInTheDocument();
    for (const label of ['Адрес', 'Порт', 'Базовая тема Zigbee2MQTT', 'Имя пользователя', 'Пароль']) {
      expect(screen.getByLabelText(label).closest('.ym-hide-content')).not.toBeNull();
    }
    fireEvent.change(screen.getByLabelText('Адрес'), { target: { value: '192.0.2.10' } });
    fireEvent.change(screen.getByLabelText('Базовая тема Zigbee2MQTT'), { target: { value: 'plants/z2m' } });
    fireEvent.change(screen.getByLabelText('Имя пользователя'), { target: { value: 'local-test-user' } });
    fireEvent.change(screen.getByLabelText('Пароль'), { target: { value: 'local-test-secret' } });
    fireEvent.click(download);
    expect(downloads).toEqual(['connector.json']);
    const config = await DownloadURL.createObjectURL.mock.calls[0][0].text();
    expect(JSON.parse(config).local).toEqual({ host: '192.0.2.10', port: 1883,
      base_topic: 'plants/z2m', username: 'local-test-user', password: 'local-test-secret' });
    expect(JSON.parse(config).cloud.client_id).toBe('synthetic-user');
    expect(api.createCoordinator).toHaveBeenCalledExactlyOnceWith('Дополнительный координатор');
    expect(api.rotateCoordinatorCredentials).not.toHaveBeenCalled();
    expect(trackProductGoal).toHaveBeenCalledExactlyOnceWith('coordinator_created', {
      placement: 'connections', step: 'credentials_shown', connection_mode: 'bridge',
    });
  });

  it('posle rotacii ne ugadyvaet sposob i daet sohranit most', async () => {
    api.fetchCoordinators.mockResolvedValue([coordinator]);
    api.rotateCoordinatorCredentials.mockResolvedValue(setup);
    vi.spyOn(window, 'confirm').mockReturnValue(true);
    renderPage();
    fireEvent.click(await screen.findByText('Настройки подключения'));
    fireEvent.click(await screen.findByRole('button', { name: 'Новые данные доступа' }));
    await screen.findByRole('heading', { name: 'Сохраните конфигурацию подключения' });
    expect(api.rotateCoordinatorCredentials).toHaveBeenCalledExactlyOnceWith(coordinator.id);
    expect(screen.queryByRole('button', { name: 'Скачать configuration.yaml' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Скачать личный connector.json' })).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: /Уже работает Zigbee2MQTT/u }));
    expect(screen.getByRole('heading', { name: 'Локальный MQTT' })).toBeInTheDocument();
    expect(api.createCoordinator).not.toHaveBeenCalled();
  });

  it('otmena rotacii ne menyaet rabotayushchee podklyuchenie', async () => {
    api.fetchCoordinators.mockResolvedValue([coordinator]);
    vi.spyOn(window, 'confirm').mockReturnValue(false);
    renderPage();
    fireEvent.click(await screen.findByText('Настройки подключения'));
    fireEvent.click(await screen.findByRole('button', { name: 'Новые данные доступа' }));
    expect(api.rotateCoordinatorCredentials).not.toHaveBeenCalled();
    expect(api.createCoordinator).not.toHaveBeenCalled();
    expect(api.archiveCoordinator).not.toHaveBeenCalled();
  });

  it('pokazyvaet obshchij vybor i instrukcii na anglijskom', async () => {
    await loadAppTranslations();
    await changeLocale('en', { remember: false });
    renderPage();
    fireEvent.click(await screen.findByRole('button', { name: /Zigbee2MQTT is already running/u }));
    expect(document.body.textContent).not.toMatch(/[Ѐ-ӿ]/u);
  });
});
