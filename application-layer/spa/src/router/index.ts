import { createRouter, createWebHistory } from 'vue-router'
import LoginView from '../views/LoginView.vue'
import { useAuthStore } from '@/stores/auth'

const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes: [
    { path: '/', name: 'login', component: LoginView },
    { path: '/home',     name: 'dashboard',  meta: { title: 'Dashboard' },    component: () => import('../views/DashboardView.vue') },
    { path: '/devices',  name: 'devices',    meta: { title: 'Dispositivos' }, component: () => import('../views/DevicesView.vue') },
    { path: '/devices/:id', name: 'device-detail', meta: { title: 'Dispositivo' }, component: () => import('../views/DeviceDetailView.vue') },
    { path: '/analytics', name: 'analytics',  meta: { title: 'Métricas' },    component: () => import('../views/AnalyticsView.vue') },
    { path: '/map',      name: 'map',        meta: { title: 'Mapa' },         component: () => import('../views/MapView.vue') },
    { path: '/provisioning', name: 'provisioning', meta: { title: 'Provisionamento', requiresProvisioner: true }, component: () => import('../views/ProvisioningView.vue') },
    { path: '/firmware', name: 'firmware',   meta: { title: 'Firmware' },     component: () => import('../views/FirmwareView.vue') },
    { path: '/firmware/:firmwareId', name: 'firmware-detail', meta: { title: 'Firmware' }, component: () => import('../views/FirmwareDetailView.vue') },
    { path: '/sensors',  name: 'sensors',    meta: { title: 'Sensores' },     component: () => import('../views/SensorsView.vue') },
    { path: '/commands', name: 'commands',   meta: { title: 'Comandos' },     component: () => import('../views/CommandsView.vue') },
    { path: '/events',   name: 'events',     meta: { title: 'Eventos' },      component: () => import('../views/EventsView.vue') },
    { path: '/errors',   name: 'errors',     meta: { title: 'Erros' },        component: () => import('../views/ErrorsView.vue') },
    { path: '/audit',    name: 'audit',      meta: { title: 'Auditoria', requiresAdmin: true }, component: () => import('../views/AuditView.vue') },
    { path: '/hardware', name: 'hardware',   meta: { title: 'Hardware', requiresAdmin: true }, component: () => import('../views/HardwareView.vue') },
    { path: '/integrations', name: 'integrations', meta: { title: 'Integrações', requiresAdmin: true }, component: () => import('../views/IntegrationsView.vue') },
    { path: '/users',    name: 'users',      meta: { title: 'Usuários', requiresAdmin: true },  component: () => import('../views/UsersView.vue') },
    { path: '/groups',   name: 'groups',     meta: { title: 'Grupos' },                         component: () => import('../views/GroupsView.vue') },
    { path: '/profile',  name: 'profile',    meta: { title: 'Perfil' },       component: () => import('../views/ProfileView.vue') },
    { path: '/:pathMatch(.*)*', name: 'not-found', meta: { title: 'Página não encontrada' }, component: () => import('../views/NotFoundView.vue') },
  ],
})

const NEXT_STORAGE_KEY = 'post_login_next'

const isSafeInternalPath = (path: string): boolean =>
  path.startsWith('/') && !path.startsWith('//') && !path.includes('..')

router.beforeEach(async (to, _, next) => {
  const authStore = useAuthStore()
  await authStore.checkAuth()

  if (to.name !== 'login' && !authStore.isAuthenticated) return next({ name: 'login' })
  if (to.name === 'login' && authStore.isAuthenticated) return next({ name: 'dashboard' })
  if (to.meta.requiresAdmin && !authStore.isAdmin) return next({ name: 'dashboard' })
  if (to.meta.requiresProvisioner) {
    // Refresh: group roles may have changed during the session
    await authStore.loadManagedGroups(true)
    if (!authStore.canProvision) return next({ name: 'dashboard' })
  }

  if (to.name === 'dashboard' && authStore.isAuthenticated) {
    const saved = sessionStorage.getItem(NEXT_STORAGE_KEY)
    if (saved && isSafeInternalPath(saved) && saved !== '/home') {
      sessionStorage.removeItem(NEXT_STORAGE_KEY)
      return next(saved)
    }
  }

  next()
})

export default router
