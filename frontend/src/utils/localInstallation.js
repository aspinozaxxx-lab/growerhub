export function isLocalInstallation() {
  return import.meta.env.VITE_LOCAL_FARM === 'true'
    || (typeof document !== 'undefined' && document.querySelector('meta[name="growerhub-installation"]')?.content === 'local');
}
