import { useEffect, useState } from 'react';
import { enablePermitJoin, fetchCoordinatorOverview, fetchCoordinatorPairing } from '../api/selfService';
import { translateApp } from '../locales/i18n';
import { formatTimeHHMM } from '../utils/formatters';
import Button from './ui/Button';
import Modal from './ui/Modal';

const PAIRING_SECONDS = 180;
const homeStates = {
  online: 'В сети через домашний сервер', offline: 'Координатор вне сети',
  disconnected: 'Нет связи с домашним сервером', waiting: 'Ждём сведений от домашнего сервера',
  autonomous: 'Ферма переведена в автономный режим', transition: 'Идёт передача управления',
};
export const homePairingLabel = state => translateApp(homeStates[state] || 'Статус неизвестен');

const pairingOpen = (bridge) => bridge?.permit_join === true
  && (bridge.permit_join_end == null || bridge.permit_join_end > Date.now());

export default function CoordinatorPairing({ coordinator, onClose }) {
  const home = Boolean(coordinator.home_pairing);
  const [bridge, setBridge] = useState(null);
  const [sending, setSending] = useState(false);
  const [request, setRequest] = useState(null);
  const [commandError, setCommandError] = useState('');
  const [readError, setReadError] = useState('');

  useEffect(() => {
    const controller = new AbortController();
    let poll;
    const refresh = async () => {
      try {
        let next;
        if (home) {
          const status = await fetchCoordinatorPairing(coordinator.id, { signal: controller.signal });
          next = { state: status?.state, permit_join: status?.open, permit_join_end: status?.endsAt };
        } else {
          next = (await fetchCoordinatorOverview(coordinator.id, { signal: controller.signal })).bridge;
        }
        if (controller.signal.aborted) return;
        setBridge(next);
        setReadError('');
        if (request && next?.permit_join === request.open && pairingOpen(next) === request.open) {
          setRequest(null);
          setCommandError('');
        }
      } catch (error) {
        if (!controller.signal.aborted) setReadError(error.message || translateApp('Не удалось проверить состояние сопряжения.'));
      } finally {
        if (!controller.signal.aborted) poll = window.setTimeout(refresh, 3000);
      }
    };
    refresh();
    const timeout = request && window.setTimeout(() => {
      setCommandError(translateApp('Координатор пока не подтвердил команду. Проверьте связь с Zigbee2MQTT.'));
    }, home ? 40000 : 15000);
    return () => {
      controller.abort();
      window.clearTimeout(poll);
      window.clearTimeout(timeout);
    };
  }, [coordinator.id, home, request]);

  const open = pairingOpen(bridge);
  const reachable = home ? bridge?.state === 'online' && typeof bridge.permit_join === 'boolean'
    : ['PROVISIONING', 'ONLINE'].includes(coordinator.status) && bridge?.state !== 'offline';
  const waiting = Boolean(request && !commandError);
  const send = async () => {
    setSending(true);
    setRequest(null);
    setCommandError('');
    try {
      await enablePermitJoin(coordinator.id, open ? 0 : PAIRING_SECONDS);
      setRequest({ open: !open });
    } catch (error) {
      setCommandError(error.message || translateApp('Не удалось отправить команду сопряжения.'));
    } finally {
      setSending(false);
    }
  };

  let message = translateApp('Включите сопряжение, затем переведите датчик или розетку в режим подключения по инструкции устройства.');
  if (home && !reachable) message = homePairingLabel(bridge?.state ?? coordinator.home_pairing.state);
  else if (!reachable) message = translateApp('Координатор вне сети. Проверьте подключение Zigbee2MQTT.');
  else if (waiting) message = translateApp('Команда отправлена. Ждём подтверждения Zigbee2MQTT.');
  else if (!bridge) message = translateApp('Проверяем состояние сопряжения…');
  else if (open) message = bridge.permit_join_end
    ? translateApp('Сопряжение открыто до {{time}}. Переведите устройство в режим подключения.', { time: formatTimeHHMM(bridge.permit_join_end) })
    : translateApp('Сопряжение открыто. Переведите устройство в режим подключения.');

  return (
    <Modal isOpen title={translateApp('Добавить Zigbee-устройство')} onClose={onClose} presentation="sheet">
      <div className="coordinator-pairing">
        <strong>{coordinator.name}</strong>
        {readError ? <p role="alert">{readError}</p> : <p role="status">{message}</p>}
        {commandError && <p role="alert">{commandError}</p>}
        <Button variant="primary" onClick={send} isLoading={sending}
          disabled={!reachable || !bridge || Boolean(readError) || waiting}>
          {translateApp(open ? 'Завершить сопряжение' : 'Включить сопряжение на 3 минуты')}
        </Button>
      </div>
    </Modal>
  );
}
