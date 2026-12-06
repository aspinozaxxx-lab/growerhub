import React from 'react';
import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  createGreenhouse,
  createUserFarm,
  deleteGreenhouse,
  deleteUserFarm,
  fetchFarmsOverview,
  farmExecutionRequest,
  updateGreenhouse,
  updateUserFarm,
  updateFarmWeatherLocation,
} from '../../api/selfService';
import FarmZonesSettings from './FarmZonesSettings';

vi.mock('../../api/selfService', () => ({
  createGreenhouse: vi.fn(),
  createUserFarm: vi.fn(),
  deleteGreenhouse: vi.fn(),
  deleteUserFarm: vi.fn(),
  fetchFarmsOverview: vi.fn(),
  farmExecutionRequest: vi.fn().mockResolvedValue({ local: false, mode: 'cloud', authority: 'cloud', pending: [] }),
  updateGreenhouse: vi.fn(),
  updateUserFarm: vi.fn(),
  updateFarmWeatherLocation: vi.fn(),
}));

const overview = {
  farms: [
    {
      id: 1,
      name: 'Основное помещение',
      enabled: true,
      greenhouses: [{
        id: 11,
        farm_id: 1,
        name: 'Северная теплица',
        enabled: true,
      }],
    },
    {
      id: 2,
      name: 'Второе помещение',
      enabled: true,
      greenhouses: [],
    },
  ],
};

describe('FarmZonesSettings', () => {
  beforeEach(() => {
    fetchFarmsOverview.mockResolvedValue(overview);
    farmExecutionRequest.mockResolvedValue({local:false,mode:'cloud',authority:'cloud',pending:[]});
    updateGreenhouse.mockResolvedValue({
      farms: [
        { ...overview.farms[0], greenhouses: [] },
        { ...overview.farms[1], greenhouses: [{
          ...overview.farms[0].greenhouses[0],
          farm_id: 2,
        }] },
      ],
    });
  });

  it('pokazyvaet svyaz, vremya i domashnij kabinet do raskrytiya nastroek', async () => {
    const contact = '2026-11-30T09:45:10Z';
    const home = 'https://192.168.1.20:8443/app/';
    farmExecutionRequest.mockResolvedValueOnce({
      mode: 'reliability', authority: 'local', linked: true, pending: [], connection: 'offline',
      lastContact: contact, homeUrl: home, standby: { executor: 'cloud', lastContact: contact },
    });
    render(<FarmZonesSettings />);
    expect(await screen.findByText('Домашнее приложение недоступно')).toBeVisible();
    expect(screen.getByText('Фермой временно управляет облако')).toBeVisible();
    const link = screen.getByRole('link', { name: 'Открыть домашний GrowerHub' });
    expect(link).toHaveAttribute('href', home);
    expect(link.closest('section').querySelector('time')).toHaveAttribute('datetime', contact);
    expect(link.closest('section').querySelector('details')).not.toHaveAttribute('open');
  });

  it.each([true,false])('peredayet vybor privyazki pri perehode v oblako: %s', async (keepLink) => {
    const status={local:false,linked:true,homeSwitchCapable:true,mode:'reliability',authority:'local',
      revision:12,pending:[],applying:[],connection:'online'};
    farmExecutionRequest.mockImplementation((farm,action)=>Promise.resolve(action==='/conflicts'?{}:status));
    render(<FarmZonesSettings />);
    const section=(await screen.findAllByText('Связь с облаком установлена'))[0].closest('section');
    fireEvent.click(within(section).getByText('Изменить режим работы'));
    fireEvent.click(await within(section).findByRole('radio',{name:/Только облако/}));
    expect(await within(section).findByText('Можно вернуть управление домой с сайта. Для обратного перехода домашнее приложение должно быть включено.')).toBeVisible();
    if (!keepLink) fireEvent.click(within(section).getByRole('radio',{name:/Отвязать домашний сервер/}));
    fireEvent.click(within(section).getByRole('button',{name:'Применить режим'}));
    await waitFor(()=>expect(farmExecutionRequest).toHaveBeenCalledWith(1,'/changes','POST',
      expect.objectContaining({mode:'cloud',expectedRevision:12,keepLink})));
  });

  it('vozvrashchaet upravlenie privyazannomu domashnemu serveru', async () => {
    const status={local:false,linked:true,homeSwitchCapable:true,
      mode:'cloud',authority:'cloud',revision:13,pending:[],applying:[],connection:'offline'};
    farmExecutionRequest.mockImplementation((farm,action)=>Promise.resolve(action==='/conflicts'?{}:status));
    render(<FarmZonesSettings />);
    const parkedText=(await screen.findAllByText('Домашнее приложение подключено для обратного перехода. Сценарии выполняет облако.'))[0];
    const section=parkedText.closest('section');
    expect(parkedText).toBeVisible();
    fireEvent.click(within(section).getByText('Изменить режим работы'));
    fireEvent.click(within(section).getByRole('radio',{name:/Повышение надёжности/}));
    fireEvent.click(within(section).getByRole('button',{name:'Применить режим'}));
    await waitFor(()=>expect(farmExecutionRequest).toHaveBeenCalledWith(1,'/changes','POST',
      expect.objectContaining({mode:'reliability',expectedRevision:13,keepLink:true})));
  });

  afterEach(() => {
    cleanup();
    vi.clearAllMocks();
  });

  it('sohranyaet mesto tolko vybrannoj fermy s okruglennymi koordinatami bez avtomaticheskogo GPS', async () => {
    updateFarmWeatherLocation.mockResolvedValue(overview);
    render(<FarmZonesSettings />);
    const farm = (await screen.findAllByLabelText('Название фермы'))[0].closest('section');
    const view = within(farm);
    fireEvent.click(view.getByText('Место для прогноза'));
    fireEvent.change(view.getByLabelText('Широта'), { target: { value: '51.50741' } });
    fireEvent.change(view.getByLabelText('Долгота'), { target: { value: '-0.12789' } });
    fireEvent.click(view.getByRole('button', { name: 'Сохранить место' }));
    await waitFor(() => expect(updateFarmWeatherLocation).toHaveBeenCalledWith(1, { latitude: 51.51, longitude: -0.13, label: null }));
    expect(updateUserFarm).not.toHaveBeenCalled();
  });

  it('upravlyaet imenami i perenosom teplic otdelno ot konstruktora', async () => {
    render(<FarmZonesSettings />);

    const greenhouseName = await screen.findByDisplayValue('Северная теплица');
    const greenhouse = greenhouseName.closest('article');
    expect(greenhouse).not.toBeNull();
    fireEvent.click(greenhouse.querySelector('summary'));
    expect(screen.getByText(
      'Ферма — это помещение. В каждой ферме можно создать несколько теплиц и переносить их между помещениями.',
    )).toBeInTheDocument();

    fireEvent.change(within(greenhouse).getByLabelText('Ферма'), {
      target: { value: '2' },
    });
    fireEvent.click(within(greenhouse).getByRole('button', { name: 'Сохранить' }));

    await waitFor(() => {
      expect(updateGreenhouse).toHaveBeenCalledWith(11, {
        farm_id: 2,
        name: 'Северная теплица',
        enabled: true,
      });
    });
    expect(createGreenhouse).not.toHaveBeenCalled();
    expect(createUserFarm).not.toHaveBeenCalled();
    expect(deleteGreenhouse).not.toHaveBeenCalled();
    expect(deleteUserFarm).not.toHaveBeenCalled();
    expect(updateUserFarm).not.toHaveBeenCalled();
  });
});
