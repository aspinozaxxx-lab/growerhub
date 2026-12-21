import { translateApp } from '../../locales/i18n';
import './ClimateScenarioFields.css';

const CLIMATE_FIELD_DEFINITIONS = [
  ['max_c', 'Обдув включить выше, °C'],
  ['exhaust_off_below_c', 'Обдув выключить ниже, °C'],
  ['ac_request_above_c', 'Запрос охлаждения выше, °C'],
  ['ac_clear_below_c', 'Снять запрос ниже, °C'],
];

export function ClimateScenarioFields({ config, onChange, readiness, runtime }) {
  const humidityOnly = config?.exhaust_mode === 'humidity';
  const combined = config?.exhaust_mode === 'temperature_and_humidity';
  const usesHumidity = humidityOnly || combined;
  const combinedLabels = {
    max_c: 'Включить по температуре выше, °C',
    exhaust_off_below_c: 'Снять запрос по температуре ниже, °C',
  };
  return (
    <div className="climate-settings-fields">
      <label><span>{translateApp('Обдув по')}</span><select value={usesHumidity ? config.exhaust_mode : 'temperature'} onChange={event => onChange('exhaust_mode', event.target.value)}>
        <option value="temperature">{translateApp('Температуре')}</option>
        <option value="humidity">{translateApp('Влажности воздуха')}</option>
        <option value="temperature_and_humidity">{translateApp('Температуре и влажности')}</option>
      </select></label>
      {usesHumidity && <label><span>{translateApp('Обдув при влажности строго выше, %')}</span><input type="number" min="0" max="100" step="0.1"
        value={config?.exhaust_humidity_above_percent ?? 60} onChange={event => onChange('exhaust_humidity_above_percent', event.target.value === '' ? '' : Number(event.target.value))} /></label>}
      {humidityOnly && <p>{translateApp('Обдув по влажности работает независимо от света. При снижении до порога он снимает только свой запрос. Температурный запрос охлаждения продолжает работать отдельно.')}</p>}
      {combined && <p>{translateApp('Вентилятор работает, пока температура или влажность требует обдува. После снятия обоих запросов действует базовое состояние, если нет других активных запросов.')}</p>}
      {usesHumidity && [['EXHAUST_SWITCH', 'Обдув', 'exhaust_unavailable_reason'], ['COOLING_REQUEST', 'Охлаждение', 'cooling_unavailable_reason']].map(([output, label, key]) => {
        const reason = readiness?.outputs?.[output]?.reason || runtime?.[key];
        return reason ? <p key={output} role="status">{translateApp(label)}: {translateApp(reason)}</p> : null;
      })}
      {CLIMATE_FIELD_DEFINITIONS.filter(([field]) => !humidityOnly || field.startsWith('ac_')).map(([field, label]) => (
        <label key={field}>
          <span>{translateApp((combined && combinedLabels[field]) || label)}</span>
          <input
            type="number"
            step="0.1"
            value={config?.[field] ?? ''}
            onChange={(event) => onChange(field, event.target.value === ''
              ? ''
              : Number(event.target.value))}
          />
        </label>
      ))}
    </div>
  );
}
