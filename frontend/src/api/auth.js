// Translitem: API helpery dlya raboty so sposobami vhoda i paroljem.
import { apiFetch, normalizeApiErrorMessage } from './client';
import { translateApp } from '../locales/i18n';

export async function updateCurrentProfile(payload) {
  const response = await apiFetch('/api/auth/me', {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
  const data = await response.json().catch(() => ({}));
  if (!response.ok) {
    throw new Error(normalizeApiErrorMessage(data.detail, {
      status: response.status,
      fallback: translateApp("Не удалось сохранить профиль"),
    }));
  }
  return data;
}

/**
 * Translitem: vozvrashchaet status dostupnyh sposobov vhoda tekushchego polzovatelya.
 */
export async function fetchAuthMethods(token) {
  void token;
  const response = await apiFetch('/api/auth/methods');
  if (!response.ok) {
    throw new Error(translateApp("Не удалось загрузить способы входа ({{value1}})", { value1: response.status }));
  }
  return response.json();
}

/**
 * Translitem: nachinaet link SSO (Google/Yandex) i vozvrashchaet URL provajdera.
 */
export async function linkSsoMethod(provider, redirectPath, token) {
  void token;
  const headers = { Accept: 'application/json' };
  const url = `/api/auth/sso/${encodeURIComponent(provider)}/login?redirect_path=${encodeURIComponent(redirectPath)}`;
  const response = await apiFetch(url, { headers });
  if (!response.ok) {
    const errorData = await response.json().catch(() => ({}));
    throw new Error(normalizeApiErrorMessage(errorData.detail, {
      status: response.status,
      fallback: translateApp("Не удалось начать привязку ({{value1}})", { value1: response.status }),
    }));
  }
  const data = await response.json();
  if (!data?.url) {
    throw new Error(translateApp("Не получен URL для SSO"));
  }
  return data.url;
}

/**
 * Translitem: udalyaet ukazannyj sposob vhoda (local/google/yandex).
 */
export async function unlinkAuthMethod(provider, token) {
  void token;
  const response = await apiFetch(`/api/auth/methods/${encodeURIComponent(provider)}`, {
    method: 'DELETE',
  });
  const data = await response.json().catch(() => ({}));
  if (!response.ok) {
    throw new Error(normalizeApiErrorMessage(data.detail, {
      status: response.status,
      fallback: translateApp("Не удалось удалить способ входа ({{value1}})", { value1: response.status }),
    }));
  }
  return data;
}

/**
 * Translitem: vklyuchaet ili obnovlyaet lokal'nyj login/parol'.
 */
export async function setLocalLogin(email, password, token) {
  void token;
  const headers = {
    'Content-Type': 'application/json',
  };
  const response = await apiFetch('/api/auth/methods/local', {
    method: 'POST',
    headers,
    body: JSON.stringify({ email, password }),
  });
  const data = await response.json().catch(() => ({}));
  if (!response.ok) {
    throw new Error(normalizeApiErrorMessage(data.detail, {
      status: response.status,
      fallback: translateApp("Не удалось сохранить локальный вход ({{value1}})", { value1: response.status }),
    }));
  }
  return data;
}

/**
 * Translitem: menyajet parol' dlya lokal'nogo vhoda.
 */
export async function changePassword(currentPassword, newPassword, token) {
  void token;
  const headers = {
    'Content-Type': 'application/json',
  };
  const response = await apiFetch('/api/auth/change-password', {
    method: 'POST',
    headers,
    body: JSON.stringify({
      current_password: currentPassword,
      new_password: newPassword,
    }),
  });
  const data = await response.json().catch(() => ({}));
  if (!response.ok) {
    throw new Error(normalizeApiErrorMessage(data.detail, {
      status: response.status,
      fallback: translateApp("Не удалось изменить пароль ({{value1}})", { value1: response.status }),
    }));
  }
  return data;
}

export async function homeLoginRequest(path, { account = false, body } = {}) {
  const options = body === undefined ? {} : {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
  };
  const response = account
    ? await apiFetch(path, { ...options, authScope: 'account' })
    : await fetch(path, { ...options, credentials: 'same-origin', cache: 'no-store' });
  const data = response.status === 204 ? {} : await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(normalizeApiErrorMessage(data.detail, {
    status: response.status, fallback: translateApp("Не удалось подтвердить вход. Откройте страницу входа на домашнем сервере ещё раз."),
  }));
  return data;
}

export const requestAccountLogout = () => fetch('/api/auth/logout', { method: 'POST', credentials: 'same-origin' });
export const requestAccountRefresh = () => fetch('/api/auth/refresh', { method: 'POST', credentials: 'same-origin' });
export const requestCurrentUser = () => apiFetch('/api/auth/me', { authScope: 'account' });
export const requestPasswordLogin = (email, password) => fetch('/api/auth/login', {
  method: 'POST', credentials: 'same-origin', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ email, password }),
});
