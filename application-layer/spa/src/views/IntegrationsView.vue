<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import AppLayout from '@/components/AppLayout.vue'
import AppButton from '@/components/AppButton.vue'
import AppSkeleton from '@/components/AppSkeleton.vue'
import EmptyState from '@/components/EmptyState.vue'
import DataClientFormModal from '@/components/integrations/DataClientFormModal.vue'
import SecretRevealModal from '@/components/integrations/SecretRevealModal.vue'
import DataClientHelpModal from '@/components/integrations/DataClientHelpModal.vue'
import { dataClientsApi } from '@/services/dataClients'
import { groupsApi } from '@/services/groups'
import { errorMessage } from '@/utils/errors'
import { toast } from '@/composables/useToast'
import { confirm } from '@/composables/useConfirm'
import type { DataClientCreatedDTO, DataClientDTO, DeviceGroupResponseDTO } from '@/types/models'

// Data clients: the credentials user projects (e.g. the weather station) use to read their devices' data
const clients = ref<DataClientDTO[]>([])
const groups = ref<DeviceGroupResponseDTO[]>([])
const loading = ref(true)
const loadError = ref('')
const selectedId = ref<string | null>(null)
const helpOpen = ref(false)
const selected = computed(() => clients.value.find(c => c.clientId === selectedId.value) ?? null)

const active = computed(() => clients.value.filter(c => c.enabled))
const revoked = computed(() => clients.value.filter(c => !c.enabled))

const dateTime = (iso: string | null) => iso ? new Date(iso).toLocaleString('pt-BR', { dateStyle: 'short', timeStyle: 'short' }) : ''

const load = async () => {
  loadError.value = ''
  try {
    const [c, g] = await Promise.all([dataClientsApi.list(), groupsApi.list(true)])
    clients.value = Array.isArray(c.data) ? c.data : []
    groups.value = Array.isArray(g.data) ? g.data : []
    if (!selected.value && window.matchMedia('(min-width: 900px)').matches) selectedId.value = active.value[0]?.clientId ?? null
  } catch (e: unknown) {
    loadError.value = errorMessage(e, 'Não foi possível carregar os clientes de dados.')
  }
}

const replace = (c: DataClientDTO) => {
  const i = clients.value.findIndex(x => x.clientId === c.clientId)
  if (i >= 0) clients.value.splice(i, 1, c); else clients.value.unshift(c)
}

// ── Create / edit groups ──────────────────────────────────────────────────
const formOpen = ref(false)
const editing = ref<DataClientDTO | null>(null)
const openCreate = () => { editing.value = null; formOpen.value = true }
const openGroups = (c: DataClientDTO) => { editing.value = c; formOpen.value = true }

// The secret is passed to the reveal modal and dropped when it closes
const reveal = ref<{ name: string; clientId: string; secret: string } | null>(null)
const closeReveal = () => { reveal.value = null }

const onCreated = (r: DataClientCreatedDTO) => {
  formOpen.value = false
  replace(r.client)
  selectedId.value = r.client.clientId
  reveal.value = { name: r.client.name, clientId: r.client.clientId, secret: r.clientSecret }
  toast.success('Cliente de dados criado')
}
const onUpdated = (c: DataClientDTO) => {
  formOpen.value = false
  replace(c)
  toast.success('Grupos atualizados')
}

// ── Actions ───────────────────────────────────────────────────────────────
const busy = ref(false)

const rotate = async (c: DataClientDTO) => {
  const ok = await confirm({
    title: `Trocar o secret de ${c.name}?`,
    message: 'O secret atual para de funcionar na hora. O projeto precisa receber o novo antes de pedir outro token.',
    confirmText: 'Trocar secret', danger: true,
  })
  if (!ok) return
  busy.value = true
  try {
    const r = await dataClientsApi.rotateSecret(c.clientId)
    reveal.value = { name: c.name, clientId: c.clientId, secret: r.data.clientSecret }
  } catch (e: unknown) {
    toast.error(errorMessage(e, 'Não foi possível trocar o secret.'))
  } finally { busy.value = false }
}

const revoke = async (c: DataClientDTO) => {
  const ok = await confirm({
    title: `Revogar ${c.name}?`,
    message: 'O projeto perde o acesso aos dados na hora e esta credencial não volta a funcionar. O registro fica no histórico.',
    confirmText: 'Revogar acesso', danger: true,
  })
  if (!ok) return
  busy.value = true
  try {
    await dataClientsApi.revoke(c.clientId)
    replace({ ...c, enabled: false, revokedAt: new Date().toISOString() })
    await load()
    toast.success('Acesso revogado')
  } catch (e: unknown) {
    toast.error(errorMessage(e, 'Não foi possível revogar o acesso.'))
  } finally { busy.value = false }
}

onMounted(async () => { try { await load() } finally { loading.value = false } })
</script>

<template>
  <AppLayout>
    <div class="integrations" :class="{ 'has-selection': selected }">

      <section class="pane list-pane" aria-label="Clientes de dados">
        <header class="pane-head">
          <span class="pane-count">{{ active.length }} {{ active.length === 1 ? 'ativo' : 'ativos' }}</span>
          <div class="pane-actions">
            <button type="button" class="help-btn" aria-label="Como um sistema usa um cliente de dados"
                    title="Como usar" @click="helpOpen = true">?</button>
            <AppButton size="sm" variant="primary" @click="openCreate">Novo cliente de dados</AppButton>
          </div>
        </header>

        <AppSkeleton v-if="loading" variant="list" :rows="3" />
        <p v-else-if="loadError" class="load-error" role="alert">
          {{ loadError }} <button type="button" class="link" @click="load">Tentar de novo</button>
        </p>
        <EmptyState v-else-if="!clients.length" compact title="Nenhum projeto lendo dados"
          hint="Crie um cliente de dados para um projeto externo." />
        <template v-else>
          <ul class="dc-list">
            <li v-for="c in active" :key="c.clientId">
              <button type="button" class="dc-row" :class="{ active: c.clientId === selectedId }"
                      :aria-current="c.clientId === selectedId ? 'true' : undefined" @click="selectedId = c.clientId">
                <span class="dc-name">{{ c.name }}</span>
                <span class="dc-scope">{{ c.groups.length }} {{ c.groups.length === 1 ? 'grupo' : 'grupos' }}</span>
                <span class="dc-id">{{ c.clientId }}</span>
              </button>
            </li>
          </ul>
          <template v-if="revoked.length">
            <h2 class="list-title">Revogados</h2>
            <ul class="dc-list">
              <li v-for="c in revoked" :key="c.clientId">
                <button type="button" class="dc-row revoked" :class="{ active: c.clientId === selectedId }"
                        :aria-current="c.clientId === selectedId ? 'true' : undefined" @click="selectedId = c.clientId">
                  <span class="dc-name">{{ c.name }}</span>
                  <span class="dc-scope">Revogado</span>
                  <span class="dc-id">{{ c.clientId }}</span>
                </button>
              </li>
            </ul>
          </template>
        </template>
      </section>

      <section class="pane detail-pane" aria-label="Detalhes do cliente de dados">
        <EmptyState v-if="!selected" title="Selecione um cliente de dados"
          hint="Grupos que ele lê, quem criou e as ações de secret e revogação aparecem aqui." />

        <template v-else>
          <button type="button" class="back-btn" @click="selectedId = null">← Integrações</button>

          <header class="detail-head">
            <div class="detail-title">
              <h1 class="detail-name">{{ selected.name }}</h1>
              <p class="detail-sub"><span class="mono">{{ selected.clientId }}</span></p>
            </div>
            <div v-if="selected.enabled" class="detail-actions">
              <AppButton size="sm" variant="secondary" @click="openGroups(selected)">Alterar grupos</AppButton>
            </div>
          </header>

          <p v-if="!selected.enabled" class="notice">
            Revogado em {{ dateTime(selected.revokedAt) }}{{ selected.revokedByUsername ? ` por ${selected.revokedByUsername}` : '' }}.
            Esta credencial não funciona mais.
          </p>

          <section class="block">
            <h2 class="block-title">Grupos que ele lê</h2>
            <p class="text">Somente leitura: devices, último valor, histórico e alimentação em tempo real destes grupos. Comandos e cadastro ficam fora.</p>
            <ul class="chips">
              <li v-for="g in selected.groups" :key="g.groupId" class="chip">{{ g.name }}</li>
              <li v-if="!selected.groups.length" class="chip empty">Nenhum grupo (o grupo foi apagado)</li>
            </ul>
          </section>

          <dl class="facts">
            <div class="fact">
              <dt>Criado</dt>
              <dd>{{ dateTime(selected.createdAt) }}{{ selected.createdByUsername ? ` por ${selected.createdByUsername}` : '' }}</dd>
            </div>
          </dl>

          <footer v-if="selected.enabled" class="danger-zone">
            <AppButton size="sm" variant="ghost" :disabled="busy" @click="rotate(selected)">Trocar secret</AppButton>
            <AppButton size="sm" variant="danger-ghost" :disabled="busy" @click="revoke(selected)">Revogar acesso</AppButton>
          </footer>
        </template>
      </section>
    </div>

    <DataClientFormModal :show="formOpen" :client="editing" :groups="groups"
                         @close="formOpen = false" @created="onCreated" @updated="onUpdated" />
    <SecretRevealModal v-if="reveal" :show="true" :name="reveal.name" :client-id="reveal.clientId" :secret="reveal.secret"
                       @close="closeReveal" />
    <DataClientHelpModal :show="helpOpen" @close="helpOpen = false" />
  </AppLayout>
</template>

<style scoped>
.integrations { display: grid; grid-template-columns: minmax(220px, 300px) minmax(0, 1fr); gap: var(--space-4); align-items: start; }

.pane { background: var(--surface); border: 1px solid var(--border); border-radius: var(--radius-lg); min-width: 0; }
.list-pane { padding: var(--space-3); }
.detail-pane { padding: var(--space-5); display: flex; flex-direction: column; gap: var(--space-6); }
.mono { font-family: var(--font-mono); }

/* ── List ─────────────────────────────────────────────────────────────── */
.pane-head { display: flex; align-items: center; justify-content: space-between; gap: var(--space-2); padding: var(--space-1) var(--space-2) var(--space-3); }
.pane-count { font-size: var(--text-xs); color: var(--text-muted); }
.pane-actions { display: flex; align-items: center; gap: var(--space-2); }
.help-btn {
  width: 28px; height: 28px; display: inline-grid; place-items: center; flex-shrink: 0;
  background: none; border: 1px solid var(--border-strong); border-radius: 50%;
  color: var(--text-secondary); font-family: var(--font-sans); font-size: var(--text-sm); font-weight: 600; cursor: pointer;
  transition: background-color var(--transition), color var(--transition);
}
.help-btn:hover { background: var(--panel); color: var(--text); }
.help-btn:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.list-title { margin: var(--space-3) 0 0; padding: var(--space-2) var(--space-3) var(--space-1); font-size: var(--text-xs); font-weight: 500; color: var(--text-muted); }
.load-error { margin: 0; padding: var(--space-3); font-size: var(--text-sm); color: var(--danger); }
.link { background: none; border: none; padding: 0; color: var(--accent); font: inherit; cursor: pointer; text-decoration: underline; }

.dc-list { list-style: none; display: flex; flex-direction: column; gap: 2px; }
.dc-row {
  display: grid; grid-template-columns: minmax(0, 1fr) auto; column-gap: var(--space-2); row-gap: 2px;
  width: 100%; padding: var(--space-2) var(--space-3);
  background: none; border: none; border-left: 2px solid transparent; border-radius: var(--radius-sm);
  font-family: var(--font-sans); text-align: left; cursor: pointer;
  transition: background-color var(--transition);
}
.dc-row:hover { background: var(--panel); }
.dc-row.active { background: var(--panel); border-left-color: var(--accent); }
.dc-row:focus-visible { outline: 2px solid var(--accent); outline-offset: -2px; }
.dc-name { font-size: var(--text-sm); font-weight: 500; color: var(--text); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.dc-scope { font-size: var(--text-xs); color: var(--text-secondary); white-space: nowrap; }
.dc-id { grid-column: 1 / -1; font-family: var(--font-mono); font-size: var(--text-xs); color: var(--text-muted); overflow: hidden; text-overflow: ellipsis; }
.dc-row.revoked .dc-name, .dc-row.revoked .dc-scope { color: var(--text-muted); }

/* ── Detail ───────────────────────────────────────────────────────────── */
.back-btn { display: none; align-self: flex-start; background: none; border: none; padding: 0; color: var(--text-muted); font-family: var(--font-sans); font-size: var(--text-sm); cursor: pointer; }
.back-btn:hover { color: var(--text); }

.detail-head { display: flex; align-items: flex-start; justify-content: space-between; gap: var(--space-3); flex-wrap: wrap; }
.detail-title { min-width: 0; }
.detail-name { margin: 0; font-size: var(--text-2xl); font-weight: 600; letter-spacing: -0.01em; overflow-wrap: anywhere; }
.detail-sub { margin: var(--space-1) 0 0; font-size: var(--text-sm); color: var(--text-muted); overflow-wrap: anywhere; }
.detail-actions { display: flex; gap: var(--space-2); }

.notice { margin: 0; padding: var(--space-3) var(--space-4); border-left: 2px solid var(--warning); background: var(--warning-dim); font-size: var(--text-sm); color: var(--text); max-width: 80ch; }

.block { display: flex; flex-direction: column; gap: var(--space-3); }
.block-title { margin: 0; font-size: var(--text-md); font-weight: 600; }
.text { margin: 0; font-size: var(--text-sm); color: var(--text-secondary); max-width: 72ch; line-height: 1.6; }

.chips { list-style: none; display: flex; flex-wrap: wrap; gap: var(--space-2); }
.chip { padding: var(--space-1) var(--space-3); border: 1px solid var(--border-strong); border-radius: var(--radius-pill); font-size: var(--text-sm); color: var(--text); }
.chip.empty { border-style: dashed; color: var(--text-muted); }

.facts { display: grid; grid-template-columns: repeat(auto-fit, minmax(200px, 1fr)); gap: var(--space-4); margin: 0; padding-top: var(--space-4); border-top: 1px solid var(--border); }
.fact dt { font-size: var(--text-xs); color: var(--text-muted); }
.fact dd { margin: var(--space-1) 0 0; font-size: var(--text-sm); color: var(--text); }

.danger-zone { display: flex; align-items: center; gap: var(--space-3); flex-wrap: wrap; }

@media (max-width: 900px) {
  .integrations { grid-template-columns: minmax(0, 1fr); }
  .integrations.has-selection .list-pane { display: none; }
  .integrations:not(.has-selection) .detail-pane { display: none; }
  .back-btn { display: inline-block; }
  .detail-pane { padding: var(--space-4); }
}
</style>
