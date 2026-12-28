import { useCallback, useState } from 'react';
import RuleCards, { RuleDetails } from '../../features/assistant/RuleCards';
import useRules from '../../features/assistant/useRules';
import { Link, useSearchParams } from 'react-router-dom';
import { ArrowUpRight, Check, ChevronRight, Clock3, Droplets, Info, Moon, Pencil, Power, Sun, Thermometer } from 'lucide-react';
import AppPageHeader from '../../components/layout/AppPageHeader';
import AppPageState from '../../components/layout/AppPageState';
import Button from '../../components/ui/Button';
import Modal from '../../components/ui/Modal';
import useCompactLayout from '../../components/layout/useCompactLayout';
import { ClimateReadings, ClimateScenarioFields } from '../../features/farm/ClimateScenarioFields';
import { FARM_SCENARIO_TYPES, SCENARIO_LABELS, listOrEmpty } from '../../features/farm/farmModel';
import LightScheduleRange from '../../features/automation/LightScheduleRange';
import useAutomations from '../../features/automation/useAutomations';
import WateringScenarioFields from '../../features/automation/WateringScenarioFields';
import WateringPlan from '../../features/automation/WateringPlan';
import ResourceControls from '../../features/automation/ResourceControls';
import { lightDuration, timeToMinutes } from '../../features/automation/lightSchedule';
import { getUiTimeZone } from '../../utils/formatters';
import { translateApp as t } from '../../locales/i18n';
import './AppAutomations.css';

const LIGHT = 'LIGHT_SCHEDULE';
const CLIMATE = 'BOX_CLIMATE';
const WATERING = 'WATERING';

function readinessFor(greenhouse, type) {
  if (greenhouse.farmEnabled === false) return { ready: false, reason: t('Ферма выключена') };
  if (greenhouse.enabled === false) return { ready: false, reason: t('Теплица выключена') };
  return greenhouse.readiness?.[type]
    || greenhouse.scenarios?.find((scenario) => scenario.scenario_type === type)?.readiness
    || { ready: false, reason: t('Назначьте необходимые слоты') };
}

function ScenarioSwitch({ greenhouse, type, automation }) {
  const scenario = automation.scenarioFor(greenhouse, type);
  const readiness = readinessFor(greenhouse, type);
  return (
    <button type="button" role="switch" className="automation-switch"
      aria-label={t('{{scenario}}: {{name}}', { scenario: t(SCENARIO_LABELS[type]), name: greenhouse.name })}
      aria-checked={scenario.enabled}
      disabled={Boolean(automation.busy) || (!scenario.enabled && !readiness.ready)}
      title={!readiness.ready ? readiness.reason : (scenario.enabled ? t('Выключить') : t('Включить'))}
      onClick={() => automation.toggleScenario(greenhouse, type)}>
      <span aria-hidden="true" />
    </button>
  );
}

function SettingsState({ greenhouse, type, automation, pendingOnly = false }) {
  const readiness = readinessFor(greenhouse, type);
  const dirty = automation.isDirty(greenhouse, type);
  if (pendingOnly && !dirty && readiness.ready) return null;
  return (
    <span className={`automation-settings-state ${dirty || !readiness.ready ? 'is-pending' : ''}`}>
      {dirty || !readiness.ready ? <Info size={14} /> : <Check size={14} />}
      {dirty ? t('Не сохранено') : (!readiness.ready ? readiness.reason : t('Настройки сохранены'))}
    </span>
  );
}

const durationLabel = (minutes) => (minutes % 60
  ? t('{{hours}} ч {{minutes}} мин', { hours: Math.floor(minutes / 60), minutes: minutes % 60 })
  : t('{{hours}} ч', { hours: minutes / 60 }));

function AppAutomations() {
  const compact = useCompactLayout();
  const [editorType, setEditorType] = useState(null);
  const automation = useAutomations();
  const { overview, farms, greenhouses, busy, error, notice } = automation;
  const [selectedId, setSelectedId] = useState(null);
  const [search, setSearch] = useSearchParams();
  const closeRule = useCallback(rule => {
    if (rule?.definition?.scopeType === 'BOX') setSelectedId(rule.definition.scopeId);
    setSearch(current => { const next = new URLSearchParams(current); next.delete('rule'); return next; }, { replace: true });
  }, [setSearch]);
  const custom = useRules({ refreshKey: overview, selectedId: search.get('rule'), onClose: closeRule });
  const openRule = rule => setSearch(current => { const next = new URLSearchParams(current); next.set('rule', rule.id); return next; });
  const scopedRule = custom.selected?.definition;
  const visibleId = scopedRule?.scopeType === 'BOX' ? scopedRule.scopeId : selectedId;
  const selected = greenhouses.find((greenhouse) => greenhouse.id === visibleId) || greenhouses[0];
  const climateState = selected?.states?.find(state => state.scenario_type === CLIMATE && state.status !== 'disabled');
  const climateIssue = climateState?.runtime?.exhaust_unavailable_reason || climateState?.unavailable_reason;
  const allScenarios = farms.flatMap((farm) => [
    ...listOrEmpty(farm.scenarios),
    ...listOrEmpty(farm.greenhouses).flatMap((greenhouse) => listOrEmpty(greenhouse.scenarios)),
  ]);
  const anyEnabled = custom.rules.some(r => r.enabled) || allScenarios.some((scenario) => scenario.enabled);
  const allEnabled = greenhouses.length > 0 && greenhouses.every((greenhouse) => (
    FARM_SCENARIO_TYPES.every((type) => automation.scenarioFor(greenhouse, type).enabled)
  ));
  const anyReady = greenhouses.some((greenhouse) => FARM_SCENARIO_TYPES.some((type) => readinessFor(greenhouse, type).ready));
  const canEnableMore = greenhouses.some((greenhouse) => FARM_SCENARIO_TYPES.some((type) => (
    !automation.scenarioFor(greenhouse, type).enabled && readinessFor(greenhouse, type).ready
  )));
  const light = selected ? automation.configFor(selected, LIGHT) : {};
  const start = timeToMinutes(light.start_time);
  const end = timeToMinutes(light.end_time);
  const duration = start !== null && end !== null ? lightDuration(start, end) : null;
  const climate = selected ? automation.configFor(selected, CLIMATE) : {};
  const humidityOnly = climate.exhaust_mode === 'humidity';
  const combinedAirflow = climate.exhaust_mode === 'temperature_and_humidity';
  const watering = selected ? automation.configFor(selected, WATERING) : {};
  const savedWatering = selected ? automation.scenarioFor(selected, WATERING) : null;
  const wateringRevision = savedWatering ? JSON.stringify([savedWatering.enabled, savedWatering.config]) : '';
  const display = (value) => value === '' || value === null || value === undefined ? '—' : value;
  const masterStatus = anyEnabled ? (allEnabled ? t('Включены') : t('Частично включены')) : t('Выключены');

  const lightEditor = selected ? (<form className="automations-light-editor" onSubmit={(event) => { event.preventDefault(); automation.saveSettings(selected, LIGHT); }}>
            <div className="automations-light-editor__title">
              <h3>{selected.name}<span>{t('Настройки освещения')}</span></h3>
              <SettingsState greenhouse={selected} type={LIGHT} automation={automation} />
            </div>
            {compact ? <div className="automations-light-editor__range"><LightScheduleRange name={selected.name} config={light} disabled={Boolean(busy)}
              onSelect={() => {}} onChange={(patch) => automation.patchConfig(selected, LIGHT, patch)} /></div> : null}
            <label>{t('Начало')}<input type="time" required step="60" value={light.start_time} disabled={Boolean(busy)}
              onChange={(event) => automation.patchConfig(selected, LIGHT, { start_time: event.target.value })} /></label>
            <label>{t('Конец')}<input type="time" required step="60" value={light.end_time} disabled={Boolean(busy)}
              onChange={(event) => automation.patchConfig(selected, LIGHT, { end_time: event.target.value })} /></label>
            <div className="automations-light-editor__duration">
              <span><Sun size={15} />{duration === null ? '—' : t('Свет: {{duration}}', { duration: durationLabel(duration) })}</span>
              <span><Moon size={15} />{duration === null ? '—' : t('Темнота: {{duration}}', { duration: durationLabel(1440 - duration) })}</span>
              {duration === 1440 ? <small>{t('Круглосуточно')}</small> : (start > end ? <small>{t('Через полночь')}</small> : null)}
            </div>
            <Button type="submit" variant="primary" disabled={Boolean(busy) || duration === null || !automation.isDirty(selected, LIGHT)}
              isLoading={busy === `${selected.id}:${LIGHT}`}>{t('Сохранить')}</Button>
            <p className="automations-light-editor__help"><Info size={14} />{t('Края — начало и конец. Середина — перенос интервала.')}</p>
          </form>) : null;
  const climateEditor = selected ? (<form className="automations-settings-panel" aria-label={t('Климат: {{name}}', { name: selected.name })}
            onSubmit={(event) => { event.preventDefault(); automation.saveSettings(selected, CLIMATE); }}>
            <header className="automations-panel-heading">
              <Thermometer className="automations-panel-icon" size={25} />
              <div><h2>{t('Климат')}<span> · {selected.name}</span></h2><SettingsState greenhouse={selected} type={CLIMATE} automation={automation} /></div>
              {!compact ? <ScenarioSwitch greenhouse={selected} type={CLIMATE} automation={automation} /> : null}
            </header>
            <fieldset disabled={Boolean(busy)}>
              <ClimateScenarioFields config={automation.configFor(selected, CLIMATE)}
                readiness={selected.readiness?.[CLIMATE]} runtime={climateState?.runtime} issue={climateIssue}
                onChange={(field, value) => automation.patchConfig(selected, CLIMATE, { [field]: value })} />
            </fieldset>
            <footer><Button type="submit" variant="secondary" size="sm" disabled={Boolean(busy) || !automation.isDirty(selected, CLIMATE)}
              isLoading={busy === `${selected.id}:${CLIMATE}`}>{t('Сохранить климат')}</Button></footer>
          </form>) : null;
  const wateringEditor = selected ? (<form className="automations-settings-panel" aria-label={t('Полив: {{name}}', { name: selected.name })}
            onSubmit={(event) => { event.preventDefault(); automation.saveSettings(selected, WATERING); }}>
            <header className="automations-panel-heading">
              <Droplets className="automations-panel-icon" size={25} />
              <div><h2>{t('Полив')}<span> · {selected.name}</span></h2><SettingsState greenhouse={selected} type={WATERING} automation={automation} /></div>
              {!compact ? <ScenarioSwitch greenhouse={selected} type={WATERING} automation={automation} /> : null}
            </header>
            <WateringScenarioFields config={watering} disabled={Boolean(busy)} onChange={(patch) => automation.patchConfig(selected, WATERING, patch)} />
            {savedWatering.config.trigger_mode ? <WateringPlan key={selected.id}
              greenhouseId={selected.id} revision={wateringRevision} /> : null}
            <footer><Button type="submit" variant="secondary" size="sm" disabled={Boolean(busy) || !automation.isDirty(selected, WATERING)}
              isLoading={busy === `${selected.id}:${WATERING}`}>{t('Сохранить полив')}</Button></footer>
          </form>) : null;
  const masterActions = (<div className="automations-master__action">
          <div className="automations-master__buttons">
            {anyEnabled && canEnableMore ? (
              <Button variant="primary" onClick={() => automation.toggleAll(true)} disabled={Boolean(busy)}>
                <Power size={18} />{t('Включить всё')}
              </Button>
            ) : null}
            <Button variant={anyEnabled ? 'secondary' : 'primary'} onClick={() => automation.toggleAll(!anyEnabled)}
              disabled={Boolean(busy) || (!anyEnabled && !anyReady)} isLoading={busy === 'all'}>
              <Power size={18} />{anyEnabled ? t('Выключить всё') : t('Включить всё')}
            </Button>
          </div>
          <small>{t('Настройки сохраняются при выключении')}</small>
        </div>);

  if (busy === 'loading' && !overview) {
    return <div className="automations-page"><AppPageState kind="loading" title={t('Загружаем автоматизации…')} /></div>;
  }

  return (
    <div className="automations-page">
      <AppPageHeader title={t('Сценарии')}
        description={t('Настройте свет, полив и климат под привычный уход за растениями.')}
        right={<Link className="automations-equipment-link" to="/app/farm/">{t(compact ? 'Оборудование' : 'Оборудование в Конструкторе')}<ArrowUpRight size={17} /></Link>} />
      {error ? <AppPageState kind="error" title={error}>
        {!overview ? <Button onClick={automation.load}>{t('Повторить')}</Button> : null}
      </AppPageState> : null}
      {compact ? <button type="button" className="automations-master-compact" onClick={() => setEditorType('all')}>
        <Power size={18} aria-hidden="true" /><span>{t('Все сценарии')}</span>{' '}
        <strong>{masterStatus}</strong><ChevronRight size={16} aria-hidden="true" />
      </button> : <section className="automations-master" aria-label={t('Все автоматизации')}>
        <span className={`automations-master__icon ${anyEnabled ? 'is-on' : ''}`}><Power size={28} /></span>
        <div className="automations-master__title"><h2>{t('Все автоматизации')}</h2><p>{t('Во всех фермах')}</p></div>
        <span className={`automation-status ${anyEnabled ? 'is-on' : ''}`}>
          <i />{anyEnabled ? (allEnabled ? t('Включены') : t('Частично включены')) : t('Выключены')}
        </span>
        {masterActions}
      </section>}
      <div className="automations-feedback" role="status" aria-live="polite">{notice}</div>
      {custom.error && !custom.selected && !custom.errorRuleId && <p role="alert" className="automations-dialog-error">{custom.error}</p>}
      {custom.missing && <p role="alert">{t('Сценарий не найден в текущей ферме. Проверьте аккаунт и режим демо.')} <button type="button" onClick={closeRule}>{t('Закрыть')}</button></p>}
      {overview && greenhouses.length === 0 ? (
        <AppPageState kind="empty" title={t(farms.length ? 'Сначала добавьте теплицу' : 'Сначала создайте ферму')}>
          <Link to="/app/settings/zones/">{t('Открыть настройки зон')}</Link>
        </AppPageState>
      ) : null}
      {selected ? <>
        <section className="automations-light-panel" aria-label={t('Расписание освещения')}>
          <header className="automations-panel-heading">
            <Sun className="automations-panel-icon" size={27} />
            <div><h2>{t('Освещение')}</h2><p>{t('Расписание всех теплиц')}</p></div>
            <span className="automations-timezone"><Clock3 size={15} />{getUiTimeZone()}</span>
          </header>
          <div className="automations-timeline">
            <div className="automations-timeline__axis" aria-hidden="true">
              <span>{t('Теплица')}</span>
              <div>{['00:00', '06:00', '12:00', '18:00', '24:00'].map((time) => <span key={time}>{compact ? Number(time.slice(0, 2)) : time}</span>)}</div>
              <span>{t('Сценарий')}</span>
            </div>
            {greenhouses.map((greenhouse) => {
              const config = automation.configFor(greenhouse, LIGHT);
              const readiness = readinessFor(greenhouse, LIGHT);
              return (
                <div className={`automations-timeline__row ${selected.id === greenhouse.id ? 'is-selected' : ''}`} key={greenhouse.id}>
                  <button type="button" className="automations-timeline__name" onClick={() => setSelectedId(greenhouse.id)}
                    aria-pressed={selected.id === greenhouse.id}>
                    <strong>{greenhouse.name}{automation.isDirty(greenhouse, LIGHT) ? <i aria-label={t('Не сохранено')} /> : null}</strong>{' '}
                    {!compact || farms.length > 1 ? <span>{greenhouse.farmName}</span> : null}
                    {compact ? <span>{config.start_time}–{config.end_time}</span> : null}
                    {custom.rules.some(r => r.definition.scopeType === 'BOX' && r.definition.scopeId === greenhouse.id) && <span className="automations-custom-count">{t('Свои сценарии')}: {custom.rules.filter(r => r.definition.scopeType === 'BOX' && r.definition.scopeId === greenhouse.id).length}</span>}
                    {!readiness.ready ? <small>{readiness.reason}</small> : null}
                  </button>
                  <div className="automations-timeline__range">
                    <LightScheduleRange name={greenhouse.name} config={config} disabled={Boolean(busy)}
                      compact={compact}
                      onEdit={() => { setSelectedId(greenhouse.id); setEditorType(LIGHT); }}
                      onSelect={() => setSelectedId(greenhouse.id)}
                      onChange={(patch) => automation.patchConfig(greenhouse, LIGHT, patch)} />
                  </div>
                  <ScenarioSwitch greenhouse={greenhouse} type={LIGHT} automation={automation} />
                </div>
              );
            })}
          </div>
          {compact ? <div className="automations-light-summary">
            <strong>{selected.name}</strong>
            <button type="button" onClick={() => setEditorType(LIGHT)} aria-label={t('Настройки освещения: {{name}}', { name: selected.name })}>
              {light.start_time} — {light.end_time}<Pencil size={16} aria-hidden="true" />
            </button>
            <SettingsState greenhouse={selected} type={LIGHT} automation={automation} pendingOnly />
          </div> : lightEditor}
        </section>
        <div className="automations-selection">
          <label>{t('Настройки теплицы')}<select value={selected.id} onChange={(event) => setSelectedId(Number(event.target.value))}>
            {greenhouses.map((greenhouse) => <option key={greenhouse.id} value={greenhouse.id}>{greenhouse.farmName} · {greenhouse.name}</option>)}
          </select></label>
          {!compact && <span>{t('Включаются только готовые сценарии активных теплиц.')}</span>}
        </div>
        <div className="automations-details">
          {compact ? <>
            <section className="automations-settings-panel automations-compact-panel">
              <header><button type="button" onClick={() => setEditorType(CLIMATE)}>
                <strong>{t('Климат: {{name}}', { name: selected.name })}</strong><ChevronRight size={16} aria-hidden="true" />
              </button><ScenarioSwitch greenhouse={selected} type={CLIMATE} automation={automation} /></header>
              <button type="button" className="automations-compact-values automations-compact-values--climate" onClick={() => setEditorType(CLIMATE)}
                aria-label={t('Настроить климат: {{name}}', { name: selected.name })}>
                <span><small>{t(combinedAirflow ? 'Обдув' : 'Обдув · вкл / выкл')}</small><strong>
                  {!humidityOnly && <>&gt; {display(climate.max_c)}° / &lt; {display(climate.exhaust_off_below_c)}°</>}
                  {combinedAirflow && <br />}
                  {(humidityOnly || combinedAirflow) && <>&gt; {display(climate.exhaust_humidity_above_percent)}% · {t('Влажность воздуха')}</>}
                </strong></span>
                <span><small>{t('Охлаждение · запрос / снять')}</small><strong>&gt; {display(climate.ac_request_above_c)}° / &lt; {display(climate.ac_clear_below_c)}°</strong></span>
              </button>
              <ClimateReadings runtime={climateState?.runtime} issue={climateIssue} />
              <SettingsState greenhouse={selected} type={CLIMATE} automation={automation} pendingOnly />
            </section>
            <section className="automations-settings-panel automations-compact-panel">
              <header><button type="button" onClick={() => setEditorType(WATERING)}>
                <strong>{t('Полив: {{name}}', { name: selected.name })}</strong><ChevronRight size={16} aria-hidden="true" />
              </button><ScenarioSwitch greenhouse={selected} type={WATERING} automation={automation} /></header>
              <button type="button" className="automations-compact-values" onClick={() => setEditorType(WATERING)}
                aria-label={t('Настроить полив: {{name}}', { name: selected.name })}>
                <span>{watering.trigger_mode ? t(watering.trigger_mode === 'schedule' ? 'По расписанию' : watering.trigger_mode === 'drying' ? 'По высыханию' : 'Прогноз высыхания')
                  : <>{t('Почва')} &lt; <strong>{display(watering.soil_threshold_percent)}%</strong></>}</span>
                <span>{t('Полив')} <strong>{display(watering.run_seconds)} {t('с')}</strong></span>
                <span>{t('Пауза')} <strong>{display(watering.min_interval_hours)}{!watering.trigger_mode ? `–${display(watering.max_interval_hours)}` : ''} {t('ч')}</strong></span>
                <span>{t('Лимит')} <strong>{display(watering.daily_max_seconds)} {t('с/сут')}</strong></span>
              </button>
              <SettingsState greenhouse={selected} type={WATERING} automation={automation} pendingOnly />
              {savedWatering.config.trigger_mode ? <WateringPlan key={selected.id}
                greenhouseId={selected.id} revision={wateringRevision} /> : null}
            </section>
          </> : <>{climateEditor}{wateringEditor}</>}
        </div>
      </> : null}
      {selected && <ResourceControls key={selected.id} resources={[
        ...listOrEmpty(selected.slots),
        ...farms.filter(farm => farm.greenhouses?.some(greenhouse => greenhouse.id === selected.id)).flatMap(farm => listOrEmpty(farm.slots)),
      ]} refreshKey={overview} scopeName={selected.name} />}
      {greenhouses.filter(greenhouse => custom.rules.length
        ? custom.rules.some(rule => rule.definition.scopeType === 'BOX' && rule.definition.scopeId === greenhouse.id)
        : greenhouse.id === greenhouses[0]?.id).map(greenhouse =>
        <RuleCards key={greenhouse.id} rules={custom.rules} scopeType="BOX" scopeId={greenhouse.id} scopeName={greenhouse.name} onOpen={openRule} onToggle={custom.switchRule} busy={custom.busy} error={custom.error} errorRuleId={custom.errorRuleId} />)}
      {farms.filter(f => !greenhouses.length || custom.rules.some(r => r.definition.scopeType === 'ROOM' && r.definition.scopeId === f.id)).map(farm =>
        <RuleCards key={farm.id} rules={custom.rules} scopeType="ROOM" scopeId={farm.id} scopeName={farm.name} onOpen={openRule} onToggle={custom.switchRule} busy={custom.busy} error={custom.error} errorRuleId={custom.errorRuleId} />)}
      <RuleDetails manager={custom} farms={farms} onClose={() => closeRule(custom.selected)} compact={compact} />
      {compact ? <Modal isOpen={editorType !== null} presentation="sheet"
        title={editorType === 'all' ? t('Все автоматизации') : `${selected?.name || ''} · ${t(SCENARIO_LABELS[editorType] || '')}`}
        onClose={() => setEditorType(null)}>
        {error ? <p role="alert" className="automations-dialog-error">{error}</p> : null}
        {notice && editorType === 'all' ? <p role="status">{notice}</p> : null}
        {editorType === 'all' ? <><p>{t('Во всех фермах')}. {t('Настройки сохраняются при выключении')}</p>{masterActions}</> : null}
        {editorType === LIGHT ? lightEditor : null}
        {editorType === CLIMATE ? climateEditor : null}
        {editorType === WATERING ? wateringEditor : null}
      </Modal> : null}
    </div>
  );
}

export default AppAutomations;
