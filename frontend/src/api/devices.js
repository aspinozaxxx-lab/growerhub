// API helper for user devices.
import { apiFetch, readApiErrorMessage } from './client';
import { translateApp } from '../locales/i18n';

export async function deviceBrokerProfile(deviceId, operation = '', body) {
  const response = await apiFetch(`/api/device/${encodeURIComponent(deviceId)}/local-profile${operation}`, {
    method: body === undefined ? 'GET' : 'POST',
    headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (!response.ok) {
    const error = new Error(await readApiErrorMessage(response, 'Не удалось получить профиль платы'));
    error.status = response.status;
    throw error;
  }
  if (body === undefined) return response.json();
}

export async function fetchMyDevices(token) {
  void token;
  const response = await apiFetch('/api/devices/my');
  if (!response.ok) {
    throw new Error(translateApp("Не удалось загрузить устройства ({{value1}})", { value1: response.status }));
  }
  return response.json();
}

export async function fetchDeviceSettings(deviceId, token) {
  void token;
  const response = await apiFetch(`/api/device/${encodeURIComponent(deviceId)}/settings`);
  if (!response.ok) {
    throw new Error(translateApp("Не удалось загрузить настройки устройства ({{value1}})", { value1: response.status }));
  }
  return response.json();
}

export async function updateDeviceSettings(deviceId, settings, token) {
  void token;
  const headers = {
    'Content-Type': 'application/json',
  };
  const response = await apiFetch(`/api/device/${encodeURIComponent(deviceId)}/settings`, {
    method: 'PUT',
    headers,
    body: JSON.stringify(settings),
  });
  if (!response.ok) {
    throw new Error(translateApp("Не удалось сохранить устройство ({{value1}})", { value1: response.status }));
  }
  return response.json();
}

export async function claimDevice(deviceId, token) {
  void token;
  const response = await apiFetch('/api/devices/claim', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ device_id: deviceId }),
  });
  if (!response.ok) {
    const error = new Error(await readApiErrorMessage(response, 'Не удалось добавить устройство'));
    error.status = response.status;
    const retryAfter = Number.parseInt(response.headers.get('Retry-After') || '', 10);
    error.retryAfterSeconds = Number.isFinite(retryAfter) && retryAfter > 0 ? retryAfter : null;
    throw error;
  }
  return response.json();
}

export async function fetchDeviceFirmware(deviceId, token) {
  void token;
  const response = await apiFetch(`/api/device/${encodeURIComponent(deviceId)}/firmware`);
  if (!response.ok) {
    throw new Error(await readApiErrorMessage(response, 'Не удалось проверить прошивку'));
  }
  return response.json();
}

export async function triggerDeviceFirmwareUpdate(deviceId, token) {
  void token;
  const response = await apiFetch(`/api/device/${encodeURIComponent(deviceId)}/firmware/update`, {
    method: 'POST',
  });
  if (!response.ok) {
    const error = new Error(await readApiErrorMessage(response, 'Не удалось запустить обновление'));
    error.status = response.status;
    throw error;
  }
  return response.json();
}
