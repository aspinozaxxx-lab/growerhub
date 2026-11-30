import { lazy, Suspense } from 'react';
import { Navigate, Route, Routes } from 'react-router-dom';
import AppLayout from '../../components/layout/AppLayout';
import RequireAdmin from '../../features/auth/RequireAdmin';
import RequireAuth from '../../features/auth/RequireAuth';
import { SensorStatsProvider } from '../../features/sensors/SensorStatsContext';
import { WateringSidebarProvider } from '../../features/watering/WateringSidebarContext';
import NotFoundPage from '../NotFoundPage';
import LoginPage from './LoginPage';
import { translateApp } from '../../locales/i18n';
import { LEGACY_APP_REDIRECTS } from './appNavigation';
import { useAuth } from '../../features/auth/AuthContext';
import AppDemo from './AppDemo';
const HomeLoginPage = lazy(() => import('./HomeLoginPage'));
const AppDemoTools = lazy(() => import('./AppDemoTools'));

const AppOverview = lazy(() => import('./AppOverview'));
const SensorStatsSidebar = lazy(() => import('../../features/sensors/SensorStatsSidebar'));
const WateringSidebar = lazy(() => import('../../features/watering/WateringSidebar'));
const AppOnboarding = lazy(() => import('./AppOnboarding'));
const AppConnections = lazy(() => import('./AppConnections'));
const AppDevices = lazy(() => import('./AppDevices'));
const AppManualWatering = lazy(() => import('./AppManualWatering'));
const AppAutomations = lazy(() => import('./AppAutomations'));
const AppPlants = lazy(() => import('./AppPlants'));
const AppPlantJournal = lazy(() => import('./AppPlantJournal'));
const AppNotifications = lazy(() => import('./AppNotifications'));
const AppAssistant = lazy(() => import('./AppAssistant'));
const AdminAssistant = lazy(() => import('./admin/AdminAssistant'));
const AppProfile = lazy(() => import('./AppProfile'));
const AppSettings = lazy(() => import('./AppSettings'));
const FarmConstructor = lazy(() => import('../../features/farm/FarmConstructor'));
const FarmZonesSettings = lazy(() => import('../../features/farm/FarmZonesSettings'));
const AdminAutomation = lazy(() => import('./admin/AdminAutomation'));
const AdminDevices = lazy(() => import('./admin/AdminDevices'));
const AdminLayout = lazy(() => import('./admin/AdminLayout'));
const AdminMqtt = lazy(() => import('./admin/AdminMqtt'));
const AdminPlants = lazy(() => import('./admin/AdminPlants'));
const AdminProductAnalytics = lazy(() => import('./admin/AdminProductAnalytics'));
const AdminUsers = lazy(() => import('./admin/AdminUsers'));
const AdminPushokPilots = lazy(() => import('./admin/AdminPushokPilots'));
const AdminShopRequests = lazy(() => import('./admin/AdminShopRequests'));
const AdminZigbee = lazy(() => import('./admin/AdminZigbee'));

function ProtectedAppLayout() {
  const { sessionKey } = useAuth();
  return (
    <RequireAuth>
      <WateringSidebarProvider key={sessionKey}>
        <SensorStatsProvider>
          <AppLayout />
          <SensorStatsSidebar />
          <WateringSidebar />
        </SensorStatsProvider>
      </WateringSidebarProvider>
    </RequireAuth>
  );
}

function AppSection() {
  const { demoActive, user } = useAuth();
  return (
    <Suspense fallback={<div className="app-loading">{translateApp("Загружаем раздел…")}</div>}>
        <Routes>
          <Route path="login/" element={<LoginPage />} />
          <Route path="home-login/" element={<HomeLoginPage />} />
          <Route path="demo/" element={<AppDemo />} />
          <Route element={<ProtectedAppLayout />}>
            <Route index element={!demoActive && user?.care_started && !user?.onboarding_completed ? <Navigate to="plants/" replace /> : <AppOverview />} />
            <Route path="onboarding/" element={demoActive ? <Navigate to="/app/" replace /> : <AppOnboarding />} />
            <Route path="demo-tools/" element={<AppDemoTools />} />
            <Route path="farm/" element={<FarmConstructor />} />
            <Route path="manual-watering/" element={<AppManualWatering />} />
            <Route path="automations/" element={<AppAutomations />} />
            <Route path="assistant/" element={<AppAssistant />} />
            <Route path="plants/" element={<AppPlants />} />
            <Route path="plants/:plantId/journal/" element={<AppPlantJournal />} />
            <Route path="settings/" element={<AppSettings />}>
              <Route index element={<Navigate to="connections/" replace />} />
              <Route path="connections/" element={demoActive ? <Navigate to="/app/demo-tools/" replace /> : <AppConnections />} />
              <Route path="notifications/" element={<AppNotifications />} />
              <Route path="zones/" element={<FarmZonesSettings />} />
              <Route path="devices/" element={<AppDevices />} />
              <Route path="profile/" element={demoActive ? <Navigate to="/app/demo-tools/" replace /> : <AppProfile />} />
            </Route>
            {Object.entries(LEGACY_APP_REDIRECTS).map(([source, target]) => (
              <Route
                key={source}
                path={source.replace(/^\/app\//u, '')}
                element={<Navigate to={target} replace />}
              />
            ))}
            <Route
              path="admin/"
              element={(
                <RequireAdmin>
                  <AdminLayout />
                </RequireAdmin>
              )}
            >
              <Route index element={<Navigate to="product-analytics/" replace />} />
              <Route path="product-analytics/" element={<AdminProductAnalytics />} />
              <Route path="users/" element={<AdminUsers />} />
              <Route path="pushok-pilots/" element={<AdminPushokPilots />} />
              <Route path="shop/requests/" element={<AdminShopRequests />} />
              <Route path="devices/" element={<AdminDevices />} />
              <Route path="plants/" element={<AdminPlants />} />
              <Route path="mqtt/" element={<AdminMqtt />} />
              <Route path="zigbee/" element={<AdminZigbee />} />
              <Route path="automation/" element={<AdminAutomation />} />
              <Route path="assistant/" element={<AdminAssistant />} />
            </Route>
          </Route>
          <Route path="*" element={<NotFoundPage />} />
        </Routes>
    </Suspense>
  );
}

export default AppSection;
