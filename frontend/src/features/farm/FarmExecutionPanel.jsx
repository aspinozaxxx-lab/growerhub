import { useEffect, useState } from 'react';
import { farmExecutionRequest } from '../../api/selfService';
import { translateApp as t, getIntlLocale } from '../../locales/i18n';
import Button from '../../components/ui/Button';
import FarmSoftwarePanel from './FarmSoftwarePanel';
import FarmTransferPanel from './FarmTransferPanel';
import { getUiTimeZone } from '../../utils/formatters';
import { Cloud, ExternalLink, House, Server } from 'lucide-react';
import './FarmExecutionPanel.css';

const modes = { cloud: 'Только облако', reliability: 'Повышение надёжности', autonomous: 'Автономная работа',
  observation: 'Наблюдение', handover: 'Передача управления' };

const executors = {
  local: 'Фермой управляет домашний сервер',
  cloud: 'Фермой временно управляет облако',
  waiting: 'Передача управления · ожидаем подтверждение',
  local_waiting_history: 'Домашний сервер управляет оборудованием. Полив ждёт сверки с облаком.',
};

const connections = {
  online: 'Связь с облаком установлена', offline: 'Связь с облаком потеряна',
  waiting: 'Ожидаем первый контакт', paused: 'Обмен с облаком приостановлен',
  unknown: 'Не удалось проверить связь',
};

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
  const [statusError, setStatusError] = useState(false);
  const [selected, setSelected] = useState('reliability');
  const [when, setWhen] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [opened, setOpened] = useState(false);
  const [disconnected, setDisconnected] = useState(false);
  const [keepLink, setKeepLink] = useState(true);
  const [code, setCode] = useState('');
  const [issued, setIssued] = useState(null);
  const [conflicts, setConflicts] = useState({});
  useEffect(() => {
    if (['cloud','autonomous','reliability'].includes(state?.mode)) setSelected(state.mode);
    setKeepLink(true);
    setWhen('');
  },[state?.mode,farmId]);
  useEffect(() => {
    let current = true;
    let timer;
    const refresh = async () => {
      let repeat = true;
      try {
        const next = await farmExecutionRequest(farmId);
        repeat = opened || next.linked;
        if (current) { setState(next); setStatusError(false); }
      } catch {
        if (current) setStatusError(true);
      } finally {
        if (current && repeat) timer = window.setTimeout(refresh, 15000);
      }
    };
    refresh();
    return () => { current = false; window.clearTimeout(timer); };
  }, [farmId, opened]);
  useEffect(() => {
    if (!opened || !state?.linked) return undefined;
    let live=true;
    farmExecutionRequest(farmId,'/conflicts').then(v=>{if(live)setConflicts(v);}).catch(()=>{});
    return ()=>{live=false;};
  },[farmId,opened,state?.linked,state?.lastContact]);

  const act = async (call) => {
    setBusy(true); setError('');
    try { const result = await call(); setState(result ?? await farmExecutionRequest(farmId)); }
    catch (e) { setError(e.message || t('Не удалось сохранить изменения')); }
    finally { setBusy(false); }
  };
  const connection = statusError ? 'unknown' : state?.connection;
  const connectionText = !state?.local && connection==='offline'
    ? 'Домашнее приложение недоступно' : connections[connection] || connections.unknown;
  const parked = state?.authority==='cloud' && state.mode==='cloud';
  const unlinkNow = parked && selected==='cloud' && !keepLink;
  const managed = !state?.local && ((selected==='cloud' && (!parked || unlinkNow)) || (selected==='reliability' && parked));
  const options = !state || state.observation ? [] : state.local
    ? state.authority==='local' ? ['reliability','autonomous'] : []
    : state.authority==='local' && state.mode!=='autonomous' ? ['reliability','autonomous','cloud']
      : parked && state.linked ? ['cloud','reliability'] : [];
  const pending = state?.pending ?? [];
  const applying = state?.applying ?? [];
  const emergencyPending = pending.find(change => change.mode==='cloud' && change.keepLink==null);
  const canApply = !busy && !applying.length && (selected!==state?.mode || unlinkNow) &&
    (!managed || state?.homeSwitchCapable || unlinkNow);
  const date = state?.lastContact && new Intl.DateTimeFormat(getIntlLocale(), {
    year: 'numeric', month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit',
    second: '2-digit', timeZone: getUiTimeZone(),
  }).format(new Date(state.lastContact));
  return <section className="farm-execution">
    <header><Server size={20} aria-hidden="true"/><strong>{t('Где работает ферма')}</strong>{state && <span>{t(state.mode === 'autonomous' ? 'Ферма переведена в автономный режим' : modes[state.mode])}</span>}</header>
    {(state?.linked || statusError) && <div className="farm-execution__connection">
      <strong className={connection === 'online' ? 'status-ok' : undefined}>{t(connectionText)}</strong>
      {state?.standby && <strong>{t(executors[state.standby.executor] || executors.waiting)}</strong>}
      {!state?.local && parked && state.linked && <span>{t('Домашнее приложение подключено для обратного перехода. Сценарии выполняет облако.')}</span>}
      {state?.local && parked && <strong>{t('Сценарии выполняются только в облаке')}</strong>}
      {state?.standby?.lastContact && state.standby.executor !== 'local' && <span>{t('Контакт со службой координатора')} · <time dateTime={state.standby.lastContact}>
        {new Date(state.standby.lastContact).toLocaleTimeString(getIntlLocale(), {timeZone:getUiTimeZone()})}</time></span>}
      {date && <span>{t('Последний контакт')} · <time dateTime={state.lastContact}>{date}</time></span>}
      {!state?.local && state?.homeUrl && <a href={state.homeUrl} target="_blank" rel="noopener noreferrer">
        {t('Открыть домашний GrowerHub')} <ExternalLink size={15} aria-hidden="true"/></a>}
    </div>}
    <details onToggle={e => {if(e.target===e.currentTarget)setOpened(e.currentTarget.open);}}>
    <summary>{t('Изменить режим работы')}</summary>
    <div className="farm-execution__body">
    {error && <p role="alert">{error}</p>}
    {state && <>
      {state.observation && <p>{t('Установка получает показания. Команды оборудованию пока отправляет облако.')}</p>}
      {state.local && state.linked && state.authority==='unassigned' && <FarmTransferPanel farmId={farmId}/>}
      {!state.local && state.mode==='autonomous' && <p>{t('Чтобы штатно перейти на облако, сначала включите повышение надёжности в домашнем кабинете. При утрате сервера доступен аварийный возврат.')}</p>}
      {state.local && parked && <p>{t('Чтобы вернуть управление этому серверу, выберите повышение надёжности на сайте GrowerHub.')}</p>}
      {state.localOnlyBoards?.length > 0 && <p>{t('Эти Grovika работают только с домашним сервером. Для резервной связи добавьте плату в тот же аккаунт на сайте. После возврата в режим повышения надёжности сервер сверит привязку автоматически.')} {state.localOnlyBoards.join(', ')}</p>}
      {!state.local && state.authority==='fenced' && <div><p>{t('Домашний сервер переносит сценарии и подключает устройства.')}</p>
        <Button type="button" disabled={busy} onClick={()=>act(()=>farmExecutionRequest(farmId,'/abort','POST'))}>{t('Отменить передачу управления')}</Button></div>}
      {!state.local && state.authority==='cloud' && !state.homeSwitchCapable && <>
        <Button type="button" disabled={busy} onClick={()=>act(async()=>{setIssued(await farmExecutionRequest(farmId,'/code','POST'));})}>
          {t('Получить код подключения')}</Button>
        {issued && <p role="status">{t('Введите этот код на домашнем сервере')} <strong>{issued.code}</strong> · {t('Действует до')} {new Date(issued.expiresAt).toLocaleTimeString()}</p>}
      </>}
      {state.local && !state.linked && state.authority==='unassigned' && <form onSubmit={e=>{e.preventDefault();act(()=>farmExecutionRequest(farmId,'/connect','POST',{code:code.trim().toUpperCase()}));}}>
        <label>{t('Код с сайта GrowerHub')} <input autoComplete="off" spellCheck="false" maxLength={29} value={code} onChange={e=>setCode(e.target.value)}/></label>
        <Button type="submit" disabled={busy || !code.trim()}>{t('Подключить аккаунт')}</Button>
      </form>}
      {!state.linked && state.authority!=='local' && <details><summary>{t('Подключение с помощью файла')}</summary>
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
        })}>{t('Скачать привязку локального сервера')}</Button>}</details>}
      {options.length > 0 && <form onSubmit={e => {
        e.preventDefault();
        if (!canApply) return;
        act(() => farmExecutionRequest(farmId,'/changes','POST',{
          id:crypto.randomUUID(), mode:selected, expectedRevision:state.revision,
          applyAfter:when && !unlinkNow ? new Date(when).toISOString() : null,
          ...(managed ? {keepLink:selected==='reliability' || keepLink} : {})
        }));
      }}>
        <fieldset><legend>{t('Режим работы')}</legend><div className="farm-execution__options">
          {options.map(key=>{
            const Icon=key==='autonomous'?House:Cloud;
            return <label className="farm-execution__option" key={key}>
              <input type="radio" name={'execution-'+farmId} value={key} checked={selected===key}
                disabled={key==='reliability' && (!state.linked || parked && !state.homeSwitchCapable)}
                onChange={()=>setSelected(key)}/><Icon size={18} aria-hidden="true"/>
              <strong>{t(modes[key])}</strong><small>{t(key==='autonomous'?'Управление и настройки остаются в домашней сети.':
                key==='reliability'?'Домашний GrowerHub выполняет сценарии и обменивается настройками с сайтом.':'Облако выполняет сценарии. Для Zigbee продолжает работать координатор с облачным коннектором.')}</small></label>;
          })}
        </div></fieldset>
        {!state.local && state.linked && selected==='cloud' && <fieldset className="farm-execution__link-choice">
          <legend>{t('Что сделать с домашним подключением')}</legend>
          <label><input type="radio" name={'cloud-link-'+farmId} checked={keepLink} onChange={()=>setKeepLink(true)}/>
            <span><strong>{t('Сохранить привязку')}</strong><small>{t('Можно вернуть управление домой с сайта. Для обратного перехода домашнее приложение должно быть включено.')}</small></span></label>
          <label><input type="radio" name={'cloud-link-'+farmId} checked={!keepLink} onChange={()=>setKeepLink(false)}/>
            <span><strong>{t('Отвязать домашний сервер')}</strong><small>{t('Доступ прежней установки будет отозван. Для возврата понадобится новое подключение.')}</small></span></label>
        </fieldset>}
        {managed && !state.homeSwitchCapable && !unlinkNow && <p>{t('Для штатной передачи обновите домашний GrowerHub и дождитесь его связи с сайтом.')}</p>}
        {!unlinkNow && <details><summary>{t('Применить позже')}</summary><input aria-label={t('Применить позже')} type="datetime-local" value={when} onChange={e => setWhen(e.target.value)}/></details>}
        <Button type="submit" variant="primary" disabled={!canApply}>{t(unlinkNow?'Отвязать домашний сервер':when?'Запланировать смену режима':'Применить режим')}</Button>
      </form>}
      {applying.map(change => <p key={change.id} role="status">{t(change.keepLink==null?'Ожидаем подтверждения от оборудования':'Передаём управление и сверяем журнал') } · {t(modes[change.mode])}</p>)}
      {pending.map(change => <div className="farm-execution__pending" key={change.id}>
        {t(modes[change.mode])} · {new Date(change.applyAfter).toLocaleString()} {' '}
        {change.keepLink!=null && <p>{t('Передача начнётся, когда домашнее приложение и оборудование готовы и полив завершён.')}</p>}
        <Button type="button" disabled={busy} onClick={() => act(() => farmExecutionRequest(farmId,'/changes/'+change.id,'DELETE'))}>{t('Отменить')}</Button>
      </div>)}
      {!state.local && (state.authority==='local' || applying.some(c=>c.keepLink!=null)) && <details>
        <summary>{t('Аварийный возврат в облако')}</summary>
        <p>{t('Используйте этот вариант, если домашний сервер утрачен. Подключите оборудование к облаку и отключите прежний путь управления.')}</p>
        {!emergencyPending && <Button type="button" disabled={busy || applying.some(c=>c.keepLink==null)} onClick={() => act(() =>
          farmExecutionRequest(farmId,'/changes','POST',{id:crypto.randomUUID(),mode:'cloud',expectedRevision:state.revision}))}>
          {t('Подготовить аварийный возврат')}
        </Button>}
        {emergencyPending && <>
          <label><input type="checkbox" checked={disconnected} onChange={e => setDisconnected(e.target.checked)}/>
            {t('Прежний локальный исполнитель отключён от оборудования')}</label>
          <Button type="button" disabled={busy || !disconnected} onClick={() => act(() => farmExecutionRequest(farmId,'/recover','POST',
            {change:emergencyPending.id,oldExecutorDisconnected:true}))}>{t('Завершить возврат в облако')}</Button>
        </>}
      </details>}
      {Object.entries(conflicts).map(([path,options])=><div key={path}><p>{t('Обе стороны изменили настройку')} · {path}</p>
        {['local','cloud'].map(side=><Button key={side} type="button" disabled={busy} onClick={()=>act(async()=>{
          setConflicts(await farmExecutionRequest(farmId,'/resolve','POST',{path,useLocal:side==='local',expected:options}));
        })}>{t(side==='local'?'Оставить локальное значение':'Оставить облачное значение')} · {JSON.stringify(options[side])}</Button>)}</div>)}
      {opened && state.local && <FarmSoftwarePanel farmId={farmId}/>}
    </>}</div>
  </details></section>;
}
