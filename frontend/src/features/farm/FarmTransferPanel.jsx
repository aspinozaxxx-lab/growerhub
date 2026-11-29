import { useEffect, useRef, useState } from 'react';
import { farmExecutionRequest, localFarmTransfer, prepareStandaloneFarm } from '../../api/selfService';
import { translateApp as t } from '../../locales/i18n';
import Button from '../../components/ui/Button';

const steps = {
  queued: 'Запрос принят', importing: 'Переносим настройки фермы…', observing: 'Ферма подключена для наблюдения',
  preparing: 'Проверяем оборудование и связь с облаком…', transferring: 'Переносим сценарии и журнал…',
  connecting: 'Подключаем Grovika к локальному серверу…', activating: 'Подтверждаем управление оборудованием…',
  complete: 'Ферма работает на домашнем сервере', attention: 'Передача требует внимания',
  standalone: 'Сервер готов к автономной работе. Добавьте ферму ниже.',
};
export default function FarmTransferPanel({ farmId, onImported }) {
  const [code,setCode]=useState('');
  const [job,setJob]=useState(null);
  const [message,setMessage]=useState('');
  const [sending,setSending]=useState(false);
  const loaded=useRef(false);
  useEffect(()=>{
    let alive=true;
    const refresh=async()=>{
      try {
        const status=await localFarmTransfer();
        if (!alive) return;
        setJob(status);
        if (!farmId && status.stage==='observing' && !loaded.current) {loaded.current=true;onImported?.();}
      } catch { /* Lokalnyj backend mozhet perezapuskat'sya pri peredache. */ }
    };
    refresh();
    const timer=window.setInterval(refresh,4000);
    return ()=>{alive=false;window.clearInterval(timer);};
  },[farmId,onImported]);
  const submit=async event=>{
    event.preventDefault(); setMessage('');setSending(true);
    try {setJob(farmId ? await farmExecutionRequest(farmId,'/takeover','POST') : await localFarmTransfer(code.trim().toUpperCase()));}
    catch(e){setMessage(e.message);}
    finally {setSending(false);}
  };
  const waiting=job && !['idle','attention','observing','complete','standalone'].includes(job.stage);
  if (!farmId && job?.stage==='standalone') return <p role="status">{t(steps.standalone)}</p>;
  return <form className="farm-transfer" onSubmit={submit}>
    {!farmId && <label>{t('Код подключения фермы с сайта GrowerHub')}
      <input value={code} onChange={e=>setCode(e.target.value)} autoComplete="off" spellCheck="false" maxLength={29}/></label>}
    {farmId && <p>{t('Сервер проверит связь с устройствами и перенесёт текущие сценарии и историю поливов.')}</p>}
    {steps[job?.stage] && <p role="status">{t(steps[job.stage])}{job.detail && <> · {t(job.detail)}</>}</p>}
    {message && <p role="alert">{message}</p>}
    <Button type="submit" variant="primary" disabled={sending || waiting || (!farmId && !code.trim())}>
      {t(farmId?'Передать управление этому серверу':'Подключить существующую ферму')}</Button>
    {!farmId && <Button type="button" disabled={waiting || sending} onClick={async()=>{
      setSending(true);try {setJob(await prepareStandaloneFarm());} catch(e) {setMessage(e.message);} finally {setSending(false);}
    }}>{t('Начать новую ферму без интернета')}</Button>}
  </form>;
}
