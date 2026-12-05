import { useCallback, useEffect, useState } from 'react';
import { farmExecutionRequest } from '../../api/selfService';
import Button from '../../components/ui/Button';
import { translateApp as t } from '../../locales/i18n';

const labels = {
  checking:'Проверяем каталог выпусков…', downloading:'Скачиваем обновление…', ready:'Обновление скачано',
  installing:'Устанавливаем обновление…', verifying:'Проверяем запуск приложения…', restoring:'Восстанавливаем предыдущую версию…',
  restored:'Предыдущая версия восстановлена', installed:'Обновление установлено', cancelled:'Обновление отменено',
};
const issues = { standby:'Обновление будет доступно после возврата управления домой.', watering:'Идёт полив. Установите обновление после его завершения.', space:'Для копии базы недостаточно свободного места.',
  health:'Новая версия не прошла проверку запуска.', checksum:'Проверка целостности не прошла. Скачайте обновление ещё раз.',
  offline:'Загрузка остановлена при переходе в автономный режим.', update_failed:'Не удалось завершить обновление. Проверьте связь и повторите попытку.' };

export default function FarmSoftwarePanel({farmId}) {
  const [data,setData]=useState(null);
  const [message,setMessage]=useState('');
  const [confirm,setConfirm]=useState(false);
  const [queued,setQueued]=useState(false);
  const refresh=useCallback(async () => {
    const next=await farmExecutionRequest(farmId,'/software');
    setData(next);
    setMessage('');
  },[farmId]);
  useEffect(() => {
    let active=true;
    const read=async () => {
      try { const next=await farmExecutionRequest(farmId,'/software'); if(active){setData(next);setMessage('');} }
      catch { if(active) setMessage(t('Ожидаем ответа локального сервера…')); }
    };
    read();
    const timer=window.setInterval(read,3000);
    return () => { active=false; window.clearInterval(timer); };
  },[farmId]);
  const act=async action => {
    setQueued(true);setConfirm(false);
    try {
      await farmExecutionRequest(farmId,'/software/'+action,'POST',{release:data?.availableId || null});
      setMessage(t('Запрос принят'));
      await refresh();
    } catch(e) { setMessage(e.message); }
    finally { setQueued(false); }
  };
  const busy=['checking','downloading','installing','verifying','restoring'].includes(data?.stage);
  const available=data?.availableId && data?.availableId!==data?.installedId;
  return <section className="farm-software" aria-label={t('Обновления приложения')}>
    <h3>{t('Обновления приложения')}</h3>
    {data?.installedVersion && <p>{t('Установленная версия')} <strong>{data.installedVersion}</strong></p>}
    {available && <p>{t('Доступная версия')} <strong>{data.availableVersion}</strong> · {Math.ceil(data.bytes/1048576)} {t('МБ')}</p>}
    {data?.availableId && !available && <p>{t('У вас актуальная версия')}</p>}
    {data && !data.onlineCheck && <p>{t('Для проверки новых выпусков нужен подключённый аккаунт и обмен с облаком.')}</p>}
    <div role="status">{labels[data?.stage] && t(labels[data.stage])} {data?.stage==='downloading' && data.bytes>0 && <progress value={data.received || 0} max={data.bytes}/>}
      {issues[data?.error] && <p>{t(issues[data.error])}</p>} {message}</div>
    {!busy && !confirm && <div className="farm-software__actions">
      {available && (data.downloaded || data.onlineCheck) && <Button type="button" variant="primary" disabled={queued} onClick={()=>setConfirm(true)}>{t('Обновить приложение')}</Button>}
      {data?.onlineCheck && <Button type="button" disabled={queued} onClick={()=>act('check')}>{t('Проверить обновления')}</Button>}
      {available && data.onlineCheck && !data.downloaded && <Button type="button" disabled={queued} onClick={()=>act('download')}>{t('Скачать для установки позже')}</Button>}
    </div>}
    {confirm && <div><p>{t('Во время установки локальный GrowerHub ненадолго перезапустится. Сервер сохранит базу и проверит новый выпуск.')}</p>
      <Button type="button" onClick={()=>act(data.downloaded?'install':'update')}>{t('Установить и перезапустить')}</Button>
      <Button type="button" onClick={()=>setConfirm(false)}>{t('Позже')}</Button></div>}
    {['checking','downloading'].includes(data?.stage) && <Button type="button" onClick={()=>act('cancel')}>{t('Отменить')}</Button>}
  </section>;
}
