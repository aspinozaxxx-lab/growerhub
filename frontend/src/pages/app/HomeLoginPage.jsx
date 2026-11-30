import { useEffect, useRef, useState } from 'react';
import RequireAuth from '../../features/auth/RequireAuth';
import { homeLoginRequest } from '../../api/auth';
import { isLocalInstallation } from '../../utils/localInstallation';
import { translateApp as t } from '../../locales/i18n';
import './LoginPage.css';

const expired = () => t("Не удалось подтвердить вход. Откройте страницу входа на домашнем сервере ещё раз.");

function CloudApproval() {
  const id = new URLSearchParams(window.location.search).get('request');
  const path = '/api/auth/home-approvals/' + encodeURIComponent(id || '');
  const [details, setDetails] = useState(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    let active = true;
    homeLoginRequest(path, {account: true})
      .then(data => { if (active) setDetails(data); })
      .catch(e => { if (active) setError(e.message || expired()); });
    return () => { active = false; };
  }, [path]);
  const approve = async () => {
    setBusy(true);
    try {
      const {url} = await homeLoginRequest(path, {account: true, body: {}});
      window.location.replace(url);
    } catch (e) { setError(e.message || expired()); setBusy(false); }
  };
  return <>
    <h1>{t("Подтвердите вход дома")}</h1>
    {details && <>
      <p>{t("Ферма «{{name}}» запрашивает вход с вашим аккаунтом GrowerHub.", {name: details.farm})}</p>
      <p>{t("Вы вернётесь в домашний кабинет по адресу {{address}}.", {address: details.origin})}</p>
      <button type="button" className="login-sso__btn login-sso__btn--primary" onClick={approve} disabled={busy}>{t("Войти на домашний сервер")}</button>
    </>}
    {!details && !error && <p>{t("Загрузка...")}</p>}
    {error && <p role="alert" className="login-error">{error}</p>}
    <a href="/app/">{t("Вернуться в кабинет GrowerHub")}</a>
  </>;
}

function CompleteHomeLogin() {
  const [error, setError] = useState('');
  const pending = useRef(null);
  useEffect(() => {
    if (pending.current) return;
    const fragment = new URLSearchParams(window.location.hash.slice(1));
    window.history.replaceState(window.history.state, '', window.location.pathname);
    pending.current = homeLoginRequest('/api/auth/home/finish', {
      body: {id: fragment.get('request'), code: fragment.get('code')},
    }).then(() => {
      const path = window.sessionStorage.getItem('growerhub.home-login-return');
      window.sessionStorage.removeItem('growerhub.home-login-return');
      const next = new URL(path || '/app/', window.location.origin);
      window.location.replace(next.origin === window.location.origin && next.pathname.startsWith('/app/') ? next.href : '/app/');
    }).catch(e => setError(e.message || expired()));
  }, []);
  return <>
    <h1>{t("Вход на домашний сервер")}</h1>
    {error ? <><p role="alert" className="login-error">{error}</p><a href="/app/login/">{t("Вернуться ко входу")}</a></> : <p>{t("Подтверждаем аккаунт…")}</p>}
  </>;
}

export default function HomeLoginPage() {
  return <div className="login-page"><div className="login-card">
    {isLocalInstallation() ? <CompleteHomeLogin /> : <RequireAuth><CloudApproval /></RequireAuth>}
  </div></div>;
}
