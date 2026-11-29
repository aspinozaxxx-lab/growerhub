import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import AppPageHeader from '../../components/layout/AppPageHeader';
import AppPageState from '../../components/layout/AppPageState';
import Button from '../../components/ui/Button';
import TelegramContactLink from '../../components/TelegramContactLink';
import DeviceFilters from '../../components/devices/DeviceFilters';
import WaterMeterPanel from '../../features/manual-watering/WaterMeterPanel';
import ResourceControls from '../../features/automation/ResourceControls';
import useResourceControls from '../../features/automation/useResourceControls';
import { fetchFarmsOverview, setZigbeeProperty } from '../../api/selfService';
import {
  SLOT_ROLE_LABELS,
  EMPTY_DEVICE_FILTERS,
  assignmentsForZigbeeDevice,
  filterZigbeeDevices,
  priorityDeviceMetrics,
} from '../../features/farm/farmModel';
import { formatDateTime } from '../../features/dashboard/dashboardModel';
import { getIntlLocale, translateApp } from '../../locales/i18n';
import './SelfServicePages.css';

const displayValue = (value, unit) => {
  if (value === null || value === undefined || value === '') return '—';
  const formatted = typeof value === 'number'
    ? value.toLocaleString(getIntlLocale(), { maximumFractionDigits: 3 }) : String(value);
  return `${formatted}${unit ? ` ${unit}` : ''}`;
};

const availabilityLabel = (availability) => {
  if (availability === 'online') return translateApp("В сети");
  if (availability === 'offline') return translateApp("Не в сети");
  return translateApp("Статус неизвестен");
};

function deviceModel(device) {
  const definition = device?.definition && typeof device.definition === 'object'
    ? device.definition
    : {};
  return [definition.vendor, definition.model].filter(Boolean).join(' · ');
}

function AppZigbeeDevices({ embedded = false, filters: externalFilters, onOverviewChange }) {
  const [overview, setOverview] = useState(null);
  const [waterMeterDevice, setWaterMeterDevice] = useState(null);
  const [busy, setBusy] = useState('loading');
  const [error, setError] = useState('');
  const [loadError, setLoadError] = useState('');
  const [localFilters, setLocalFilters] = useState(EMPTY_DEVICE_FILTERS);
  const filters = externalFilters || localFilters;
  const mounted = useRef(false);
  const refreshing = useRef(false);
  const assignedSlots = useMemo(() => (overview?.farms || []).flatMap(farm => [...(farm.slots || []),
    ...(farm.greenhouses || []).flatMap(zone => zone.slots || [])]), [overview]);
  const controlManager = useResourceControls(assignedSlots.some(slot => ['LIGHT_SWITCH', 'EXHAUST_SWITCH', 'AC_SWITCH'].includes(slot.role)) ? 'equipment' : null);

  const load = useCallback(async () => {
    if (refreshing.current) return;
    refreshing.current = true;
    try {
      const next = await fetchFarmsOverview();
      if (mounted.current) {
        setOverview(next);
        onOverviewChange?.(next);
        setLoadError('');
      }
    } catch (requestError) {
      if (mounted.current) setLoadError(requestError?.message || translateApp("Не удалось загрузить устройства"));
    } finally {
      refreshing.current = false;
      if (mounted.current) setBusy((current) => current === 'loading' ? '' : current);
    }
  }, [onOverviewChange]);

  useEffect(() => {
    mounted.current = true;
    load();
    const refreshVisible = () => { if (!document.hidden) load(); };
    const timer = window.setInterval(refreshVisible, 5000);
    document.addEventListener('visibilitychange', refreshVisible);
    return () => {
      mounted.current = false;
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', refreshVisible);
    };
  }, [load]);

  const setProperty = async (device, feature, value) => {
    const key = `${device.coordinator_id}:${device.ieee_address}:${feature.property}`;
    setBusy(key);
    setError('');
    try {
      await setZigbeeProperty(
        device.coordinator_id,
        device.ieee_address,
        feature.property,
        value,
      );
      if (mounted.current) load();
    } catch (requestError) {
      if (mounted.current) setError(requestError?.message || translateApp("Не удалось изменить состояние устройства"));
    } finally {
      if (mounted.current) setBusy((current) => current === key ? '' : current);
    }
  };

  const devices = useMemo(
    () => overview?.resource_catalog?.zigbee_devices || [],
    [overview],
  );
  const visibleDevices = useMemo(
    () => filterZigbeeDevices(devices, filters.query, filters.availability, { ...filters, overview }),
    [devices, filters, overview],
  );

  if (busy === 'loading') {
    return <AppPageState kind="loading" title={translateApp("Загружаем устройства…")} />;
  }

  return (
    <div className="self-service-page farm-devices-page">
      <AppPageHeader
        title={translateApp(embedded ? "Zigbee-устройства" : "Устройства")}
        subtitle={translateApp("Состояние, ключевые показатели и роли устройств в ферме")}
        right={(
          <Link className="gh-btn gh-btn--secondary gh-btn--md" to="/app/farm/">
            {translateApp("Открыть конструктор")}
          </Link>
        )}
      />
      {error || loadError ? <AppPageState kind="error" title={error || loadError} /> : null}

      {!externalFilters ? <DeviceFilters overview={overview} filters={localFilters} onChange={setLocalFilters}
        shown={visibleDevices.length} total={devices.length} /> : null}

      {devices.length === 0 ? (
        <AppPageState
          kind="empty"
          title={translateApp("Zigbee-устройства пока не найдены")}
          hint={translateApp("Откройте «Подключения» или продолжите первое подключение.")}
        />
      ) : null}
      {!embedded && devices.length > 0 && visibleDevices.length === 0 ? (
        <AppPageState kind="empty" title={translateApp("По заданным условиям устройств нет")} />
      ) : null}

      <div className="farm-device-grid">
        {visibleDevices.map((device) => {
          const keyPrefix = `${device.coordinator_id}:${device.ieee_address}`;
          const stateControl = (device.controls || [])
            .find((feature) => feature.property === 'state');
          const wateringControl = (device.watering || []).find((feature) => feature.property === stateControl?.property);
          const assignments = assignmentsForZigbeeDevice(overview, device);
          const priorityMetrics = priorityDeviceMetrics(device);
          const technicalFeatures = [
            ...(device.metrics || []).map((feature) => ({ ...feature, section: 'metric' })),
            ...(device.controls || []).map((feature) => ({ ...feature, section: 'control' })),
          ];
          return (
            <article className="farm-device-card" key={keyPrefix}>
              <header className="farm-device-card__header">
                <div>
                  <h2>{device.friendly_name || device.ieee_address}</h2>
                  <p>{deviceModel(device) || device.type || translateApp("Zigbee-устройство")}</p>
                </div>
                <span className={device.availability === 'online' ? 'status-chip is-online' : 'status-chip'}>
                  {availabilityLabel(device.availability)}
                </span>
              </header>

              <div className="farm-device-card__metrics">
                {priorityMetrics.length > 0 ? priorityMetrics.map((feature) => (
                  <div key={feature.property}>
                    <span>{feature.label || feature.property}</span>
                    <strong>{displayValue(feature.value, feature.unit)}</strong>
                  </div>
                )) : <p>{translateApp("Нет текущих показателей")}</p>}
              </div>

              <div className="farm-device-card__roles">
                <span>{translateApp("Роли в ферме")}</span>
                {assignments.length > 0 ? (
                  <div>
                    {assignments.map((assignment) => (
                      <Link
                        key={`${assignment.scopeType}:${assignment.zoneId}:${assignment.role}`}
                        to="/app/farm/"
                        title={translateApp("Изменить назначение в Конструкторе фермы")}
                      >
                        {assignment.zoneName} · {translateApp(SLOT_ROLE_LABELS[assignment.role] || assignment.role)}
                      </Link>
                    ))}
                  </div>
                ) : (
                  <Link to="/app/farm/">{translateApp("Не назначено — открыть конструктор")}</Link>
                )}
              </div>

              <ResourceControls resources={assignedSlots.filter(slot => slot.zigbee_coordinator_id === device.coordinator_id
                && slot.zigbee_ieee_address?.toLowerCase() === device.ieee_address?.toLowerCase())}
                scopeName={device.friendly_name} manager={controlManager} />

              {stateControl ? (
                <div className="farm-device-card__state">
                  <span>{stateControl.label || translateApp("Питание")}</span>
                  <strong>{displayValue(stateControl.value, stateControl.unit)}</strong>
                  <div>
                    {wateringControl ? <Link to="/app/farm/">{translateApp('Полив — через слот теплицы')}</Link> : <Button
                      size="sm"
                      onClick={() => setProperty(device, stateControl, stateControl.value_on || 'ON')}
                      isLoading={busy === `${keyPrefix}:${stateControl.property}`}
                    >
                      {translateApp("Включить")}
                    </Button>}
                    <Button
                      size="sm"
                      variant="secondary"
                      onClick={() => setProperty(device, stateControl, stateControl.value_off || 'OFF')}
                      disabled={busy === `${keyPrefix}:${stateControl.property}`}
                    >
                      {translateApp("Выключить")}
                    </Button>
                  </div>
                  {wateringControl && !wateringControl.ready ? <small>{translateApp(wateringControl.reason)}</small> : null}
                </div>
              ) : null}

              {!device.last_state_at && [...(device.metrics || []), ...(device.controls || [])].some((feature) => feature.value != null) ? (
                <p>{translateApp("Сохранённые показания. Ожидаем новое сообщение устройства.")}</p>
              ) : null}
              {device.water_meter ? <Button size="sm" variant="secondary" onClick={() => setWaterMeterDevice(device)}>
                {translateApp('Учёт воды')}
              </Button> : null}
              <details className="farm-device-card__details">
                <summary>{translateApp("Подробнее")}</summary>
                <dl>
                  <div>
                    <dt>{translateApp("IEEE-адрес")}</dt>
                    <dd>{device.ieee_address || '—'}</dd>
                  </div>
                  <div>
                    <dt>{translateApp("Координатор")}</dt>
                    <dd>{device.coordinator_name || '—'}</dd>
                  </div>
                  <div>
                    <dt>{translateApp("Последние данные")}</dt>
                    <dd>{formatDateTime(device.last_state_at, '—')}</dd>
                  </div>
                </dl>
                <div className="farm-device-card__all-metrics">
                  {technicalFeatures.map((feature) => (
                    <div key={`${feature.section}:${feature.type}:${feature.property}`}>
                      <span>{feature.label || feature.property}</span>
                      <strong>{displayValue(feature.value, feature.unit)}</strong>
                    </div>
                  ))}
                </div>
                {!stateControl && (device.controls || []).length > 0 ? (
                  <p className="device-readonly">
                    {translateApp("Неизвестные функции доступны только для чтения.")}
                    {' '}
                    <TelegramContactLink placement="unsupported_device">
                      {translateApp("Запросить поддержку модели")}
                    </TelegramContactLink>
                  </p>
                ) : null}
              </details>
            </article>
          );
        })}
      </div>
      {waterMeterDevice ? <WaterMeterPanel key={`${waterMeterDevice.coordinator_id}:${waterMeterDevice.ieee_address}`}
        device={waterMeterDevice} onClose={() => setWaterMeterDevice(null)} /> : null}
    </div>
  );
}

export default AppZigbeeDevices;
