import { useEffect, useState } from 'react';
import { farmExecutionRequest } from '../../api/selfService';
import { translateApp as t } from '../../locales/i18n';
import Button from '../../components/ui/Button';

const modes = { cloud: 'Облако', reliability: 'Повышение надёжности', autonomous: 'Автономная работа',
  observation: 'Наблюдение', handover: 'Передача управления' };

function downloadPairing(value, farmId) {
  const url = URL.createObjectURL(new Blob([JSON.stringify(value)], { type: 'application/json' }));
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = `growerhub-farm-${farmId}.json`;
  anchor.click();
  window.setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export default function FarmExecutionPanel({ farmId }) {
  const [state, setState] = useState(null);
  const [selected, setSelected] = useState('reliability');
  const [when, setWhen] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [opened, setOpened] = useState(false);
  const [disconnected, setDisconnected] = useState(false);
  useEffect(() => {
    let current = true;
    const refresh = () => farmExecutionRequest(farmId).then(s => { if (current) setState(s); })
      .catch(e => { if (current) setError(e.message); });
    refresh();
    const timer = opened ? window.setInterval(refresh, 10000) : null;
    return () => { current = false; if (timer) window.clearInterval(timer); };
  }, [farmId, opened]);

  const act = async (call) => {
    setBusy(true); setError('');
    try { const result = await call(); setState(result ?? await farmExecutionRequest(farmId)); }
    catch (e) { setError(e.message || t('Не удалось сохранить изменения')); }
    finally { setBusy(false); }
  };
  return <details onToggle={e => setOpened(e.currentTarget.open)}>
    <summary>{t('Где работает ферма')}{state && <> · {t(state.mode === 'autonomous' ? 'Ферма переведена в автономный режим' : modes[state.mode])}</>}</summary>
    {error && <p role="alert">{error}</p>}
    {state && <>
      {state.observation && <p>{t('Установка получает показания. Команды оборудованию пока отправляет облако.')}</p>}
      {state.lastContact && <p>{t('Последняя подтверждённая связь')} · {new Date(state.lastContact).toLocaleString()}</p>}
      {state.local ? <label>{t('Файл привязки с сайта')}
        <input type="file" accept=".json,application/json" disabled={busy || state.authority === 'local'} onChange={e => {
          const file = e.target.files?.[0]; e.target.value = '';
          if (file) act(async () => {
            if (file.size > 2048) throw new Error(t('Проверьте файл привязки'));
            return farmExecutionRequest(farmId,'/import','POST',JSON.parse(await file.text()));
          });
        }}/></label> : state.authority === 'cloud' &&
        <Button type="button" disabled={busy} onClick={() => act(async () => {
          const pairing = await farmExecutionRequest(farmId,'/pair','POST');
          downloadPairing(pairing,farmId);
        })}>{t('Скачать привязку локального сервера')}</Button>}
      {!state.observation && state.authority === 'local' && <form onSubmit={e => {
        e.preventDefault();
        act(() => farmExecutionRequest(farmId,'/changes','POST',{ id:crypto.randomUUID(), mode:selected, expectedRevision:state.revision,
          applyAfter:when ? new Date(when).toISOString() : null }));
      }}>
        <label>{t('Режим работы')}<select value={selected} onChange={e => setSelected(e.target.value)}>
          {['reliability','autonomous',...(!state.local ? ['cloud'] : [])].map(key => <option key={key} value={key}>{t(modes[key])}</option>)}
        </select></label>
        <label>{t('Применить позже')}<input type="datetime-local" value={when} onChange={e => setWhen(e.target.value)}/></label>
        <Button type="submit" disabled={busy || selected === state.mode}>{t('Запланировать смену режима')}</Button>
      </form>}
      {state.pending.map(change => <p key={change.id}>{t(modes[change.mode])} · {new Date(change.applyAfter).toLocaleString()} {' '}
        <Button type="button" disabled={busy} onClick={() => act(() => farmExecutionRequest(farmId,'/changes/'+change.id,'DELETE'))}>{t('Отменить')}</Button>
        {!state.local && change.mode === 'cloud' && <>
          <label><input type="checkbox" checked={disconnected} onChange={e => setDisconnected(e.target.checked)}/>
            {t('Прежний локальный исполнитель отключён от оборудования')}</label>
          <Button type="button" disabled={busy || !disconnected} onClick={() => act(() => farmExecutionRequest(farmId,'/recover','POST',
            {change:change.id,oldExecutorDisconnected:true}))}>{t('Завершить возврат в облако')}</Button>
        </>}
      </p>)}
    </>}
  </details>;
}
