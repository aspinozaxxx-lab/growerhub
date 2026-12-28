import { useState } from 'react';
import { Link } from 'react-router-dom';
import { Clock3, SlidersHorizontal } from 'lucide-react';
import Button from '../../components/ui/Button';
import { getCurrentLocale, translateApp as t } from '../../locales/i18n';
import { formatDateTimeDDMMYYYY } from '../../utils/formatters';
import { SCENARIO_LABELS, SLOT_ROLE_LABELS } from '../farm/farmModel';
import useResourceControls from './useResourceControls';
import './ResourceControls.css';

const switchRoles = new Set(['LIGHT_SWITCH', 'EXHAUST_SWITCH', 'AC_SWITCH']);
const states = { loading: 'Проверяем управление…', pending: 'Ждём подтверждения устройства', active: 'Устройство подтвердило состояние', blocked: 'Уступает более важному сценарию', error: 'Устройство не подтвердило команду', idle: 'Нет активного управления' };
const time = value => value ? new Date(value.endsWith('Z') || /[+-]\d\d:\d\d$/.test(value) ? value : `${value}Z`)
  .toLocaleTimeString(getCurrentLocale(), { hour: '2-digit', minute: '2-digit' }) : '';
const isManual = demand => demand.sourceType === 'manual';
const sourceLabel = value => t(value === 'ROOM_CLIMATE' ? 'Климат фермы' : SCENARIO_LABELS[value] || value);
const reasonLabel = value => {
  if (value?.includes(' · ')) return value.split(' · ').map(reasonLabel).join(' · ');
  const issue = /^(«.+»|Климат|Климат фермы|Освещение): (.+)$/.exec(value || '');
  if (issue) return [t(issue[1]), t(issue[2])].join(' · ');
  const temperature = /^Температура (-?[\d.]+) °C$/.exec(value || '');
  const humidity = /^Влажность воздуха ([\d.]+)% выше порога ([\d.]+)%$/.exec(value || '');
  return temperature ? t('Температура {{temperature}} °C', { temperature: temperature[1] })
    : humidity ? t('Влажность воздуха {{humidity}}% выше порога {{threshold}}%', { humidity: humidity[1], threshold: humidity[2] }) : t(value || '');
};
const stateOf = (value, resource) => {
  const text = String(value).toLowerCase();
  if (value != null && text === String(resource.on_value ?? 'ON').toLowerCase()) return true;
  if (value != null && text === String(resource.off_value ?? 'OFF').toLowerCase()) return false;
  return value === true || text === 'on' ? true : value === false || text === 'off' ? false : null;
};
const valueLabel = (value, resource) => stateOf(value, resource) === true ? t('Включено') : stateOf(value, resource) === false ? t('Выключено') : t('Нет данных');

function ResourceControlRow({ resource, control, manager }) {
  const [editing, setEditing] = useState(false);
  const [value, setValue] = useState('ON');
  const [minutes, setMinutes] = useState('15');
  const [policy, setPolicy] = useState(null);
  const name = t(SLOT_ROLE_LABELS[resource.role] || resource.role);
  const manual = control?.demands?.find(isManual);
  const disabled = manager.busy !== null;
  const status = control?.status || 'loading';
  const open = () => { setValue(stateOf(control?.actualValue ?? resource.current_value, resource) === true ? 'OFF' : 'ON'); setPolicy(null); setEditing(true); };
  const submit = async event => {
    event.preventDefault();
    if (await manager.set(resource.id, value, Number(minutes) * 60)) setEditing(false);
  };

  return <li className={`resource-control-row${status === 'error' ? ' is-error' : ''}`}>
    <div className="resource-control-summary"><div><strong>{name}</strong><span>{resource.label}</span></div>
      <span className="resource-control-actual">{valueLabel(control?.actualValue ?? resource.current_value, resource)}</span></div>
    <p className="resource-control-owner">{sourceLabel(control?.sourceName || states[status])}
      {control?.expiresAt && <span><Clock3 size={13} aria-hidden="true" />{t('До {{time}}', { time: time(control.expiresAt) })}</span>}</p>
    {control?.desiredValue != null && <small className="resource-control-detail">{t('Должно быть: {{state}}', { state: valueLabel(control.desiredValue, resource) })}</small>}
    {control && status === 'idle' && <small className="resource-control-detail">{t('Сценарии не задают состояние. Устройство сохраняет последнее состояние.')}</small>}
    {control && status !== 'idle' && <small className="resource-control-detail">{t(status === 'active' && control.actualConfirmed === false ? 'Нет свежего подтверждения устройства' : states[status] || status)}{control.reason ? ` · ${reasonLabel(control.reason)}` : ''}</small>}
    {control?.actualAt && <small className="resource-control-detail">{t('Последнее показание')} · {formatDateTimeDDMMYYYY(control.actualAt)}</small>}
    {control?.selectionReason && <small className="resource-control-detail">{reasonLabel(control.selectionReason)}{control.priority != null ? ` · ${t('Приоритет')}: ${control.priority}` : ''}</small>}
    {control?.error && <p role="alert">{t(control.error)}</p>}
    {control?.warning && <p className="resource-control-warning" role="status">{t('Нет данных для автоматизации')}: {reasonLabel(control.warning)}. {['rule', 'scenario'].includes(control.sourceType)
      ? t('Управление продолжается по другому сценарию.')
      : t('Аварийное состояние: {{state}}', { state: valueLabel(control.sourceType === 'emergency' ? control.desiredValue : control.policy?.emergency, resource) })}</p>}
    {control?.sources?.length > 0 && <div className="resource-control-sources"><h3>{t('Используют устройство')}</h3><ul>{control.sources.map(source => {
      const demand = control.demands?.find(d => d.sourceType === source.sourceType && d.sourceId === source.sourceId);
      return <li key={`${source.sourceType}:${source.sourceId}`}><Link to={source.sourceType === 'rule'
        ? `/app/automations/?rule=${encodeURIComponent(source.sourceId)}` : '/app/automations/'}>{sourceLabel(source.sourceName)}</Link>
        <small>{source.scopeName}</small><span>{demand ? t('Запрашивает: {{state}}', { state: valueLabel(demand.desiredValue, resource) }) : reasonLabel(source.reason)}</span>
        {demand && <small>{t('Приоритет')}: {demand.priority} · {reasonLabel(demand.reason)}</small>}
      </li>;
    })}</ul></div>}
    {control?.sources?.length === 0 && <small className="resource-control-detail">{t('Нет настроенных сценариев для этого устройства')}</small>}
    {control?.demands?.length > 1 && <details className="resource-control-demands"><summary>{t('Другие требования')}: {control.demands.length - 1}</summary>
      <ul>{control.demands.filter(d => d.sourceId !== control.sourceId || d.sourceType !== control.sourceType).map(d => <li key={d.id || `${d.sourceType}:${d.sourceId}`}>
        <span>{sourceLabel(d.sourceName)} · {valueLabel(d.desiredValue, resource)}</span><small>{t('Приоритет')}: {d.priority}{d.expiresAt ? ` · ${t('До {{time}}', { time: time(d.expiresAt) })}` : ''}</small>
        {d.error && <small className="resource-control-demand-error">{t(d.error)}</small>}
      </li>)}</ul></details>}
    <div className="resource-control-actions"><Button size="sm" disabled={disabled || !control || resource.ready === false} onClick={open}>{t('Изменить на время')}</Button>
      {manual && <Button size="sm" disabled={disabled} onClick={() => manager.release(resource.id, manual)}>{t('Снять ручное управление')}</Button>}
      {control?.policy && <Button size="sm" disabled={disabled} onClick={() => { setPolicy({ ...control.policy }); setEditing(false); }}>{t('Базовый и аварийный режимы')}</Button>}</div>
    {policy && <form className="resource-control-editor resource-control-policy" onSubmit={async event => {
      event.preventDefault(); if (await manager.savePolicy(resource.id, policy)) setPolicy(null);
    }}>
      <p>{t('Когда сценарии не управляют устройством')}</p>
      <label>{t('Базовое состояние')}<select value={policy.baseline} disabled={disabled} onChange={event => setPolicy({ ...policy, baseline: event.target.value })}>
        <option value="OFF">{t('Выключено')}</option><option value="ON">{t('Включено')}</option></select></label>
      <label>{t('Если не хватает показаний')}<select value={policy.emergency} disabled={disabled} onChange={event => setPolicy({ ...policy, emergency: event.target.value })}>
        <option value="OFF">{t('Выключено')}</option><option value="ON">{t('Включено')}</option></select></label>
      <small>{t('Между сценариями действует базовый режим. Если показания пропали и нет других команд от сценариев, действует аварийный. Ручная команда важнее обоих режимов.')}</small>
      {resource.role === 'EXHAUST_SWITCH' && policy.revision === 0 && <small>{t('По умолчанию обдув, включённый климатом, продолжается при задержке показаний. Сохранение заменит это поведение выбранным аварийным состоянием.')}</small>}
      <small>{t('После восстановления показаний сценарии продолжат работу. Отключённая теплица задаёт устройству «выключено». Без связи команда ждёт подтверждения устройства.')}</small>
      <div><Button type="submit" variant="primary" size="sm" disabled={disabled}>{t('Сохранить режимы')}</Button><Button size="sm" disabled={disabled} onClick={() => setPolicy(null)}>{t('Отмена')}</Button></div>
    </form>}
    {editing && <form className="resource-control-editor" onSubmit={submit}>
      <p>{t('Временно управлять устройством «{{name}}»', { name })}</p>
      <label>{t('Состояние')}<select value={value} disabled={disabled} onChange={e => setValue(e.target.value)}>
        <option value="ON">{t('Включить')}</option><option value="OFF">{t('Выключить')}</option></select></label>
      <label>{t('На сколько минут')}<input type="number" min="1" max="60" required value={minutes} disabled={disabled} onChange={e => setMinutes(e.target.value)} /></label>
      <small>{t('На это время ручное управление важнее сценариев. Затем GrowerHub заново оценит их условия.')}</small>
      <div><Button type="submit" variant="primary" size="sm" disabled={disabled}>{t('Подтвердить')}</Button><Button size="sm" disabled={disabled} onClick={() => setEditing(false)}>{t('Отмена')}</Button></div>
    </form>}
  </li>;
}

export default function ResourceControls({ resources, refreshKey, scopeName, manager: sharedManager }) {
  const switches = (resources || []).filter(resource => switchRoles.has(resource.role));
  const localManager = useResourceControls(switches.length && !sharedManager ? refreshKey : null);
  const manager = sharedManager || localManager;
  if (!switches.length) return null;
  return <section className="resource-controls ym-hide-content" aria-label={t('Кто управляет: {{name}}', { name: scopeName })}>
    <header><SlidersHorizontal size={18} aria-hidden="true" /><h2>{t('Кто сейчас управляет')}</h2><span>{scopeName}</span></header>
    {manager.error && <div className="resource-controls-error" role="alert">{manager.error}<Button size="sm" disabled={manager.busy !== null} onClick={manager.refresh}>{t('Проверить состояние')}</Button></div>}
    <ul>{switches.map(resource => <ResourceControlRow key={resource.id} resource={resource} control={manager.controls.find(c => c.resourceId === resource.id)} manager={manager} />)}</ul>
  </section>;
}
